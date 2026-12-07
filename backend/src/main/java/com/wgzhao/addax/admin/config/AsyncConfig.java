package com.wgzhao.addax.admin.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs {@code @Async} work (table resource refresh, log persistence, notifications) on virtual
 * threads. These tasks block on JDBC/source connections for most of their lifetime, so one platform
 * thread per task both limits how many refreshes can run concurrently and wastes stack/OS threads.
 *
 * <p>The bean replaces Boot's auto-configured {@code applicationTaskExecutor} by name and type; it
 * is registered under both names the async infrastructure looks up.</p>
 */
@Configuration
public class AsyncConfig
{
    @Bean(name = {"applicationTaskExecutor", "taskExecutor"})
    public AsyncTaskExecutor applicationTaskExecutor()
    {
        ExecutorService virtualThreads = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("async-", 0).factory());
        return new TaskExecutorAdapter(virtualThreads);
    }
}
