import com.example.server.config.SourceProperties;
import com.example.server.dto.FixedMediaMaterials.TextMaterial;
import com.example.server.exception.SourceException;
import com.example.server.service.SubtitleSelectionService;
import com.example.server.service.source.BoundedSourceExecutor;
import com.example.server.service.source.PublicSourceHttp;
import com.example.server.service.source.SourceExecutor;
import com.example.server.service.source.SourceHttp;
import com.example.server.service.source.SourceIdentity;
import com.example.server.service.source.SourceNetworkPolicy;
import com.example.server.service.source.SourceService;
import com.example.server.service.source.SourceSubtitleService;
import com.example.server.service.source.SubtitleCandidate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.ResourcePropertySource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class InspectPlatformSubtitles {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> HOSTS = Set.of("www.bilibili.com", "bilibili.com", "b23.tv", "www.b23.tv",
            "www.youtube.com", "youtube.com", "m.youtube.com", "youtu.be");

    public static void main(String[] args) {
        int status;
        try {
            status = run(args);
        } catch (Exception failure) {
            // 不输出异常消息或堆栈，底层异常可能包含私有工具材料或本地凭据路径。
            System.err.println("{\"ok\":false,\"scope\":\"PLATFORM_SUBTITLE_PROBE_ONLY\",\"reason\":\"PROBE_SETUP_FAILED\"}");
            status = 1;
        }
        System.exit(status);
    }

    private static int run(String[] args) throws Exception {
        if (args.length < 1 || args.length > 8) {
            System.err.println("Usage: java -cp CLASSPATH scripts/acceptance/InspectPlatformSubtitles.java PUBLIC_VIDEO_URL [PUBLIC_VIDEO_URL ...] (maximum 8)");
            return 2;
        }
        Path root = Path.of("").toRealPath();
        Path state = root.resolve("runtime/s12");
        if (!"FrameRead-S12".equals(System.getenv("WSL_DISTRO_NAME")) || root.startsWith("/mnt")
                || !Files.isDirectory(state) || !Files.isRegularFile(root.resolve("server/target/classes/application.properties"))
                || !"unix:///var/run/docker.sock".equals(System.getenv("DOCKER_HOST"))
                || !state.resolve("docker-config").toString().equals(System.getenv("DOCKER_CONFIG"))
                || nonblank("DOCKER_CONTEXT") || nonblank("DOCKER_TLS_VERIFY") || nonblank("DOCKER_CERT_PATH")) {
            System.err.println("{\"ok\":false,\"reason\":\"DEDICATED_S12_ENVIRONMENT_REQUIRED\"}");
            return 2;
        }
        // 仅绑定现有来源配置；不启动 Spring、消息消费者、数据库或模型装配。
        var environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new ResourcePropertySource("classpath:application.properties"));
        SourceProperties properties = Binder.get(environment).bind("frameread.source", Bindable.of(SourceProperties.class))
                .orElseGet(SourceProperties::new);
        properties.validate();
        if (!"docker".equals(properties.getDockerExecutable()) || properties.getRuntimeImage().isBlank()) {
            System.err.println("{\"ok\":false,\"reason\":\"SOURCE_RUNTIME_CONFIGURATION_REQUIRED\"}");
            return 2;
        }
        var policy = new SourceNetworkPolicy(properties);
        var http = new PublicSourceHttp(properties, policy);
        var executor = new BoundedSourceExecutor(properties);
        var resolver = new SourceService(properties, http, executor);
        Path scratch = Files.createTempDirectory(state, "subtitle-probe-");
        boolean allAdopted = true;
        for (int index = 0; index < args.length; index++) {
            var result = new LinkedHashMap<String, Object>();
            result.put("sample", index + 1);
            result.put("scope", "PLATFORM_SUBTITLE_PROBE_ONLY");
            result.put("observedAt", Instant.now().toString());
            result.put("scratchRetained", true);
            result.put("adopted", false);
            String phase = "INPUT";
            try {
                URI uri = policy.parse(args[index]);
                if (!"https".equalsIgnoreCase(uri.getScheme()) || !HOSTS.contains(uri.getHost().toLowerCase(java.util.Locale.ROOT))
                        || (uri.getPort() != -1 && uri.getPort() != 443) || uri.getRawFragment() != null) {
                    throw new IllegalArgumentException("Public platform URL required");
                }
                Path directory = Files.createDirectory(scratch.resolve("sample-" + (index + 1)));
                phase = "MEMBER_RESOLUTION";
                SourceIdentity identity = resolver.resolve(uri.toString(), directory, Instant.now().plusSeconds(180)).identity();
                if (!Set.of("BILIBILI", "YOUTUBE").contains(identity.sourceType())) throw new IllegalArgumentException("Platform required");
                result.put("platform", identity.sourceType());
                result.put("videoId", identity.videoId());
                result.put("part", identity.part());
                result.put("memberId", identity.memberId());
                result.put("durationSeconds", identity.durationSeconds());
                phase = "SUBTITLE_SELECTION";
                var subtitles = new ObservedSubtitles(properties, executor, http);
                TextMaterial material = new SubtitleSelectionService(subtitles, JSON).select(identity, directory);
                result.put("candidateCount", subtitles.candidateCount);
                result.put("candidateTypes", subtitles.candidateTypes);
                Map<String, Long> attempts = new LinkedHashMap<>();
                material.attempts().forEach(attempt -> attempts.merge(
                        token(attempt.outcome()) + ":" + token(attempt.reason()), 1L, Long::sum));
                result.put("attemptCounts", attempts);
                boolean adopted = "SUBTITLE".equals(material.kind());
                result.put("adopted", adopted);
                result.put("ok", adopted);
                if (adopted) {
                    result.put("language", token(material.language()));
                    result.put("subtitleType", token(material.subtitleType()));
                    result.put("format", token(material.originalFormat()));
                    result.put("originalBytes", material.original().length);
                    result.put("originalSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(material.original())));
                    result.put("cueCount", material.observations().size());
                    result.put("firstStartMs", material.observations().stream().mapToLong(observation -> observation.startMs()).min().orElseThrow());
                    result.put("lastEndMs", material.observations().stream().mapToLong(observation -> observation.endMs()).max().orElseThrow());
                } else {
                    allAdopted = false;
                    result.put("reason", "NO_ADOPTABLE_SUBTITLE");
                }
            } catch (Exception failure) {
                allAdopted = false;
                result.put("ok", false);
                result.put("phase", phase);
                result.put("reason", failure instanceof SourceException source ? token(source.reason()) : "PROBE_FAILED");
            }
            System.out.println(JSON.writeValueAsString(result));
        }
        return allAdopted ? 0 : 1;
    }

    private static boolean nonblank(String name) {
        String value = System.getenv(name);
        return value != null && !value.isBlank();
    }

    private static String token(String value) {
        return value == null ? "NONE" : value.matches("[A-Za-z0-9_.:-]{1,128}") ? value : "UNRECOGNIZED";
    }

    private static final class ObservedSubtitles extends SourceSubtitleService {
        private int candidateCount;
        private List<String> candidateTypes = List.of();

        private ObservedSubtitles(SourceProperties properties, SourceExecutor executor, SourceHttp http) {
            super(properties, executor, http);
        }

        @Override public List<SubtitleCandidate> list(SourceIdentity identity, Path directory, Instant deadline) {
            List<SubtitleCandidate> candidates = super.list(identity, directory, deadline);
            candidateCount = candidates.size();
            candidateTypes = candidates.stream().map(candidate -> token(candidate.type())).distinct().sorted().toList();
            return candidates;
        }
    }
}
