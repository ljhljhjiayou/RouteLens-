package io.routelens.task;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.*;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@Conditional(ProgressEndpoint.Enabled.class)
public final class ProgressEndpoint {
    static class Enabled implements Condition {
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env=context.getEnvironment();
            return "true".equalsIgnoreCase(env.getProperty("rl.tasks.enabled"))
                    && "true".equalsIgnoreCase(env.getProperty("rl.progress.enabled"))
                    && loopback(env.getProperty("server.address"));
        }
    }

    private final EvaluationTasks tasks;
    private final ProgressTickets tickets = new ProgressTickets(System::nanoTime);
    private final ExecutorService writers = new ThreadPoolExecutor(0,16,10,TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofVirtual().name("progress-write-",0).factory());

    ProgressEndpoint(EvaluationTasks tasks) { this.tasks=tasks; }

    @jakarta.annotation.PreDestroy void shutdown() { writers.shutdownNow(); }

    public Optional<String> issue(String owner,UUID task) {
        return tasks.query(owner,task)
                .filter(view -> !"NOT_APPLICABLE".equals(view.measurement().characterReason()))
                .map(view -> tickets.issue(owner,task));
    }

    public void revoke(String token) { tickets.revoke(token); }

    private static boolean loopback(String address) {
        return "127.0.0.1".equals(address) || "::1".equals(address) || "0:0:0:0:0:0:0:1".equals(address);
    }

    static boolean local(HttpServletRequest req) {
        return "GET".equals(req.getMethod()) && sameOrigin(req);
    }

    static boolean sameOrigin(HttpServletRequest req) {
        if (!loopback(req.getLocalAddr()) || !loopback(req.getRemoteAddr()) || req.getQueryString()!=null) return false;
        for (String h : Collections.list(req.getHeaderNames())) {
            if (h.equalsIgnoreCase("Forwarded") || h.toLowerCase(Locale.ROOT).startsWith("x-forwarded-")) return false;
        }
        String site=req.getHeader("Sec-Fetch-Site");
        String origin=req.getHeader("Origin");
        String host=req.getHeader("Host");
        String ip=req.getLocalAddr().contains(":") ? "[::1]" : "127.0.0.1";
        String expected=ip+":"+req.getLocalPort();
        return expected.equals(host) && (site==null || site.equals("same-origin"))
                && (origin==null || origin.equals(req.getScheme()+"://"+expected));
    }

    @GetMapping(value="/api/tasks/{task}/events",produces="text/event-stream")
    public SseEmitter events(@PathVariable("task") String id, HttpServletRequest req, HttpServletResponse res) {
        res.setHeader("Cache-Control","no-store");
        String auth=req.getHeader("Authorization");
        if (!local(req) || auth==null || !auth.matches("Bearer [A-Za-z0-9_-]{43}")
                || Collections.list(req.getHeaders("Authorization")).size()!=1) return reject(res,404);
        String digest=ProgressTickets.digest(auth.substring(7));
        var grant=tickets.check(digest,id);
        if (grant==null) return reject(res,404);
        String cursor=req.getHeader("Last-Event-ID");
        if (cursor!=null && (!cursor.matches("[0-5]") || Collections.list(req.getHeaders("Last-Event-ID")).size()!=1))
            return reject(res,400);
        int after=cursor==null ? 0 : Integer.parseInt(cursor);
        if (!tickets.acquire(grant.task())) return reject(res,429);
        var closed=new AtomicBoolean();
        Runnable close=() -> {
            if (closed.compareAndSet(false,true)) tickets.release(grant.task());
        };
        try {
            var latest=tasks.progress.events(id).getLast();
            if (after>latest.seq() || after==latest.seq() && latest.kind().equals("terminal")) {
                close.run();
                return reject(res,after>latest.seq() ? 400 : 204);
            }
            var emitter=new SseEmitter(300_000L);
            emitter.onCompletion(close);
            emitter.onError(ex -> close.run());
            emitter.onTimeout(close);
            Thread.startVirtualThread(() -> follow(id,digest,after,emitter,closed,close));
            return emitter;
        } catch (RuntimeException unavailable) {
            close.run();
            return reject(res,503);
        }
    }

    // A disconnected browser may trigger an async MVC redispatch after the response was committed.
    @ExceptionHandler(java.io.IOException.class)
    void disconnected(HttpServletResponse response) {
        if (!response.isCommitted()) response.setStatus(503);
    }

    private static SseEmitter reject(HttpServletResponse res,int status) {
        res.setStatus(status);
        return null;
    }

    private void follow(String id,String digest,int after,SseEmitter emitter,AtomicBoolean closed,Runnable close) {
        long sent=System.nanoTime();
        try {
            while (!closed.get() && tickets.check(digest,id)!=null && !writers.isShutdown()) {
                for (var row : tasks.progress.events(id)) {
                    if (row.seq()<=after) continue;
                    var grant=tickets.check(digest,id);
                    if (grant==null || closed.get()) return;
                    var event=SseEmitter.event().id(Integer.toString(row.seq())).name(row.kind());
                    boolean terminal=row.kind().equals("terminal");
                    if (terminal) {
                        var view=tasks.query(grant.owner(),grant.task()).orElseThrow();
                        event.data(Map.of("state",view.state(),"measurement",view.measurement()));
                    } else event.data(row);
                    send(emitter,event,id,digest);
                    sent=System.nanoTime();
                    after=row.seq();
                    if (terminal) return;
                }
                if (System.nanoTime()-sent>=TimeUnit.SECONDS.toNanos(10)) {
                    send(emitter,SseEmitter.event().comment("heartbeat"),id,digest);
                    sent=System.nanoTime();
                }
                Thread.sleep(250);
            }
        } catch (ExecutionException failedWrite) {
            // Servlet I/O errors already trigger an async dispatch owned by the container.
            if (failedWrite.getCause() instanceof java.io.IOException) close.run();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | RuntimeException unavailable) {
            // Discard the subscription only. The client can resume using the last received id.
        } finally {
            if (!closed.get()) {
                close.run();
                try { emitter.complete(); }
                catch (IllegalStateException alreadyClosed) {
                    // The container may finish its error dispatch between the check and completion.
                }
            }
        }
    }

    private void send(SseEmitter emitter,SseEmitter.SseEventBuilder event,String id,String digest)
            throws InterruptedException, ExecutionException, TimeoutException {
        var write=writers.submit(() -> {
            if (tickets.check(digest,id)!=null) emitter.send(event);
            return null;
        });
        awaitWrite(write,3000);
    }

    static void awaitWrite(Future<?> write,long timeoutMs)
            throws InterruptedException, ExecutionException, TimeoutException {
        try { write.get(timeoutMs,TimeUnit.MILLISECONDS); }
        finally { write.cancel(true); }
    }
}
