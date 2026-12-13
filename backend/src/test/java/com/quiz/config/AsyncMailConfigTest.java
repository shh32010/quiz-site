package com.quiz.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 异步邮件执行器配置测试：验证设置并发上限，防止瞬时并发发信耗尽资源。
 */
class AsyncMailConfigTest {

    @Test
    void mailExecutorEnforcesConcurrencyLimitAndRunsAsyncTasks() throws InterruptedException {
        AsyncMailConfig cfg = new AsyncMailConfig();
        SimpleAsyncTaskExecutor executor = cfg.mailExecutor();

        assertThat(executor.getConcurrencyLimit()).isEqualTo(8);
        assertThat(executor.getThreadNamePrefix()).isEqualTo("quiz-mail-");

        CountDownLatch done = new CountDownLatch(1);
        executor.execute(done::countDown);
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
    }
}
