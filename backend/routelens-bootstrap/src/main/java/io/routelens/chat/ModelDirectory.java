package io.routelens.chat;

import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnectionFactory;
import org.springframework.stereotype.Component;
import static io.routelens.chat.ChatResult.Reason.*;

@Component
public final class ModelDirectory implements AutoCloseable {
    public record Result(String status,String reason,List<String> ids,boolean partial) {
        @Override public String toString() { return "Directory["+status+"]"; }
        public static Result error(String reason) {
            return new Result(switch (reason) {
                case "UNSAFE","EMPTY","INVALID","IN_PROGRESS","ALREADY_HANDLED" -> reason;
                default -> "UNAVAILABLE";
            },reason,List.of(),false);
        }
    }

    static final int MAX=1024*1024;
    private final PublicDns dns;
    private final SSLSocketFactory tls;
    private final long timeout;
    private final ScheduledThreadPoolExecutor timer=new ScheduledThreadPoolExecutor(2,
            Thread.ofPlatform().daemon().name("directory-timeout-",0).factory());
    private final Grants grants;

    public ModelDirectory() {
        this(new PublicDns(),(SSLSocketFactory)SSLSocketFactory.getDefault(),Duration.ofSeconds(10));
    }

    ModelDirectory(PublicDns dns,SSLSocketFactory tls,Duration limit) {
        this.dns=dns;
        this.tls=tls;
        timeout=limit.toNanos();
        grants=new Grants(System::nanoTime,8,timeout);
        timer.setRemoveOnCancelPolicy(true);
    }

    public Result query(ChatRequest.Scope scope,char[] secret) {
        var id=grants.register(scope,secret);
        var lease=grants.claim(id,scope);
        if (lease==null) return Result.error("TIMEOUT");
        ScheduledFuture<?> alarm=null;
        try (var tcp=new Socket(Proxy.NO_PROXY)) {
            if (lease.contaminated(scope.root())) return Result.error("UNSAFE");
            lease.attach(tcp);
            alarm=timer.schedule(()->lease.stop(TIMEOUT),lease.remaining(),TimeUnit.NANOSECONDS);
            var uri=URI.create(scope.root()+"/models");
            var ip=dns.select(uri.getHost(),Math.min(lease.remaining(),TimeUnit.SECONDS.toNanos(3)));
            var peer=new InetSocketAddress(ip,uri.getPort()<0?443:uri.getPort());
            ChatAccess.connect(tcp,peer);
            var socket=ChatAccess.secure(tls,tcp,peer,uri.getHost());
            if (socket==null) return Result.error("TARGET");
            var conn=new DefaultBHttpClientConnectionFactory(ChatAccess.HTTP,null).createConnection(socket);
            var get=new HttpGet(uri);
            get.setHeader("Host",uri.getRawAuthority());
            get.setHeader("Connection","close");
            get.setHeader("Accept","application/json");
            var protocol=scope.protocol();
            if (protocol==Protocol.MESSAGES) get.setHeader("anthropic-version","2023-06-01");
            get.setHeader(protocol.credentialHeader,lease.authorize());
            try { conn.sendRequestHeader(get); }
            finally { get.removeHeaders(protocol.credentialHeader); }
            conn.flush();
            var res=conn.receiveResponseHeader();
            for (var header:res.getHeaders())
                if (lease.contaminated(header.getName()) || lease.contaminated(header.getValue()))
                    return Result.error("UNSAFE");
            if (res.getCode()==404) return Result.error("NOT_FOUND");
            if (res.getCode()!=200) return Result.error(ChatResponse.error(res.getCode()).reason().name());
            var type=res.getFirstHeader("Content-Type");
            if (type==null || !"application/json".equalsIgnoreCase(type.getValue().split(";",2)[0].trim())
                    || res.containsHeader("Content-Encoding") && !"identity".equalsIgnoreCase(res.getHeader("Content-Encoding").getValue()))
                return Result.error("INVALID");
            conn.receiveResponseEntity(res);
            var entity=res.getEntity();
            if (entity==null) return Result.error("INVALID");
            if (entity.getContentLength()>MAX) return Result.error("TOO_LARGE");
            byte[] bytes=entity.getContent().readNBytes(MAX+1);
            try {
                if (bytes.length>MAX) return Result.error("TOO_LARGE");
                var result=parse(bytes,lease);
                return lease.remaining()>0 ? result : Result.error("TIMEOUT");
            } finally { Arrays.fill(bytes,(byte)0); }
        } catch (TimeoutException | SocketTimeoutException timeout) {
            return Result.error("TIMEOUT");
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            return Result.error("CANCELLED");
        } catch (Exception failure) {
            if (lease.remaining()<=0 || lease.stopped()==TIMEOUT) return Result.error("TIMEOUT");
            return Result.error(failure instanceof SSLException?"TLS":lease.sent()?"CONNECTION":"TARGET");
        } finally {
            if (alarm!=null) alarm.cancel(false);
            grants.finish(id,OK);
        }
    }

    static Result parse(byte[] bytes,Grants.Lease lease) {
        try {
            var root=ChatResponse.JSON.readTree(bytes);
            var data=root.path("data");
            if (!data.isArray()) return Result.error("INVALID");
            var ids=new LinkedHashSet<String>();
            boolean partial=root.path("has_more").asBoolean();
            // 扫完原序列，再检查去重后的可见序列，不能在第 200 项提前交付。
            for (var row:data) {
                String id=row.path("id").textValue();
                if (id!=null && lease.checkDelta(id)) return Result.error("UNSAFE");
                if (!PlanningInput.model(id)) { partial=true; continue; }
                if (ids.size()<200) ids.add(id);
                else if (!ids.contains(id)) partial=true;
            }
            if (ids.isEmpty()) return Result.error(data.isEmpty()?"EMPTY":"INVALID");
            lease.resetBoundary();
            for (var id:ids) if (lease.checkDelta(id)) return Result.error("UNSAFE");
            return new Result(partial?"PARTIAL":"AVAILABLE","OK",List.copyOf(ids),partial);
        } catch (IOException malformed) {
            return Result.error("INVALID");
        }
    }

    @Override public void close() { grants.clear(); timer.shutdownNow(); dns.close(); }
}
