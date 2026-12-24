package io.routelens.task;

import com.fasterxml.jackson.databind.*;
import jakarta.servlet.http.*;
import org.springframework.context.annotation.*;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import java.io.IOException;
import java.util.*;

@RestController
@RequestMapping("/api/evaluation")
@Conditional(EvaluationEndpoint.Enabled.class)
final class EvaluationEndpoint {
    static class Enabled implements Condition {
        public boolean matches(ConditionContext ctx, AnnotatedTypeMetadata metadata) {
            var env=ctx.getEnvironment();
            return new ProgressEndpoint.Enabled().matches(ctx,metadata)
                    && "127.0.0.1".equals(env.getProperty("server.address"))
                    && "true".equalsIgnoreCase(env.getProperty("rl.evaluation.enabled"));
        }
    }

    // Only the isolated test launcher supplies this bean. No client-provided target in demo mode.
    interface Fixture { String target(String scenario); }
    static final String PROMPT="请用三句简短的中文介绍春天，每句单独一行。";
    static final int VERSION=1;
    private static final String COOKIE="rl_browser";
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final BrowserSessions sessions=new BrowserSessions(System::nanoTime);
    private final EvaluationTasks tasks;
    private final ProgressEndpoint progress;
    private final Optional<Fixture> fixture;

    EvaluationEndpoint(EvaluationTasks tasks,ProgressEndpoint progress,Optional<Fixture> fixture) {
        this.tasks=tasks;
        this.progress=progress;
        this.fixture=fixture;
    }

    private DirectoryGate directory;
    private long minimumSeconds=30;

