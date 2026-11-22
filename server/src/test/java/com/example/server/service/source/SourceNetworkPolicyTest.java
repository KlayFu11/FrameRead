package com.example.server.service.source;

import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SourceNetworkPolicyTest {
    @Test
    void publicIpv4AndIpv6AreAllowedButPrivateReservedAndDeploymentAddressesAreRejected() throws Exception {
        SourceProperties properties = new SourceProperties();
        properties.setDeniedNetworks(List.of("8.8.8.0/24", "2606:4700::/32"));
        SourceNetworkPolicy policy = new SourceNetworkPolicy(properties);
        assertDoesNotThrow(() -> policy.approve(InetAddress.getByName("1.1.1.1")));
        assertDoesNotThrow(() -> policy.approve(InetAddress.getByName("2001:4860:4860::8888")));
        for (String value : List.of("0.0.0.0", "127.0.0.1", "10.1.1.1", "169.254.169.254", "100.64.1.1", "192.0.2.1", "198.18.1.1", "224.0.0.1", "8.8.8.8", "::1", "::ffff:127.0.0.1", "fc00::1", "fe80::1", "2001:db8::1", "2002:7f00:1::", "2606:4700:4700::1111")) {
            SourceException failure = assertThrows(SourceException.class, () -> policy.approve(InetAddress.getByName(value)), value);
            assertEquals("NETWORK_TARGET_REJECTED", failure.reason());
        }
    }

    @Test
    void invalidSchemesCredentialsPortsAndLocalLiteralsNeverReachDnsOrTool() {
        SourceNetworkPolicy policy = new SourceNetworkPolicy(new SourceProperties());
        for (String value : List.of("file:///etc/passwd", "https://user:secret@example.com/video", "http://example.com:0/x", "http://example.com:65536/x", "http://127.0.0.1/video", "http://[::1]/video")) {
            assertThrows(SourceException.class, () -> policy.parse(value), value);
        }
    }
}
