package com.dovideo.config;

import com.dovideo.service.TaskEventService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 任务事件 Redis 订阅容器：
 * 1. 把任意实例发布到 dovideo:task-events 的事件转发给本实例上的 SseEmitter，实现无粘性会话水平扩容；
 * 2. 显式启用 Java 21 虚拟线程执行器替代默认的非池化平台线程，防止海量阶段事件或慢速连接耗尽操作系统原生线程。
 */
@Configuration
public class TaskEventRedisConfig {

    @Bean
    public RedisMessageListenerContainer taskEventListenerContainer(
            RedisConnectionFactory connectionFactory,
            TaskEventService taskEventService) {
        SimpleAsyncTaskExecutor virtualExecutor = new SimpleAsyncTaskExecutor("sse-pubsub-vt-");
        virtualExecutor.setVirtualThreads(true);

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setTaskExecutor(virtualExecutor);
        container.addMessageListener(taskEventService, new ChannelTopic(TaskEventService.REDIS_CHANNEL));
        return container;
    }
}
