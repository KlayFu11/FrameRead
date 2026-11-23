package com.example.server.service;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetrievalRepairConfigurationTest {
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
