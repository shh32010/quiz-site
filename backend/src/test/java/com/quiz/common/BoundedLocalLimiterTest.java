package com.quiz.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 有界本地降级限流器单元测试：验证超容量不触发全清、已锁定键不被未锁定噪音淘汰、LRU 淘汰及跨日轮换。
 */
class BoundedLocalLimiterTest {

    @Test
    void expiringCounterPreservesLockedKeysWhenCapacityExceededAndExpiresAfterTtl() {
        AtomicLong clockMs = new AtomicLong(1_000_000L);
        BoundedLocalLimiter.BoundedExpiringCounter counter =
                new BoundedLocalLimiter.BoundedExpiringCounter(3, Duration.ofMinutes(15), clockMs::get);

        // 先把目标键打到锁定阈值 5
        for (int i = 0; i < 5; i++) {
            counter.increment("victim-locked", 5);
        }
        assertThat(counter.isAtLeast("victim-locked", 5)).isTrue();

        // 再灌入超过容量的陌生未锁定键（均只失败 1 次），绝不能把已锁定的 victim-locked 抹除
        for (int i = 0; i < 20; i++) {
            counter.increment("noise-" + i, 5);
        }
        assertThat(counter.isAtLeast("victim-locked", 5)).isTrue();
        assertThat(counter.size()).isLessThanOrEqualTo(3);

        // 过期后自然释放
        clockMs.addAndGet(Duration.ofMinutes(16).toMillis());
        assertThat(counter.isAtLeast("victim-locked", 5)).isFalse();
    }

    @Test
    void expiringCounterTryAcquireEnforcesWindowCapWithoutClearingBlockedKeys() {
        AtomicLong clockMs = new AtomicLong(2_000_000L);
        BoundedLocalLimiter.BoundedExpiringCounter limiter =
                new BoundedLocalLimiter.BoundedExpiringCounter(2, Duration.ofHours(1), clockMs::get);

        assertThat(limiter.tryAcquire("ip-abuse", 2)).isTrue();
        assertThat(limiter.tryAcquire("ip-abuse", 2)).isTrue();
        assertThat(limiter.tryAcquire("ip-abuse", 2)).isFalse();

        // 其他随机 IP 访问超过容量 2 后，ip-abuse 仍被锁定
        assertThat(limiter.tryAcquire("ip-other-1", 2)).isTrue();
        assertThat(limiter.tryAcquire("ip-other-2", 2)).isTrue();
        assertThat(limiter.tryAcquire("ip-other-3", 2)).isTrue();
        assertThat(limiter.tryAcquire("ip-abuse", 2)).isFalse();

        // 1 小时窗口结束后恢复允许
        clockMs.addAndGet(Duration.ofHours(1).toMillis() + 1);
        assertThat(limiter.tryAcquire("ip-abuse", 2)).isTrue();
    }

    @Test
    void dailySetLimiterEvictsLruUnlockedEntriesPreservesCappedKeysAndResetsOnNewDay() {
        BoundedLocalLimiter.BoundedDailySetLimiter limiter = new BoundedLocalLimiter.BoundedDailySetLimiter(3);

        // k-capped 达到当日上限 2
        assertThat(limiter.tryAcquire("k-capped", "20261212", 1, 2)).isTrue();
        assertThat(limiter.tryAcquire("k-capped", "20261212", 2, 2)).isTrue();
        assertThat(limiter.tryAcquire("k-capped", "20261212", 3, 2)).isFalse();

        // 灌入大量只请求 1 次的噪音键：不清空整表，不淘汰已封顶的 k-capped，且 LRU 保留活跃键
        assertThat(limiter.tryAcquire("k-active", "20261212", 10, 2)).isTrue();
        assertThat(limiter.tryAcquire("k-cold", "20261212", 20, 2)).isTrue();
        // 再次访问 k-active 使其比 k-cold 更新，再插入 k-new 应只淘汰 k-cold
        assertThat(limiter.tryAcquire("k-active", "20261212", 10, 2)).isTrue();
        assertThat(limiter.tryAcquire("k-new", "20261212", 30, 2)).isTrue();

        assertThat(limiter.tryAcquire("k-capped", "20261212", 3, 2)).isFalse();
        assertThat(limiter.size()).isLessThanOrEqualTo(3);

        // 跨自然日才统一重置
        assertThat(limiter.tryAcquire("k-capped", "20261213", 3, 2)).isTrue();
    }
}
