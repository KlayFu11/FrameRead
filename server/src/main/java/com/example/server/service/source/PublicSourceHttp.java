package com.example.server.service.source;

import com.example.server.common.ErrorCode;
import com.example.server.config.SourceProperties;
import com.example.server.exception.SourceException;
import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@Component
public class PublicSourceHttp implements SourceHttp {
    private final SourceProperties properties;
    private final SourceNetworkPolicy policy;
    private final Dns resolver;

    @Autowired
    public PublicSourceHttp(SourceProperties properties, SourceNetworkPolicy policy) { this(properties, policy, Dns.SYSTEM); }

    public PublicSourceHttp(SourceProperties properties, SourceNetworkPolicy policy, Dns resolver) {
        this.properties = properties;
        this.policy = policy;
        this.resolver = resolver;
    }

    @Override
    public Reply get(URI initial, Instant deadline) {
        return get(initial, deadline, properties.getMetadataMaxBytes());
    }

    @Override
    public Reply get(URI initial, Instant deadline, int maximumBytes) {
        return get(initial, deadline, maximumBytes, null);
    }

    @Override
    public Reply getBilibiliPlayer(URI initial, Instant deadline) {
        if (!"https".equalsIgnoreCase(initial.getScheme()) || !"api.bilibili.com".equalsIgnoreCase(initial.getHost())
                || (initial.getPort() != -1 && initial.getPort() != 443) || initial.getRawUserInfo() != null
                || initial.getRawFragment() != null || !"/x/player/wbi/v2".equals(initial.getRawPath())) {
            throw new SourceException(ErrorCode.INVALID_ARGUMENT, "NETWORK_TARGET_REJECTED", "RESOLUTION", "登录态请求目标不被允许");
        }
        remaining(deadline);
        return get(initial, deadline, properties.getMetadataMaxBytes(), new BilibiliCredentials(properties).readCookie());
    }

    private Reply get(URI initial, Instant deadline, int maximumBytes, String cookie) {
        if (maximumBytes <= 0 || maximumBytes > 16_777_216) throw new IllegalArgumentException("Invalid source response bound");
        URI current = initial;
        Set<String> visited = new HashSet<>();
        for (int hop = 0; hop <= properties.getMaxRedirects(); hop++) {
            policy.parse(current.toString());
            if (!visited.add(current.toString())) throw shortLinkFailure();
            ResponseData result = request(current, deadline, maximumBytes, hop == 0 ? cookie : null);
            if (result.status >= 300 && result.status < 400) {
                if (result.location == null || hop == properties.getMaxRedirects()) throw shortLinkFailure();
                try { current = current.resolve(result.location); }
                catch (IllegalArgumentException failure) { throw shortLinkFailure(); }
                continue;
            }
            return new Reply(current, result.status, result.body);
        }
        throw shortLinkFailure();
    }

    private ResponseData request(URI uri, Instant deadline, int maximumBytes, String cookie) {
        for (int attempt = 1; attempt <= properties.getHttpAttempts(); attempt++) {
            Instant requestDeadline = Instant.now().plusMillis(Math.min(remaining(deadline), properties.getHttpMs()));
            List<InetAddress> addresses = resolve(uri.getHost(), remaining(requestDeadline));
            if (addresses.isEmpty()) throw resolutionFailure(null);
            addresses.forEach(policy::approve);
            OkHttpClient client = client(uri, addresses, requestDeadline);
            Request.Builder request = new Request.Builder().url(uri.toString())
                    .header("User-Agent", "FrameRead/1.0").header("Accept", "application/json,text/html;q=0.9,*/*;q=0.8");
            if (cookie != null) request.header("Cookie", cookie);
            try (Response response = client.newCall(request.build()).execute()) {
                if (transientStatus(response.code()) && attempt < properties.getHttpAttempts()) continue;
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                if (response.body() != null) {
                    try (var body = response.body().byteStream()) {
                        byte[] buffer = new byte[8192];
                        for (int size; (size = body.read(buffer)) >= 0;) {
                            remaining(deadline);
                            if (output.size() + size > maximumBytes) throw new SourceException(ErrorCode.PAYLOAD_TOO_LARGE,
                                    "SOURCE_RESPONSE_TOO_LARGE", "RESOLUTION", "来源响应超过允许大小");
                            output.write(buffer, 0, size);
                        }
                    }
                }
                return new ResponseData(response.code(), response.header("Location"), output.toByteArray());
            } catch (IOException failure) {
                if (!Instant.now().isBefore(deadline)) throw timeout();
                if (!transientFailure(failure) || attempt == properties.getHttpAttempts()) throw resolutionFailure(failure);
            } finally {
                client.connectionPool().evictAll();
                client.dispatcher().executorService().shutdown();
            }
        }
        throw resolutionFailure(null);
    }

    OkHttpClient client(URI uri, List<InetAddress> addresses, Instant deadline) {
        return new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectionPool(new ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .dns(host -> {
                    if (!host.equalsIgnoreCase(uri.getHost())) throw new java.net.UnknownHostException("Unexpected source host");
                    return addresses;
                }).callTimeout(Duration.ofMillis(remaining(deadline))).build();
    }

    private static boolean transientStatus(int status) {
        return status == 408 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    private static boolean transientFailure(IOException error) {
        return !Thread.currentThread().isInterrupted() && (error instanceof java.net.SocketException ||
                error instanceof java.net.SocketTimeoutException || error instanceof java.io.EOFException);
    }

    private List<InetAddress> resolve(String host, long millis) {
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        var future = pool.submit(() -> List.copyOf(resolver.lookup(host)));
        try { return future.get(millis, TimeUnit.MILLISECONDS); }
        catch (java.util.concurrent.TimeoutException failure) { future.cancel(true); throw timeout(); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw timeout(); }
        catch (java.util.concurrent.ExecutionException failure) { throw resolutionFailure(failure.getCause()); }
        finally { pool.shutdownNow(); }
    }

    private long remaining(Instant deadline) {
        long millis = Duration.between(Instant.now(), deadline).toMillis();
        if (millis <= 0) throw timeout();
        return millis;
    }

    private SourceException timeout() { return new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_TIMEOUT", "RESOLUTION", "来源解析已到期限"); }
    private SourceException shortLinkFailure() { return new SourceException(ErrorCode.INVALID_ARGUMENT, "INVALID_SHORT_LINK_TARGET", "RESOLUTION", "短链未指向可确认的单视频"); }
    private SourceException resolutionFailure(Throwable cause) { return new SourceException(ErrorCode.SERVICE_UNAVAILABLE, "SOURCE_RESOLUTION_FAILED", "RESOLUTION", "来源解析暂时失败", cause); }
    private record ResponseData(int status, String location, byte[] body) { }
}
