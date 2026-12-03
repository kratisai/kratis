package com.kratisai.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.TaskScheduler;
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
        }
    }
}
