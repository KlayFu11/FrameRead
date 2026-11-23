package com.example.server.service;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

/** 独立本地运维入口，不启动 Web、消息消费者、定时任务或模型客户端。 */
public final class MediaCleanupCommand {
    private MediaCleanupCommand() { }

    public static void main(String[] args) throws Exception {
        if ((args.length != 1 && args.length != 3) || !args[0].matches("[1-9][0-9]*")
                || (args.length == 3 && (!"--confirm-no-late-write".equals(args[1])
                || !args[2].matches("[0-9a-f-]{36}")))) {
            throw new IllegalArgumentException("Usage: MediaCleanupCommand <media-id> [--confirm-no-late-write <candidate-token>]");
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        String url = System.getenv("DB_URL");
        dataSource.setUrl(url == null || url.isBlank()
                ? "jdbc:mysql://localhost:3307/media_db?useSSL=false&serverTimezone=Asia/Shanghai&characterEncoding=utf-8&allowPublicKeyRetrieval=true"
                : url);
        dataSource.setUsername(required("DB_USERNAME"));
        dataSource.setPassword(required("DB_PASSWORD"));
        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        SqlSessionFactory factory = factoryBean.getObject();
        factory.getConfiguration().addMapper(MediaFileMapper.class);
        SqlSessionTemplate session = new SqlSessionTemplate(factory);
        MediaFileMapper mapper = session.getMapper(MediaFileMapper.class);
        DataSourceTransactionManager transactions = new DataSourceTransactionManager(dataSource);
        MediaLifecycleService lifecycle = new MediaLifecycleService(mapper, transactions, new ObjectMapper());
        MediaCleanupService cleanup = new MediaCleanupService(mapper, lifecycle, transactions, List.of(), 5, 1000);
        if (args.length == 3) {
            // 运维必须先取得远端写入停止的证据；超时和进程退出本身不能作为该证据。
            lifecycle.settleCandidate(Long.valueOf(args[0]), args[2], true);
        } else {
            cleanup.retryExhausted(Long.valueOf(args[0]));
        }
        System.out.println("cleanup_retry_scheduled mediaId=" + args[0]);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }
}
