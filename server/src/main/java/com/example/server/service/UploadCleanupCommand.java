package com.example.server.service;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.example.server.config.UploadProperties;
import com.example.server.mapper.MediaFileMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 本地预算重试入口，不启动 Web、定时任务、MQ 或模型。 */
public final class UploadCleanupCommand {
    private UploadCleanupCommand() { }

    public static void main(String[] args) throws Exception {
        UploadProperties properties = configuration(args);
        DriverManagerDataSource source = new DriverManagerDataSource(required("DB_URL"), required("DB_USERNAME"), required("DB_PASSWORD"));
        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(source);
        var factory = factoryBean.getObject();
        factory.getConfiguration().addMapper(MediaFileMapper.class);
        SqlSessionTemplate sql = new SqlSessionTemplate(factory);
        UploadSessionStore store = new UploadSessionStore(new JdbcTemplate(source), new DataSourceTransactionManager(source),
                new ObjectMapper(), sql.getMapper(MediaFileMapper.class), properties);
        int count = store.retryExhausted(args[0]);
        System.out.println("upload_cleanup_retry_scheduled uploadId=" + args[0] + " resources=" + count);
    }

    static UploadProperties configuration(String[] args) {
        if (args.length < 1 || args.length > 2)
            throw new IllegalArgumentException("Usage: UploadCleanupCommand <upload-id> [max-attempts]");
        UploadSessionStore.validateId(args[0]);
        UploadProperties properties = new UploadProperties();
        if (args.length == 2) properties.setMaxAttempts(Integer.parseInt(args[1]));
        properties.validate();
        return properties;
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }
}
