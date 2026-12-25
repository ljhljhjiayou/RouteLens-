package io.routelens.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.*;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EvaluationEndpointTest {
    static final String URL="http://127.0.0.1:8080";
    static final String BASE="/api/evaluation";
    static final String BODY="""
            {"version":1,"confirmed":true,"root":"https://relay.example/v1","model":"model:group","secret":"dummy-marker"}
            """;
    final EvaluationTasks tasks=mock(EvaluationTasks.class);
    final ProgressEndpoint progress=mock(ProgressEndpoint.class);
    final UUID id=UUID.randomUUID();
    final String key=UUID.randomUUID().toString();
    final MockMvc mvc=MockMvcBuilders.standaloneSetup(new EvaluationEndpoint(tasks,progress)).build();

    MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder b) {
        return b.header("Host","127.0.0.1:8080").header("X-RouteLens","1").with(r -> {
            r.setLocalPort(8080);r.setLocalAddr("127.0.0.1");r.setRemoteAddr("127.0.0.1");return r;
        });
    }
    record Session(Cookie cookie,String csrf) {}
    Session session() throws Exception {
        var res=mvc.perform(local(get(BASE+"/session"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("live")).andReturn().getResponse();
        return new Session(res.getCookie("rl_browser"),new ObjectMapper().readTree(res.getContentAsByteArray()).get("csrf").asText());
    }
    MockHttpServletRequestBuilder write(Session s,String path) {
        return local(post(BASE+path)).cookie(s.cookie()).header("Origin",URL).header("X-CSRF",s.csrf())
                .header("Idempotency-Key",key).contentType("application/json");
    }

    @Test void planning() throws Exception {
        var a=session();
        var directory=mock(io.routelens.chat.ModelDirectory.class);
        var endpoint=new EvaluationEndpoint(tasks,progress);
        endpoint.directory(directory);
        var live=MockMvcBuilders.standaloneSetup(endpoint).build();
        var auth=live.perform(local(get(BASE+"/session"))).andReturn().getResponse();
        var b=new Session(auth.getCookie("rl_browser"),new ObjectMapper().readTree(auth.getContentAsByteArray()).get("csrf").asText());
        when(directory.query(any(),any())).thenReturn(io.routelens.chat.ModelDirectory.Result.error("EMPTY"));
        String models=BODY.replace("\"version\":1,","").replace("\"model\":\"model:group\"","\"protocol\":\"CHAT\"");
        var deep=new PlanPreviewTest().plan(1,false).put("planVersion",2);
        deep.putObject("depth").put("mode","QUICK");
        deep.putObject("budget").put("requests",5).put("input",0).put("output",0).put("durationSeconds",30)
                .put("concurrency",1).putObject("amounts").put("USD","0");
        String v2=deep.toString();
        String full=v2+" ".repeat(65536-v2.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        live.perform(write(b,"/plans/preview").content(full)).andExpect(status().isOk()).andExpect(jsonPath("$.total.requests").value(5));
        live.perform(write(b,"/plans/preview").content(full+" ")).andExpect(status().isPayloadTooLarge());
        live.perform(write(b,"/plans/preview").content(v2.replace("\"USD\":","\"USD\":\"1\",\"USD\":")))
                .andExpect(status().isBadRequest());
        String plan=new PlanPreviewTest().plan(1,false).toString();
        for (String path:List.of("/models","/plans/preview")) {
            boolean discovery=path.equals("/models");
            String raw=discovery?models:plan;
            String exact=raw+" ".repeat(65536-raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            live.perform(write(a,path).content(raw)).andExpect(status().isUnauthorized());
            live.perform(write(new Session(b.cookie(),"wrong"),path).content(raw)).andExpect(status().isForbidden());
            live.perform(write(b,path).content(exact+" ")).andExpect(status().isPayloadTooLarge());
            live.perform(write(b,path).content(exact).with(r->{r.removeHeader("Content-Length");return r;}))
                    .andExpect(status().isOk());
            for (String extra:List.of("owner","total","confirmed","unknown","scenario","mode"))
                live.perform(write(b,path).content(raw.replaceFirst("\\{","{\""+extra+"\":true,")))
                        .andExpect(status().isBadRequest());
        }
        live.perform(write(b,"/models").content(models)).andExpect(jsonPath("$.status").value("ALREADY_HANDLED"));
        verify(directory).query(any(),any());
        for (String extra:List.of("secret","model","taskId"))
            live.perform(write(b,"/plans/preview").content(plan.replace("\"model\":","\""+extra+"\":\"x\",\"model\":")))
                    .andExpect(status().isBadRequest());
        verifyNoInteractions(tasks,progress);
    }

    @Test void cancelBoundary() throws Exception {
        var user=session();
        String path="/tasks/"+id+"/cancel";
        mvc.perform(local(post(BASE+path))).andExpect(status().isUnauthorized());
        mvc.perform(write(new Session(user.cookie(),"wrong"),path)).andExpect(status().isForbidden());
        mvc.perform(write(user,path).with(r->{r.removeHeader("Origin");r.addHeader("Origin","https://other.example");return r;}))
                .andExpect(status().isForbidden());
        mvc.perform(write(user,path).contentType("text/plain")).andExpect(status().isForbidden());
        mvc.perform(write(user,path+"?owner=x")).andExpect(status().isBadRequest());
        mvc.perform(write(user,path).content("{}").with(r->{r.removeHeader("Content-Length");return r;}))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(tasks);
        mvc.perform(write(session(),path)).andExpect(status().isNotFound());
        mvc.perform(write(user,"/tasks/"+UUID.randomUUID()+"/cancel")).andExpect(status().isNotFound());
        var view=mock(EvaluationTasks.View.class);
        when(tasks.cancel(anyString(),eq(id))).thenReturn(Optional.of(view)).thenThrow(new IllegalStateException());
        when(tasks.snapshot(anyString(),eq(id))).thenReturn(Optional.of(
                new EvaluationTasks.Snapshot(id,"CANCELLED",List.of(),2,null)));
        mvc.perform(write(user,path)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CANCELLED"));
        mvc.perform(write(user,path)).andExpect(status().isServiceUnavailable());
    }

    @Test void capacityResponse() throws Exception {
        var who=session();
        when(tasks.submit(any(),any())).thenThrow(new TaskCapacity.Full())
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"))
                .thenThrow(new IllegalStateException("busy"));
        var answer=mvc.perform(write(who,"/tasks").content(BODY)).andExpect(status().isTooManyRequests())
                .andReturn().getResponse();
        assertEquals("{\"code\":\"TASK_CAPACITY\"}",answer.getContentAsString());
        assertEquals("no-store",answer.getHeader("Cache-Control"));
        for (int i=0;i<2;i++) assertTrue(mvc.perform(write(who,"/tasks").content(BODY))
                .andExpect(status().isServiceUnavailable()).andReturn().getResponse().getContentAsString().isEmpty());
    }

    @Test void access() throws Exception {
        var a=session();
        var b=session();
        assertNotEquals(a.csrf(),b.csrf());
        mvc.perform(local(get(BASE+"/tasks/"+id))).andExpect(status().isUnauthorized());
        mvc.perform(local(get(BASE+"/session")).header("Origin","https://other.example")).andExpect(status().isForbidden());
        mvc.perform(write(new Session(a.cookie(),b.csrf()),"/tasks").content(BODY)).andExpect(status().isForbidden());
        mvc.perform(write(a,"/tasks").content("{\"version\":1,\"confirmed\":true,\"scenario\":\"success\"}"))
                .andExpect(status().isBadRequest());
        for (String extra:List.of("owner","scenario","secret","protocol","mode","budget")) {
            mvc.perform(write(a,"/tasks").content(BODY.replace("{","{\""+extra+"\":\"x\",")))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(write(a,"/tasks").content(BODY.replace("https","http"))).andExpect(status().isBadRequest());
        mvc.perform(write(a,"/tasks").content(BODY.replace(":1,",":2,"))).andExpect(status().isConflict());
        verifyNoInteractions(tasks,progress);
        when(tasks.submit(any(),any())).thenAnswer(call -> {
            TaskPlan plan=call.getArgument(0);
            assertEquals("model:group",plan.model());
            assertEquals(io.routelens.chat.Protocol.CHAT,plan.protocol());
            assertTrue(plan.stream());
            assertEquals(1,plan.limit());
            assertEquals(EvaluationEndpoint.PROMPT,plan.text());
            when(tasks.snapshot(plan.owner(),id)).thenReturn(Optional.of(
                    new EvaluationTasks.Snapshot(id,"QUEUED",List.of(),1,null)));
            when(tasks.submission(plan.owner(),plan.key())).thenReturn(Optional.of(id));
            when(progress.issue(plan.owner(),id)).thenReturn(Optional.of("ticket"));
            return id;
        });
        mvc.perform(write(a,"/tasks").content(BODY)).andExpect(status().isAccepted());
        mvc.perform(local(get(BASE+"/submission")).cookie(a.cookie()).header("Idempotency-Key",key))
                .andExpect(status().isOk()).andExpect(jsonPath("$.taskId").value(id.toString()));
        mvc.perform(local(get(BASE+"/tasks/"+id)).cookie(b.cookie())).andExpect(status().isNotFound());
        mvc.perform(write(b,"/tasks/"+id+"/subscription")).andExpect(status().isNotFound());
        mvc.perform(write(a,"/tasks/"+id+"/subscription")).andExpect(status().isOk());
        var secret=org.mockito.ArgumentCaptor.forClass(char[].class);
        verify(tasks).submit(any(),secret.capture());
        assertArrayEquals(new char[12],secret.getValue());
    }

    @Test void optionalStaticPages(@TempDir Path dir) throws Exception {
        var context = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(WorkbenchPages.class)
                .withPropertyValues("rl.tasks.enabled=true", "rl.progress.enabled=true",
                        "rl.evaluation.enabled=true", "server.address=127.0.0.1");
        context.run(app -> assertFalse(app.containsBeanDefinition("workbenchPages")));
        Files.createDirectory(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"), "page");
        context.withPropertyValues("RL_EVALUATION_DIST=" + dir)
                .run(app -> assertNotNull(app.getBean(WorkbenchPages.class)));
    }

    @Test void boundaries(@TempDir Path dir) throws Exception {
        var env=new MockEnvironment().withProperty("RL_EVALUATION_DIST",dir.toString())
                .withProperty("rl.tasks.enabled","true").withProperty("rl.progress.enabled","true")
                .withProperty("server.address","127.0.0.1");
        var context=mock(org.springframework.context.annotation.ConditionContext.class);
        when(context.getEnvironment()).thenReturn(env);
        var condition=new EvaluationEndpoint.Enabled();
        assertFalse(condition.matches(context,null));
        env.setProperty("rl.evaluation.enabled","true");
        assertTrue(condition.matches(context,null));
        env.setProperty("server.address","0.0.0.0");
        assertFalse(condition.matches(context,null));
        assertThrows(java.io.IOException.class,() -> new WorkbenchPages(env));
        Files.createDirectory(dir.resolve("assets"));
        Files.writeString(dir.resolve("index.html"),"page");
        var pages=new WorkbenchPages(env);
        assertEquals(404,pages.asset("../outside.js").getStatusCode().value());
        var web=MockMvcBuilders.standaloneSetup(pages).build();
        web.perform(get("/evaluate")).andExpect(content().string("page"));
        web.perform(get("/api/not-found")).andExpect(status().isNotFound());
        long[] time={0};
        var sessions=new BrowserSessions(() -> time[0]);
        var cookie=sessions.open();
        assertNotNull(sessions.get(cookie));
        time[0]=TimeUnit.MINUTES.toNanos(30);
        assertNull(sessions.get(cookie));
    }

    private List<String> ledger(org.springframework.jdbc.core.JdbcTemplate db) {
        var counts=new ArrayList<String>();
        for (String table:List.of("task","attempt","outbox","measurement","progress"))
            counts.add(db.queryForObject("SELECT COUNT(*) FROM evaluation_"+table,String.class));
        counts.addAll(db.queryForList("SELECT CONCAT(quota,COUNT(*)) FROM evaluation_attempt GROUP BY quota ORDER BY quota",String.class));
        counts.add(db.queryForObject("SELECT COALESCE(SUM(sends),0) FROM evaluation_outbox",String.class));
        return counts;
    }

    @Test @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="RL_TASK_IT",matches="true")
    void planningIsolation(@TempDir Path tmp) throws Exception {
        try (var relay=new io.routelens.chat.PlanningRelay(tmp,0,0);
             var pool=new TaskConfiguration().taskDatabase(new org.springframework.core.env.StandardEnvironment())) {
            var db=new org.springframework.jdbc.core.JdbcTemplate(pool);
            var real=new EvaluationTasks(pool,relay.chat,System::nanoTime);
            try (var runtime=new TaskRuntime(real,Integer.parseInt(System.getenv("RL_TASK_MQ_PORT")))) {
                var endpoint=new EvaluationEndpoint(real,progress);
                endpoint.directory(relay.directory);
                var live=MockMvcBuilders.standaloneSetup(endpoint).build();
                var auth=live.perform(local(get(BASE+"/session"))).andReturn().getResponse();
                var s=new Session(auth.getCookie("rl_browser"),new ObjectMapper().readTree(auth.getContentAsByteArray()).get("csrf").asText());
                var before=ledger(db);
                var plan=new PlanPreviewTest().plan(5,true);
                for (int i=0;i<2;i++) {
                    live.perform(write(s,"/plans/preview").content(plan.toString())).andExpect(status().isOk());
                    plan.withObject("/rows/0/a/quote").put("currency","USD").put("mode","PER_CALL").put("perCall","1");
                }
                live.perform(write(s,"/plans/preview").content("{}")).andExpect(status().isBadRequest());
                assertEquals(0,relay.dnsCalls.get());
                String task=BODY.replace("https://relay.example/v1",relay.a.root).replace("dummy-marker",relay.KEY);
                String models=task.replace("\"version\":1,","").replace("\"model\":\"model:group\"","\"protocol\":\"CHAT\"");
                for (String state:List.of("AVAILABLE","ALREADY_HANDLED"))
                    live.perform(write(s,"/models").content(models)).andExpect(jsonPath("$.status").value(state));
                assertEquals(before,ledger(db));
                assertEquals(1,relay.a.gets.get());
                assertEquals(0,relay.a.posts.get()+relay.b.posts.get()+relay.b.gets.get());
                verify(relay.chat,never()).register(any(),any());
                String id=null;
                for (int i=0;i<2;i++) {
                    var res=live.perform(write(s,"/tasks").content(task)).andExpect(status().is2xxSuccessful()).andReturn().getResponse();
                    String next=new ObjectMapper().readTree(res.getContentAsByteArray()).get("taskId").asText();
                    if (id!=null) assertEquals(id,next);
                    id=next;
                }
                for(int i=0;i<200;i++) {
                    if ("SUCCEEDED".equals(db.queryForObject("SELECT state FROM evaluation_task WHERE task_id=?",String.class,id))) break;
                    Thread.sleep(100);
                }
                assertEquals("SUCCEEDED",db.queryForObject("SELECT state FROM evaluation_task WHERE task_id=?",String.class,id));
                assertEquals(1,relay.a.posts.get());
            }
        }
    }
}
