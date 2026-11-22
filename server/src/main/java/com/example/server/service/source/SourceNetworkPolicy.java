package com.example.server.service.source;

import com.example.server.common.ErrorCode;
import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;

@Component
public class SourceNetworkPolicy {
    private static final List<String> SPECIAL = List.of("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10",
            "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24",
            "192.88.99.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24",
            "224.0.0.0/4", "240.0.0.0/4", "2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20");
    private final List<String> denied;

    public SourceNetworkPolicy(SourceProperties properties) {
        denied = List.copyOf(properties.getDeniedNetworks());
        for (String cidr : denied) validateCidr(cidr);
    }

    public URI parse(String value) {
        try {
            if (value == null || value.length() > 8192 || value.chars().anyMatch(ch -> ch <= 32 || ch == 127)) throw new IllegalArgumentException();
            URI uri = URI.create(value);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) ||
                    uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() == 0 || uri.getPort() > 65535 ||
                    uri.getHost().endsWith(".") || uri.getHost().contains("%")) throw new IllegalArgumentException();
            String host = uri.getHost().replace("[", "").replace("]", "");
            if (host.contains(":") || host.matches("[0-9.]+")) approve(InetAddress.getByName(host));
            return uri;
        } catch (SourceException failure) {
            throw failure;
        } catch (IllegalArgumentException | UnknownHostException failure) {
            throw new SourceException(ErrorCode.INVALID_ARGUMENT, "INVALID_SOURCE_URL", "INPUT", "仅支持合法的公网 HTTP(S) 单视频链接");
        }
    }

    public void approve(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress() ||
                address.isSiteLocalAddress() || address.isMulticastAddress() ||
                (bytes.length == 16 && (bytes[0] & 0xe0) != 0x20) ||
                SPECIAL.stream().anyMatch(cidr -> contains(cidr, address)) || denied.stream().anyMatch(cidr -> contains(cidr, address))) {
            throw new SourceException(ErrorCode.INVALID_ARGUMENT, "NETWORK_TARGET_REJECTED", "INPUT", "来源目标不允许访问");
        }
    }

    private static void validateCidr(String cidr) {
        try {
            String[] pieces = cidr.split("/", -1);
            if (pieces.length != 2 || !pieces[0].matches("[0-9a-fA-F:.]+")) throw new IllegalArgumentException();
            int bits = Integer.parseInt(pieces[1]);
            int maximum = InetAddress.getByName(pieces[0]).getAddress().length * 8;
            if (bits < 0 || bits > maximum) throw new IllegalArgumentException();
        } catch (Exception failure) { throw new IllegalArgumentException("Invalid source denied network"); }
    }

    private static boolean contains(String cidr, InetAddress address) {
        try {
            String[] pieces = cidr.split("/");
            byte[] network = InetAddress.getByName(pieces[0]).getAddress();
            byte[] actual = address.getAddress();
            if (network.length != actual.length) return false;
            int bits = Integer.parseInt(pieces[1]);
            for (int index = 0; index < network.length && bits > 0; index++, bits -= 8) {
                int mask = 0xff << (8 - Math.min(8, bits));
                if ((network[index] & mask) != (actual[index] & mask)) return false;
            }
            return true;
        } catch (UnknownHostException failure) { throw new IllegalArgumentException("Invalid source denied network", failure); }
    }
}
