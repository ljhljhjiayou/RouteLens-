package io.routelens.chat;

import java.net.*;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PublicDnsTest {
    @Test void checkAllBeforeConnecting() throws Exception {
        var good = InetAddress.getByName("8.8.8.8");
        assertTrue(PublicDns.global(good));
        assertTrue(PublicDns.global(InetAddress.getByName("2606:4700:4700::1111")));
        for (String literal : List.of("10.0.0.1","169.254.169.254","127.0.0.1","192.168.1.1","172.31.0.1",
                "100.64.0.1","198.18.0.1","192.0.2.1","224.0.0.1","::1","::","fe80::1","fc00::1","2001:db8::1",
                "64:ff9b::1","2002::1","::ffff:127.0.0.1","3fff::1")) {
            try (var dns = new PublicDns(h -> List.of(good, InetAddress.getByName(literal)), PublicDns::global)) {
                assertThrows(UnknownHostException.class, () -> dns.select("relay.example", 1000000000));
            }
        }
        try (var dns = new PublicDns(h -> List.of(), PublicDns::global)) {
            assertThrows(UnknownHostException.class, () -> dns.select("relay.example", 1000000000));
        }
        try (var dns = new PublicDns(h -> { Thread.sleep(5000); return List.of(good); }, PublicDns::global)) {
            assertThrows(TimeoutException.class, () -> dns.select("relay.example", 1000000));
        }
    }
}
