import com.example.server.config.MinioConfig;

class InitializeObjects {
    public static void main(String[] args) {
        if (!"FrameRead-S12".equals(System.getenv("WSL_DISTRO_NAME"))
                || !"http://127.0.0.1:19000".equals(System.getenv("MINIO_ENDPOINT"))) {
            throw new IllegalStateException("Use only the dedicated S12 object endpoint");
        }
        new MinioConfig().minioClient(System.getenv("MINIO_ENDPOINT"),
                System.getenv("MINIO_ACCESS_KEY"), System.getenv("MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("MINIO_BUCKET", "media"), false);
        System.out.println("Production MinIO initialization completed on the dedicated endpoint");
        // 一次性入口在同步初始化完成后结束自身 JVM，不保留 SDK 的连接池线程。
        System.exit(0);
    }
}
