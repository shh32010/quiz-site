package com.quiz.common;

import java.time.Duration;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Redis 不可用时的有界内存降级限流工具集合：
 * - 严禁超容量全表 clear()，防止恶意噪音请求抹除全站锁定/防爬状态；
 * - 超出容量时优先淘汰过期或未达阈值的最旧键，已触发锁定的保护键在 TTL/自然日内保留。
 */
public final class BoundedLocalLimiter {

    private BoundedLocalLimiter() {}

    /**
     * 有界带 TTL 计数限流器（适用于登录失败锁定、按 IP 注册频控等场景）。
     */
    public static final class BoundedExpiringCounter {

        private static final class Entry {
            int count;
            long expiresAtMs;
            boolean locked;

            Entry(int count, long expiresAtMs, boolean locked) {
                this.count = count;
                this.expiresAtMs = expiresAtMs;
                this.locked = locked;
            }
        }

        private final int maxKeys;
        private final long ttlMs;
        private final LongSupplier nowMs;
        private final LinkedHashMap<String, Entry> entries;

        public BoundedExpiringCounter(int maxKeys, Duration ttl) {
            this(maxKeys, ttl, System::currentTimeMillis);
        }

        BoundedExpiringCounter(int maxKeys, Duration ttl, LongSupplier nowMs) {
            if (maxKeys <= 0) {
                throw new IllegalArgumentException("maxKeys 必须大于 0");
            }
            this.maxKeys = maxKeys;
            this.ttlMs = Math.max(1L, ttl.toMillis());
            this.nowMs = nowMs;
            this.entries = new LinkedHashMap<>(Math.min(maxKeys, 256), 0.75f, true);
        }

        public synchronized boolean isAtLeast(String key, int threshold) {
            long now = nowMs.getAsLong();
            Entry entry = entries.get(key);
            if (entry == null) {
                return false;
            }
            if (entry.expiresAtMs <= now) {
                entries.remove(key);
                return false;
            }
            return entry.count >= threshold;
        }

        /** 递增失败计数（刷新过期时间）；达到 lockThreshold 后标记为锁定态，防止被噪音淘汰 */
        public synchronized int increment(String key, int lockThreshold) {
            long now = nowMs.getAsLong();
            Entry existing = entries.get(key);
            if (existing != null && existing.expiresAtMs > now) {
                existing.count += 1;
                existing.expiresAtMs = now + ttlMs;
                if (existing.count >= lockThreshold) {
                    existing.locked = true;
                }
                return existing.count;
            }
            if (existing != null) {
                entries.remove(key);
            }
            if (!ensureSlotForNewKey(now)) {
                // 全表均为未过期已锁定键时保持既有锁定，新键按 fail-closed 拦截
                return lockThreshold;
            }
            boolean locked = 1 >= lockThreshold;
            entries.put(key, new Entry(1, now + ttlMs, locked));
            return 1;
        }

        /** 固定时间窗口内尝试消耗 1 次配额（达到 limit 后拒绝继续放行且不刷新窗口起点） */
        public synchronized boolean tryAcquire(String key, int limit) {
            long now = nowMs.getAsLong();
            Entry existing = entries.get(key);
            if (existing != null && existing.expiresAtMs > now) {
                if (existing.count >= limit) {
                    existing.locked = true;
                    return false;
                }
                existing.count += 1;
                if (existing.count >= limit) {
                    existing.locked = true;
                }
                return true;
            }
            if (existing != null) {
                entries.remove(key);
            }
            if (!ensureSlotForNewKey(now)) {
                return false;
            }
            entries.put(key, new Entry(1, now + ttlMs, 1 >= limit));
            return true;
        }

        public synchronized void remove(String key) {
            entries.remove(key);
        }

        public synchronized int size() {
            return entries.size();
        }

        private boolean ensureSlotForNewKey(long now) {
            if (entries.size() < maxKeys) {
                return true;
            }
            purgeExpired(now);
            if (entries.size() < maxKeys) {
                return true;
            }
            // 优先淘汰最久未访问且尚未触达锁定阈值的键，绝不抹除已锁定键
            Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Entry> e = it.next();
                if (!e.getValue().locked) {
                    it.remove();
                    return true;
                }
            }
            return false;
        }

        private void purgeExpired(long now) {
            Iterator<Map.Entry<String, Entry>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue().expiresAtMs <= now) {
                    it.remove();
                }
            }
        }
    }

    /**
     * 按自然日分片的去重集合限流器（适用于游客 20 题/日、AI 缓存 200 题/日防爬）。
     * 仅在切换自然日时重置，日内超容量只淘汰未触达上限的最久未访问键。
     */
    public static final class BoundedDailySetLimiter {

        private static final class Bucket {
            final Set<Integer> seen = new HashSet<>();
            boolean capped;
        }

        private final int maxKeys;
        private final LinkedHashMap<String, Bucket> entries;
        private String currentDay = "";

        public BoundedDailySetLimiter(int maxKeys) {
            if (maxKeys <= 0) {
                throw new IllegalArgumentException("maxKeys 必须大于 0");
            }
            this.maxKeys = maxKeys;
            this.entries = new LinkedHashMap<>(Math.min(maxKeys, 256), 0.75f, true);
        }

        public synchronized boolean tryAcquire(String key, String day, int itemId, int limit) {
            if (!day.equals(currentDay)) {
                entries.clear();
                currentDay = day;
            }
            Bucket existing = entries.get(key);
            if (existing != null) {
                if (existing.seen.contains(itemId)) {
                    return true;
                }
                if (existing.seen.size() >= limit) {
                    existing.capped = true;
                    return false;
                }
                existing.seen.add(itemId);
                if (existing.seen.size() >= limit) {
                    existing.capped = true;
                }
                return true;
            }

            if (entries.size() >= maxKeys && !evictOneUnlockedOrOldest()) {
                return false;
            }
            if (limit <= 0) {
                return false;
            }
            Bucket bucket = new Bucket();
            bucket.seen.add(itemId);
            bucket.capped = 1 >= limit;
            entries.put(key, bucket);
            return true;
        }

        public synchronized int size() {
            return entries.size();
        }

        private boolean evictOneUnlockedOrOldest() {
            Iterator<Map.Entry<String, Bucket>> it = entries.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Bucket> e = it.next();
                if (!e.getValue().capped) {
                    it.remove();
                    return true;
                }
            }
            // 所有键均已触达上限时，按 LRU 淘汰最久未访问的一个键
            Iterator<Map.Entry<String, Bucket>> fallback = entries.entrySet().iterator();
            if (fallback.hasNext()) {
                fallback.next();
                fallback.remove();
                return true;
            }
            return false;
        }
    }
}
