package com.kratisai.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

class AsyncConfigSchedulerTest {

    @Test
    void taskSchedulerIsPrimaryAndUsesConfiguredPoolSize() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("spring.task.scheduling.pool.size", "4")));
            context.register(AsyncConfig.class);
            context.refresh();

            assertThat(context.findAnnotationOnBean("taskScheduler", Primary.class))
                    .isNotNull();
            ThreadPoolTaskScheduler scheduler = context.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize())
                    .isEqualTo(4);
            assertThat(context.getBeanNamesForType(TaskScheduler.class)).hasSize(3);

            ThreadPoolTaskExecutor toolExecutor = context.getBean("agentToolExecutor", ThreadPoolTaskExecutor.class);
            assertThat(toolExecutor.getCorePoolSize()).isEqualTo(12);
            assertThat(toolExecutor.getMaxPoolSize()).isEqualTo(12);

            ThreadPoolTaskExecutor turnExecutor =
                    context.getBean("planningAgentExecutor", ThreadPoolTaskExecutor.class);
            assertThat(turnExecutor.getCorePoolSize()).isEqualTo(50);
            assertThat(turnExecutor.getMaxPoolSize()).isEqualTo(100);
        }
    }

    @Test
    void agentToolExecutorUsesConfiguredToolCallLimit() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("kratis.agent.max-concurrent-tool-calls", "6")));
            context.register(AsyncConfig.class);
            context.refresh();

            ThreadPoolTaskExecutor toolExecutor = context.getBean("agentToolExecutor", ThreadPoolTaskExecutor.class);
            assertThat(toolExecutor.getCorePoolSize()).isEqualTo(6);
            assertThat(toolExecutor.getMaxPoolSize()).isEqualTo(6);
        }
    }

    @Test
    void agentToolExecutorRejectsNonPositiveLimit() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("kratis.agent.max-concurrent-tool-calls", "0")));
            context.register(AsyncConfig.class);
            assertThatThrownBy(context::refresh)
                    .isInstanceOf(BeanCreationException.class)
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
    }
}
