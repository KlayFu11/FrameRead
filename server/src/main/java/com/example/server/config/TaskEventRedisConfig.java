package com.example.server.config;

import com.example.server.service.TaskEventService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
public class TaskEventRedisConfig {

    private static final Logger log = LoggerFactory.getLogger(TaskEventRedisConfig.class);

    /** 为 Redis Pub/Sub 监听容器提供有界线程池，替代默认的无界 SimpleAsyncTaskExecutor。 */
    @Bean(name = "taskEventRedisExecutor")
    public ThreadPoolTaskExecutor taskEventRedisExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("task-event-redis-");
        executor.setRejectedExecutionHandler((task, pool) ->
                log.warn("task_event_redis_executor_rejected active={} queueSize={}",
                        pool.getActiveCount(), pool.getQueue().size()));
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    @Bean
    public RedisMessageListenerContainer taskEventListenerContainer(
            RedisConnectionFactory connectionFactory,
            TaskEventService taskEventService,
            @Qualifier("taskEventRedisExecutor") ThreadPoolTaskExecutor taskEventRedisExecutor) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setTaskExecutor(taskEventRedisExecutor);
        container.addMessageListener(taskEventService, new ChannelTopic(TaskEventService.REDIS_CHANNEL));
        return container;
    }
}
