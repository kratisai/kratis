package com.kratisai.controlplane.config;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * Default {@code @Scheduled} scheduler. Boot's auto-configured {@code taskScheduler} backs off when
     * any {@link org.springframework.scheduling.TaskScheduler} bean exists, and Spring then falls back to
     * a single-threaded local scheduler. Keeping a named, primary scheduler here ensures every periodic
     * job shares the configured pool instead of being serialized behind one another.
     */
    @Bean(name = "taskScheduler")
    @Primary
    public ThreadPoolTaskScheduler taskScheduler(@Value("${spring.task.scheduling.pool.size:1}") int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix("scheduled-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        scheduler.initialize();
        return scheduler;
    }

    @Bean(name = "dispatchExecutor")
    public ExecutorService dispatchExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Dedicated virtual-thread executor for out-of-band Mermaid diagram repairs so agent turns never block on {@code planningAgentExecutor}. */
    @Bean(name = "mermaidRepairExecutor")
    public Executor mermaidRepairExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Dedicated to usage refreshes so periodic {@code @Scheduled} jobs cannot delay them. */
    @Bean(name = "usageRefreshScheduler")
    public ThreadPoolTaskScheduler usageRefreshScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("usage-refresh-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(30);
        scheduler.initialize();
        return scheduler;
    }

    /**
     * Shared by the WebSocket handlers' periodic stale-session cleanup. A bean (not a private
     * per-handler executor) so {@code DrainExecutorsTestExecutionListener} tracks it and tests can
     * swap a tracking double via {@code TestAsyncExecutorConfig}.
     */
    @Bean(name = "wsCleanupScheduler")
    public ThreadPoolTaskScheduler wsCleanupScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("ws-cleanup-");
        scheduler.setDaemon(true);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(5);
        scheduler.initialize();
        return scheduler;
    }

    @Bean(name = "repoIngestTaskExecutor")
    public ThreadPoolTaskExecutor taskExecutor(@Value("${kratis.ingestion.max-concurrent:2}") int maxConcurrent) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(maxConcurrent);
        executor.setMaxPoolSize(maxConcurrent);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("repo-ingest-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    @Bean(name = "teamWikiTaskExecutor")
    public ThreadPoolTaskExecutor teamWikiTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("team-wiki-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    @Bean(name = "planningAgentExecutor")
    public ThreadPoolTaskExecutor planningAgentExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(50);
        executor.setMaxPoolSize(100);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("agent-loop-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    /** Bounded to stay below the JDBC pool size across overlapping agent loops. */
    @Bean(name = "agentToolExecutor")
    public ThreadPoolTaskExecutor agentToolExecutor(
            @Value("${kratis.agent.max-concurrent-tool-calls:12}") int maxConcurrentToolCalls) {
        if (maxConcurrentToolCalls < 1) {
            throw new IllegalArgumentException("kratis.agent.max-concurrent-tool-calls must be >= 1");
        }
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(maxConcurrentToolCalls);
        executor.setMaxPoolSize(maxConcurrentToolCalls);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("agent-tool-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    /**
     * Unbounded queue: inbound sidecar messages must never be dropped.
     */
    @Bean(name = "envMessageExecutor")
    public ThreadPoolTaskExecutor envMessageExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(50);
        executor.setMaxPoolSize(200);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("env-rpc-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }

    /**
     * Unbounded queue: client broadcasts must never be dropped.
     */
    @Bean(name = "clientBroadcastExecutor")
    public ThreadPoolTaskExecutor clientBroadcastExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(Integer.MAX_VALUE);
        executor.setThreadNamePrefix("client-broadcast-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }
}
