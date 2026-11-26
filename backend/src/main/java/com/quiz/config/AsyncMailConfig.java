package com.quiz.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

/**
 * 受 Spring 生命周期管理的虚拟线程邮件执行器（设 15 秒停机等待上限，防止 DNS 挂起阻塞进程退出）。
 */
@Configuration
public class AsyncMailConfig {

    @Bean(name = "mailExecutor")
    public SimpleAsyncTaskExecutor mailExecutor() {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("quiz-mail-");
        executor.setVirtualThreads(true);
        executor.setTaskTerminationTimeout(15_000L);
        return executor;
    }
}
