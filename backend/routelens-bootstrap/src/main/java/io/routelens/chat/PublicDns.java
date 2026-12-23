package io.routelens.chat;

import javax.naming.directory.InitialDirContext;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

final class PublicDns implements AutoCloseable {
    interface Lookup { List<InetAddress> resolve(String host) throws Exception; }

    private final Lookup lookup;
    private final Predicate<InetAddress> allowed;
    private final ExecutorService workers = new ThreadPoolExecutor(0, 8, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("chat-dns-", 0).factory());

    PublicDns() { this(PublicDns::records, PublicDns::global); }
    PublicDns(Lookup lookup, Predicate<InetAddress> allowed) {
        this.lookup = lookup;
        this.allowed = allowed;
    }

    InetAddress select(String host, long nanos) throws Exception {
        var job = workers.submit(() -> lookup.resolve(host));
        try {
            var addresses = List.copyOf(job.get(nanos, TimeUnit.NANOSECONDS));
            if (addresses.isEmpty() || !addresses.stream().allMatch(allowed)) throw new UnknownHostException();
            return addresses.getFirst();
        } finally {
            job.cancel(true);
        }
    }

    // Keep A and AAAA distinct. JVM address preferences must not hide a forbidden family.
    private static List<InetAddress> records(String host) throws Exception {
        var settings = new Hashtable<String,String>();
        settings.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
        settings.put("com.sun.jndi.dns.timeout.initial", "1000");
        settings.put("com.sun.jndi.dns.timeout.retries", "1");
        var dns = new InitialDirContext(settings);
        try {
            var result = new ArrayList<InetAddress>();
            for (String kind : List.of("A","AAAA")) {
                var attr = dns.getAttributes(host + ".", new String[]{kind}).get(kind);
                if (attr == null) continue;
                for (int i = 0; i < attr.size(); i++) {
                    String literal = (String) attr.get(i);
                    if (!literal.matches("[0-9a-fA-F:.]+")) throw new UnknownHostException();
                    var ip = InetAddress.getByName(literal);
                    if (kind.equals("AAAA") != (ip instanceof Inet6Address)) throw new UnknownHostException();
                    result.add(ip);
                }
            }
            return result;
        } finally { dns.close(); }
    }

    // IANA IPv4/IPv6 Special-Purpose Address Registries, reviewed 2026-12-23.
    // Reject entire special prefixes including globally reachable exceptions.
    static boolean global(InetAddress address) {
        try {
            if (NetworkInterface.getByInetAddress(address) != null) return false;
        } catch (SocketException unavailable) { return false; }
        byte[] bytes = address.getAddress();
        int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255;
        if (bytes.length == 16) {
            int prefix = (a << 8) | b;
            return (a & 224) == 32 && prefix != 0x2002
                    && !(prefix == 0x2001 && (c < 2 || c == 13 && bytes[3] == (byte) 0xb8))
                    && !(prefix == 0x2620 && c == 0 && bytes[3] == 79 && bytes[4] == (byte)128 && bytes[5] == 0)
                    && !(prefix == 0x3fff && c < 16);
        }
        return switch (a) {
            case 0, 10, 127 -> false;
            case 100 -> b < 64 || b >= 128;
            case 169 -> b != 254;
            case 172 -> b < 16 || b > 31;
            case 192 -> !(b == 168 || b == 0 && (c == 0 || c == 2) || b == 31 && c == 196
                    || b == 52 && c == 193 || b == 88 && c == 99 || b == 175 && c == 48);
            case 198 -> b != 18 && b != 19 && !(b == 51 && c == 100);
            case 203 -> b != 0 || c != 113;
            default -> a < 224;
        };
    }

    @Override public void close() { workers.shutdownNow(); }
}