    @org.springframework.beans.factory.annotation.Autowired
    void timing(io.routelens.chat.ChatAccess chat) {
        minimumSeconds=Math.ceilDiv(chat.budgetNanos(),1_000_000_000L);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void directory(io.routelens.chat.ModelDirectory client) {
        directory=new DirectoryGate(System::nanoTime,client);
    }

    @ExceptionHandler(PlanPreview.Invalid.class)
    ResponseEntity<Map<String,String>> invalid(PlanPreview.Invalid invalid) {
        return ResponseEntity.status(invalid.status).cacheControl(CacheControl.noStore()).body(Map.of("field",invalid.field));
    }

    private JsonNode planningBody(HttpServletRequest req) throws IOException {
        if (fixture.isPresent()) throw new Rejected(404);
        byte[] bytes=req.getInputStream().readNBytes(65537);
        try {
            if (bytes.length>65536) throw new Rejected(413);
            return JSON.readTree(bytes);
        } finally { Arrays.fill(bytes,(byte)0); }
    }

    @PostMapping("/plans/preview")
    PlanPreview.Result preview(HttpServletRequest req,HttpServletResponse res) throws IOException {
        identity(req,res,false);
        return PlanPreview.preview(planningBody(req),java.time.Instant.now(),minimumSeconds);
    }

    @PostMapping("/models")
    io.routelens.chat.ModelDirectory.Result models(HttpServletRequest req,HttpServletResponse res) throws IOException {
        var who=identity(req,res,false);
        var body=planningBody(req);
        var id=key(req);
        PlanPreview.fields(body,"directory","root","protocol","confirmed","secret");
        if (!body.path("confirmed").isBoolean() || !body.get("confirmed").booleanValue()) throw new Rejected(400);
        var scope=PlanPreview.target(body,"directory",who.owner,id.toString());
        String secret=field(body,"secret");
        if (!secret.matches("[!-~]{1,8192}") || scope.root().contains(secret)) throw new Rejected(400);
        if (directory==null) throw new Rejected(503);
        return directory.fetch(who,id,scope,secret.toCharArray());
    }

    private static class Rejected extends RuntimeException {
        final int status;
        Rejected(int status) { this.status=status; }
    }

    record CapacityError(String code) {}

    @ExceptionHandler(TaskCapacity.Full.class)
    ResponseEntity<CapacityError> full() {
        return ResponseEntity.status(429).cacheControl(CacheControl.noStore()).body(new CapacityError("TASK_CAPACITY"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Void> failure(Exception failure) {
        int status=failure instanceof Rejected rejected ? rejected.status :
                failure instanceof IllegalArgumentException ? ("IDEMPOTENCY_CONFLICT".equals(failure.getMessage()) ? 409 : 400)
                : failure instanceof IOException ? 400 : 503;
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    private BrowserSessions.Identity identity(HttpServletRequest req,HttpServletResponse res,boolean initialize) {
        res.setHeader("Cache-Control","no-store");
        boolean write="POST".equals(req.getMethod());
        if (!ProgressEndpoint.sameOrigin(req) || !"1".equals(req.getHeader("X-RouteLens"))
                || !(write || "GET".equals(req.getMethod()))) throw new Rejected(403);
        String cookie=null;
        if (req.getCookies()!=null) for (var c:req.getCookies()) {
            if (!COOKIE.equals(c.getName())) continue;
            if (cookie!=null) throw new Rejected(403);
            cookie=c.getValue();
        }
        var who=sessions.get(cookie);
        if (who==null && initialize) {
            try { cookie=sessions.open(); }
            catch (IllegalStateException capacity) { throw new Rejected(429); }
            res.addHeader("Set-Cookie",ResponseCookie.from(COOKIE,cookie).path("/api/evaluation")
                    .sameSite("Strict").httpOnly(true).secure(req.isSecure()).build().toString());
            who=sessions.get(cookie);
        }
        if (who==null) throw new Rejected(401);
        if (write && (req.getHeader("Origin")==null || !who.csrf.equals(req.getHeader("X-CSRF"))
                || !"application/json".equalsIgnoreCase(Objects.toString(req.getContentType(),"").split(";")[0].trim())))
            throw new Rejected(403);
        return who;
    }

    @GetMapping("/session")
    Map<String,Object> session(HttpServletRequest req,HttpServletResponse res) {
        var who=identity(req,res,true);
        return Map.of("mode",fixture.isPresent() ? "demo" : "live","csrf",who.csrf,
                "prompt",PROMPT,"version",VERSION);
    }

    private static UUID key(HttpServletRequest req) {
        String key=req.getHeader("Idempotency-Key");
        if (key==null || Collections.list(req.getHeaders("Idempotency-Key")).size()!=1) throw new Rejected(400);
        UUID id=UUID.fromString(key);
        if (!id.toString().equals(key)) throw new Rejected(400);
        return id;
    }

    private static String field(JsonNode body,String name) {
        String value=body.path(name).textValue();
        if (value==null || value.isBlank()) throw new Rejected(400);
        return value;
    }

    @PostMapping("/tasks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    EvaluationTasks.Snapshot submit(HttpServletRequest req,HttpServletResponse res) throws IOException {
        var who=identity(req,res,false);
        var key=key(req);
        byte[] bytes=req.getInputStream().readNBytes(65537);
        char[] secret=null;
        try {
            if (bytes.length>65536) throw new Rejected(400);
            var body=JSON.readTree(bytes);
            if (!body.isObject() || !body.path("confirmed").isBoolean() || !body.get("confirmed").booleanValue()
                    || body.size()!=(fixture.isPresent()?3:5)) throw new Rejected(400);
            if (!body.path("version").equals(JSON.getNodeFactory().numberNode(VERSION))) throw new Rejected(409);
            String root,model;
            if (fixture.isPresent()) {
                root=fixture.get().target(field(body,"scenario"));
                model="demo-v1";
                secret=UUID.randomUUID().toString().toCharArray();
            } else {
                root=field(body,"root");
                model=field(body,"model");
                secret=field(body,"secret").toCharArray();
                if (secret.length>8192) throw new Rejected(400);
                for (char c:secret) if (c<33 || c>126) throw new Rejected(400);
            }
            var plan=new TaskPlan(who.owner,key,root,model,PROMPT,VERSION,1,true);
            UUID id=tasks.submit(plan,secret);
            return read(who,id);
        } finally {
            Arrays.fill(bytes,(byte)0);
            if (secret!=null) Arrays.fill(secret,'\0');
        }
    }

    private EvaluationTasks.Snapshot read(BrowserSessions.Identity who,UUID id) {
        return tasks.snapshot(who.owner,id).orElseThrow(() -> new Rejected(404));
    }

    @GetMapping("/submission")
    EvaluationTasks.Snapshot recover(HttpServletRequest req,HttpServletResponse res) {
        var who=identity(req,res,false);
        return read(who,tasks.submission(who.owner,key(req)).orElseThrow(() -> new Rejected(404)));
    }

    @GetMapping("/tasks/{id}")
    EvaluationTasks.Snapshot snapshot(@PathVariable("id") UUID id,HttpServletRequest req,HttpServletResponse res) {
        return read(identity(req,res,false),id);
    }

    @PostMapping("/tasks/{id}/subscription")
    Map<String,String> subscription(@PathVariable("id") UUID id,HttpServletRequest req,HttpServletResponse res) throws IOException {
        var who=identity(req,res,false);
        if (req.getInputStream().read()!=-1) throw new Rejected(400);
        return Map.of("token",progress.issue(who.owner,id).orElseThrow(() -> new Rejected(404)));
    }
}
