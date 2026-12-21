package com.example.server.service;

import com.example.server.mapper.MediaFileMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class RetrievalRepairConfigurationTest {
    @Test void maintenanceProfileCanWireMediaLifecycleWithDatabaseClock() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("retrieval-maintenance");
            context.register(RetrievalRepairCommand.MaintenanceConfig.class);
            // 只实例化维护入口的时钟和生命周期依赖，避免启动外部连接。
            context.addBeanFactoryPostProcessor(factory -> {
                for (String name : factory.getBeanDefinitionNames()) {
                    factory.getBeanDefinition(name).setLazyInit(true);
                }
                factory.registerSingleton("mediaFileMapper", mock(MediaFileMapper.class));
                factory.registerSingleton("transactionManager", mock(DataSourceTransactionManager.class));
            });
            context.refresh();
            assertNotNull(context.getBean(Clock.class));
            assertNotNull(context.getBean(MediaLifecycleService.class));
        }
    }

    @Test void normalApplicationDoesNotActivateMaintenanceInfrastructure() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(RetrievalRepairCommand.MaintenanceConfig.class);
            context.refresh();
            assertFalse(context.containsBean("modelCallExecutor"));
            assertFalse(context.containsBean("dataSource"));
            assertFalse(context.containsBean("sqlSessionFactory"));
            assertFalse(context.containsBean("redisConnectionFactory"));
        }
    }

    /** 维护进程的遥测快照包含 Instant，独立装配必须与主应用一样能序列化。 */
    @Test void maintenanceObjectMapperSerializesInstants() throws Exception {
        var mapper = new RetrievalRepairCommand.MaintenanceConfig().objectMapper();
        String json = mapper.writeValueAsString(Map.of("startedAt", Instant.EPOCH));
        assertTrue(json.contains("\"startedAt\""));
    }
}
