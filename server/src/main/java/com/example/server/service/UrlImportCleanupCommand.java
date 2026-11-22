package com.example.server.service;

import com.example.server.config.UrlImportProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 本地维护仅重开清理预算，不启动 Web、扫描、下载或业务发布。 */
public final class UrlImportCleanupCommand {
    private UrlImportCleanupCommand() { }

    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("Usage: UrlImportCleanupCommand <preparation-id>");
        UrlImportStore.validateId(args[0]);
        var database = new DriverManagerDataSource(required("DB_URL"), required("DB_USERNAME"), required("DB_PASSWORD"));
        UrlImportStore store = new UrlImportStore(new JdbcTemplate(database), new DataSourceTransactionManager(database),
                new ObjectMapper(), null, new UrlImportProperties());
        int reset = store.retryExhausted(args[0]);
        System.out.println("url_import_cleanup_retry_scheduled resources=" + reset);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }
}
