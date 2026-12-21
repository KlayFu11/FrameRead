package com.example.server.service;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.example.server.config.DatabaseClockConfig;
import com.example.server.dto.RetrievalSnapshot;
import com.example.server.mapper.AgentCheckpointMapper;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.MinioUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.minio.MinioClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import javax.sql.DataSource;
import java.time.Duration;

/** 定向同步修复只装配所需组件，不扫描应用、Web、MQ消费者或定时任务。 */
public final class RetrievalRepairCommand {
    private RetrievalRepairCommand() { }

    public static void main(String[] args) {
        if (args.length != 1 || !args[0].matches("[1-9][0-9]*")) {
            System.err.println("Usage: RetrievalRepairCommand <media-id>");
            System.exit(2);
        }
        long mediaId = Long.parseLong(args[0]);
        int exit = 0;
        try (var context = new SpringApplicationBuilder(MaintenanceConfig.class)
                .profiles("retrieval-maintenance")
                .web(WebApplicationType.NONE).properties("spring.main.banner-mode=off", "logging.level.root=WARN").run()) {
            AgentTelemetry telemetry = context.getBean(AgentTelemetry.class);
            String trace = telemetry.start(mediaId, "retrieval maintenance");
            try {
                RetrievalSnapshot result = context.getBean(RetrievalSnapshotService.class).repair(mediaId);
                System.out.println("retrieval_repair mediaId=" + mediaId + " localReady=true vectorReady="
                        + result.vectorReady() + " status=" + result.vectorStatus());
            } finally {
                telemetry.flush(trace);
                telemetry.clear();
            }
        } catch (Exception error) {
            System.err.println("retrieval_repair_failed mediaId=" + mediaId + " type=" + error.getClass().getSimpleName());
            exit = 1;
        }
        // 该进程独占模型/HTTP线程，关闭上下文后同步结束，不留下后台服务。
        System.exit(exit);
    }

    @Configuration(proxyBeanMethods = false)
    @Profile("retrieval-maintenance")
    @Import({DatabaseClockConfig.class, MediaLifecycleService.class, FixedMaterialStore.class, RetrievalSnapshotService.class,
            VideoChunkingService.class, QdrantVectorStore.class, EmbeddingUtils.class,
            DeepSeekUtils.class, AgentTelemetry.class})
    static class MaintenanceConfig {
        @Bean DataSource dataSource(@Value("${spring.datasource.url}") String url,
                                    @Value("${spring.datasource.username}") String user,
                                    @Value("${spring.datasource.password}") String password) {
            DriverManagerDataSource dataSource = new DriverManagerDataSource(url, user, password);
            return dataSource;
        }

        @Bean DataSourceTransactionManager transactionManager(DataSource source) { return new DataSourceTransactionManager(source); }
        @Bean ObjectMapper objectMapper() { return new ObjectMapper().findAndRegisterModules(); }

        @Bean SqlSessionFactory sqlSessionFactory(DataSource source) throws Exception {
            MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(source);
            SqlSessionFactory sessions = factory.getObject();
            sessions.getConfiguration().addMapper(MediaFileMapper.class);
            sessions.getConfiguration().addMapper(AgentCheckpointMapper.class);
            return sessions;
        }

        @Bean SqlSessionTemplate sqlSessionTemplate(SqlSessionFactory factory) { return new SqlSessionTemplate(factory); }
        @Bean MediaFileMapper mediaFileMapper(SqlSessionTemplate sessions) { return sessions.getMapper(MediaFileMapper.class); }
        @Bean AgentCheckpointMapper agentCheckpointMapper(SqlSessionTemplate sessions) { return sessions.getMapper(AgentCheckpointMapper.class); }

        @Bean LettuceConnectionFactory redisConnectionFactory(
                @Value("${spring.data.redis.host:localhost}") String host,
                @Value("${spring.data.redis.port:6379}") int port,
                @Value("${spring.data.redis.password:}") String password) {
            RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
            if (!password.isBlank()) config.setPassword(password);
            return new LettuceConnectionFactory(config);
        }

        @Bean StringRedisTemplate redisTemplate(LettuceConnectionFactory connections) { return new StringRedisTemplate(connections); }

        @Bean(name = "modelCallExecutor", destroyMethod = "shutdown")
        ThreadPoolTaskExecutor modelCallExecutor() {
            ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(1); executor.setMaxPoolSize(2); executor.setQueueCapacity(8);
            executor.setThreadNamePrefix("retrieval-repair-");
            return executor;
        }

        @Bean MinioUtils minioUtils(@Value("${minio.endpoint}") String endpoint,
                                    @Value("${minio.accessKey}") String access,
                                    @Value("${minio.secretKey}") String secret,
                                    @Value("${minio.bucketName}") String bucket) {
            var http = new okhttp3.OkHttpClient.Builder().callTimeout(Duration.ofSeconds(20))
                    .connectTimeout(Duration.ofSeconds(3)).readTimeout(Duration.ofSeconds(15)).build();
            MinioClient client = MinioClient.builder().endpoint(endpoint).credentials(access, secret).httpClient(http).build();
            return new MinioUtils(client, client, bucket, endpoint);
        }
    }
}
