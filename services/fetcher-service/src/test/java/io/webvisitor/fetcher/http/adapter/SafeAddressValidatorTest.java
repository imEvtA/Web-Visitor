package io.webvisitor.fetcher.http.adapter;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafeAddressValidatorTest {

    @Test
    void blocksFullIanaIpv4AndIpv6ReservedRangesIncludingFf00() throws Exception {
        String[] blocked = {
                "0.0.0.1", "10.0.0.1", "100.64.0.1", "127.0.0.1", "169.254.169.254",
                "172.16.5.4", "192.168.1.1", "198.18.0.1", "224.0.0.1", "240.0.0.1",
                "::", "::1", "fc00::1", "fd12:3456::1", "fe80::1", "ff02::1", "::ffff:127.0.0.1", "64:ff9b::1"
        };
        for (String ip : blocked) {
            assertTrue(SafeAddressValidator.isBlockedAddress(InetAddress.getByName(ip)), "Expected blocked: " + ip);
        }
        assertFalse(SafeAddressValidator.isBlockedAddress(InetAddress.getByName("93.184.216.34")));
    }

    @Test
    void rejectsUserinfoNonCanonicalNumericIpsAndDnsRebinding() throws Exception {
        SafeAddressValidator validator = new SafeAddressValidator(host -> {
            if ("rebind.example".equals(host)) {
                return new InetAddress[]{InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1")};
            }
            return new InetAddress[]{InetAddress.getByName("93.184.216.34")};
        });

        assertThrows(IllegalArgumentException.class,
                () -> validator.validateUriSyntax(URI.create("https://user:pass@example.com/"), true, true));
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateUriSyntax(URI.create("http://2130706433/"), true, true));
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateUriSyntax(URI.create("http://0x7f000001/"), true, true));
        assertThrows(IllegalArgumentException.class,
                () -> validator.validateUriSyntax(URI.create("http://0177.0.0.1/"), true, true));
        assertThrows(SecurityException.class,
                () -> validator.resolveAndPinSafeAddress(URI.create("https://rebind.example/data")));

        InetAddress pinned = validator.resolveAndPinSafeAddress(URI.create("https://public.example/data"));
        assertEquals("93.184.216.34", pinned.getHostAddress());
    }
}
