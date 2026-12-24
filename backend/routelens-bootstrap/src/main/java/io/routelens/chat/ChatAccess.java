package io.routelens.chat;

import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnectionFactory;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.ContentType;
import org.springframework.stereotype.Component;
import io.routelens.chat.ChatRequest.Scope;
import static io.routelens.chat.ChatResult.Reason.*;
import static io.routelens.chat.ChatResult.State.*;
import io.routelens.chat.ChatResult.Reason;

@Component
public final class ChatAccess implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ChatAccess.class);
    private static final int MAX_BYTES = 1024 * 1024;
    static final Http1Config HTTP = Http1Config.custom()
            .setMaxHeaderCount(64).setMaxLineLength(8192).build();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(2,
            Thread.ofPlatform().daemon().name("chat-timer-",0).factory());
    private final Grants grants;
    private final PublicDns dns;
    private final SSLSocketFactory tls;
    private final Duration limit;
    private final java.util.function.Function<java.util.function.Consumer<Measurement>,ObservationSession> sessions;

    public ChatAccess() {
        this(new PublicDns(), (SSLSocketFactory) SSLSocketFactory.getDefault(), Duration.ofSeconds(30));
    }

    ChatAccess(PublicDns dns, SSLSocketFactory tls, Duration limit) {
        this(dns,tls,limit,progress -> new ObservationSession(System::nanoTime,progress));
    }

    ChatAccess(PublicDns dns, SSLSocketFactory tls, Duration limit,
               java.util.function.Function<java.util.function.Consumer<Measurement>,ObservationSession> sessions) {
        this(dns,tls,limit,sessions,null);
    }

    ChatAccess(PublicDns dns, SSLSocketFactory tls, Duration limit,
               java.util.function.Function<java.util.function.Consumer<Measurement>,ObservationSession> sessions,
               Grants grants) {
        this.grants = grants == null ? new Grants(timer) : grants;
        this.sessions = sessions;
        this.dns = dns;
        this.tls = tls;
        this.limit = limit;
        timer.setRemoveOnCancelPolicy(true);
    }

    public long budgetNanos() { return limit.toNanos(); }

    /** Takes ownership of the secret buffer, including on validation failure. */
    public UUID register(Scope scope, char[] key) { return grants.register(scope, key); }
    public void cancel(UUID id, Scope scope) { grants.cancel(id, scope); }

    public ChatResult execute(UUID id, ChatRequest request) {
        return execute(id,request,ignored -> {});
    }

    public ChatResult execute(UUID id, ChatRequest request, java.util.function.Consumer<Measurement> progress) {
        return execute(id,request,progress,()->Long.MAX_VALUE);
    }

    public ChatResult execute(UUID id,ChatRequest request,java.util.function.Consumer<Measurement> progress,
                              java.util.function.LongSupplier remaining) {
        long started = System.nanoTime();
        var meter = request != null && request.stream() ? sessions.apply(progress) : null;
        if (meter != null) meter.evidence(Measurement.Evidence.initial(request.scope().protocol()));
        ChatResult result = attempt(id, request, meter,remaining);
        if (meter != null) {
            var summary = meter.finish(result);
            result = new ChatResult(result.state(),result.reason(),result.status(),result.answer(),summary,
                    result.reason()==UNSAFE ? ChatResult.Declared.NONE : meter.declared());
        }
        LOG.debug("chat state={} reason={} status={} elapsedMs={}", result.state(), result.reason(),
                result.status(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return result;
    }

    private ChatResult attempt(UUID id, ChatRequest request, ObservationSession meter,java.util.function.LongSupplier remaining) {
        if (request == null) return new ChatResult(UNSENT, INVALID, null, null);
        var lease = grants.claim(id, request.scope());
        if (lease == null) return new ChatResult(UNSENT, NEED_AUTH, null, null);
        long start = System.nanoTime();
        long budget = Math.min(limit.toNanos(), lease.remaining());
        ScheduledFuture<?> alarm = null;
        ChatResult result;
        try {
            if (budget < limit.toNanos()) return new ChatResult(UNSENT, NEED_AUTH, null, null);
            if (remaining.getAsLong()<limit.toNanos()) return new ChatResult(UNSENT,PLAN_EXPIRED,null,null);
            alarm = timer.schedule(() -> lease.stop(TIMEOUT), budget, TimeUnit.NANOSECONDS);
            result = exchange(request, lease, start, budget, meter);
        } catch (RejectedExecutionException closed) {
            result = new ChatResult(UNSENT, CANCELLED, null, null);
        } finally {
            if (alarm != null) alarm.cancel(false);
            grants.finish(id, OK);
        }
        var stop = lease.stopped();
        boolean interrupted = stop != OK || System.nanoTime() - start >= budget;
        if (lease.echoed())
            return new ChatResult(interrupted ? UNKNOWN : result.state(), UNSAFE, result.status(), null);
        if (interrupted)
            return new ChatResult(lease.sent() ? UNKNOWN : UNSENT, stop == OK ? TIMEOUT : stop, result.status(), null);
        return result;
    }

    // A single classic HTTP exchange on an already checked socket. No route planner,
    // authentication challenge handler, cookie store, follow-up or retry chain.
    private ChatResult exchange(ChatRequest req, Grants.Lease lease, long start, long budget, ObservationSession meter) {
        Integer status = null;
        Reason failure = INVALID;
        try (Socket tcp = new Socket(Proxy.NO_PROXY)) {
            if (lease.contaminated(req.model()) || lease.contaminated(req.text())
                    || lease.contaminated(req.scope().root()))
                return new ChatResult(UNSENT, UNSAFE, null, null);
            byte[] body = req.body();
            URI endpoint = req.scope().endpoint();
            String host = endpoint.getHost();
            int port = endpoint.getPort() < 0 ? 443 : endpoint.getPort();
            failure = TARGET;
            long remaining = budget - (System.nanoTime() - start);
            var address = dns.select(host, Math.min(TimeUnit.SECONDS.toNanos(3), remaining));
            var pinned = new InetSocketAddress(address, port);
            lease.attach(tcp);
            failure = CONNECTION;
            connect(tcp,pinned);
            failure = TLS;
            var socket = secure(tls,tcp,pinned,host);
            if (socket==null) return new ChatResult(UNSENT, TARGET, null, null);
            failure = CONNECTION;
            var conn = new DefaultBHttpClientConnectionFactory(HTTP, null).createConnection(meter == null ? socket : new MeteredSocket(socket,meter));
            var post = new HttpPost(endpoint);
            post.setHeader("Host", endpoint.getRawAuthority());
            post.setHeader("Connection", "close");
            post.setHeader("Content-Type", "application/json");
            post.setHeader("Content-Length", Integer.toString(body.length));
            post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
            if (System.nanoTime() - start >= budget) throw new TimeoutException();
            var protocol = req.scope().protocol();
            if (protocol == Protocol.MESSAGES) post.setHeader("anthropic-version","2023-06-01");
            post.setHeader(protocol.credentialHeader, lease.authorize());
            try {
                if (meter != null) meter.start();
                conn.sendRequestHeader(post);
            } finally {
                post.removeHeaders(protocol.credentialHeader);
            }
            conn.sendRequestEntity(post);
            conn.flush();
            var response = conn.receiveResponseHeader();
            status = response.getCode();
            for (var header : response.getHeaders())
                if (lease.contaminated(header.getName()) || lease.contaminated(header.getValue()))
                    return new ChatResult(RECEIVED, UNSAFE, status, null);
            if (status != 200) return ChatResponse.error(status);
            var type = response.getFirstHeader("Content-Type");
            if (type == null || !(req.stream() ? "text/event-stream" : "application/json").equalsIgnoreCase(type.getValue().split(";",2)[0].trim())
                    || response.containsHeader("Content-Encoding")
                    && !"identity".equalsIgnoreCase(response.getFirstHeader("Content-Encoding").getValue()))
                return new ChatResult(RECEIVED, PROTOCOL, status, null);
            conn.receiveResponseEntity(response);
            var entity = response.getEntity();
            if (entity == null) return new ChatResult(RECEIVED, PROTOCOL, status, null);
            if (protocol != Protocol.CHAT)
                return new NativeStream(req,meter,lease).read(entity.getContent(),MAX_BYTES);
            if (req.stream())
                return new StreamResponse(meter,lease::contaminated,lease::checkDelta,req.model()).read(entity.getContent(),MAX_BYTES);
            byte[] data = entity.getContent().readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) return new ChatResult(UNKNOWN, TOO_LARGE, status, null);
            // Closing the underlying TCP socket also aborts unread bodies without draining them.
            return ChatResponse.decode(req, data, lease);
        } catch (WrongPeer mismatch) {
            failure = TARGET;
        } catch (SocketTimeoutException | TimeoutException timeout) {
            failure = TIMEOUT;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure = CANCELLED;
        } catch (Exception ignored) {
            // Never propagate provider exceptions or protocol bytes outside this boundary.
        }
        return new ChatResult(lease.sent() ? UNKNOWN : UNSENT, failure, status, null);
    }

    static void connect(Socket tcp, InetSocketAddress pinned) throws IOException {
        tcp.connect(pinned,5000);
        if (!matches(tcp,pinned)) throw new WrongPeer();
    }

    static class WrongPeer extends IOException {}

    static SSLSocket secure(SSLSocketFactory tls,Socket tcp,InetSocketAddress pinned,String host) throws IOException {
        var socket=(SSLSocket)tls.createSocket(tcp,host,pinned.getPort(),true);
        var parameters=socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        socket.setSoTimeout(5000);
        socket.startHandshake();
        if (!matches(socket,pinned)) return null;
        socket.setSoTimeout(10000);
        return socket;
    }

    static boolean matches(Socket socket, InetSocketAddress expected) {
        return expected.equals(socket.getRemoteSocketAddress());
    }

    @Override public void close() {
        grants.clear();
        timer.shutdownNow();
        dns.close();
    }
}
