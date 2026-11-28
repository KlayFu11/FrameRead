import com.example.server.ServerApplication;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;

class RunOfflineEvaluation {
    public static void main(String[] args) throws Exception {
        Path root = Path.of("/root/frameread-s12");
        if (args.length != 1 || !"FrameRead-S12".equals(System.getenv("WSL_DISTRO_NAME"))
                || !Path.of("").toRealPath().equals(root)) throw new IllegalArgumentException("Dedicated S12 checkout required");
        Path output = Path.of(args[0]).toAbsolutePath().normalize();
        if (!output.getParent().equals(root.resolve("runtime/s12")) || Files.exists(output)) {
            throw new IllegalArgumentException("Use a new direct runtime/s12 child");
        }
        // ApplicationRunner 返回后关闭本次上下文；结果由逐例断言判定，不能以启动成功代替评估通过。
        try (var context = SpringApplication.run(ServerApplication.class,
                "--server.port=0", "--agent.evaluation.enabled=true",
                "--agent.evaluation.output-directory=" + output)) {
            if (!Files.isDirectory(output)) throw new IllegalStateException("Evaluation artifacts were not created");
        }
    }
}
