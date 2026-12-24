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
    final MockMvc mvc=MockMvcBuilders.standaloneSetup(new EvaluationEndpoint(tasks,progress,Optional.empty())).build();

    MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder b) {
        return b.header("Host","127.0.0.1:8080").header("X-RouteLens","1").with(r -> {
            r.setLocalPort(8080);r.setLocalAddr("127.0.0.1");r.setRemoteAddr("127.0.0.1");return r;
        });
    }
    record Session(Cookie cookie,String csrf) {}
    Session session() throws Exception {
        var res=mvc.perform(local(get(BASE+"/session"))).andExpect(status().isOk()).andReturn().getResponse();
        return new Session(res.getCookie("rl_browser"),new ObjectMapper().readTree(res.getContentAsByteArray()).get("csrf").asText());
    }
    MockHttpServletRequestBuilder write(Session s,String path) {
        return local(post(BASE+path)).cookie(s.cookie()).header("Origin",URL).header("X-CSRF",s.csrf())
                .header("Idempotency-Key",key).contentType("application/json");
    }

    @Test void access() throws Exception {
        var a=session();
        var b=session();
        assertNotEquals(a.csrf(),b.csrf());
        mvc.perform(local(get(BASE+"/tasks/"+id))).andExpect(status().isUnauthorized());
        mvc.perform(local(get(BASE+"/session")).header("Origin","https://other.example")).andExpect(status().isForbidden());
        mvc.perform(write(new Session(a.cookie(),b.csrf()),"/tasks").content(BODY)).andExpect(status().isForbidden());
        for (String extra:List.of("owner","scenario","secret","protocol")) {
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
}
