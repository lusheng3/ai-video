package com.dovideo.util;

import com.dovideo.client.AiClientException;
import com.dovideo.config.AppProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 通用指数退避重试器：
 * 针对网络超时、HTTP 429、HTTP 5xx 等瞬时异常，按 1s -> 2s -> 4s (+ 随机抖动 Jitter 防惊群) 指数退避重试；
 * 对 400/401/403 等永久异常立即失败，绝不浪费重试次数。
 */
@Slf4j
@Component
public class ExponentialBackoffRetry {

    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final int maxAttempts;
    private final long initialBackoffMs;
    private final long jitterBoundMs;
    private final Sleeper sleeper;

    @Autowired
    public ExponentialBackoffRetry(AppProperties appProperties) {
        this(
                // maxRetries 表示首次失败后的重试次数（默认 3 次重试：1s -> 2s -> 4s，总尝试 4 次）
                Math.max(1, appProperties.getAi().getMaxRetries() + 1),
                appProperties.getAi().getInitialBackoffMs(),
                250L,
                Thread::sleep
        );
    }

    /** 供单元测试注入虚拟时钟（默认无随机抖动以便精确断言退避序列） */
    public ExponentialBackoffRetry(int maxAttempts, long initialBackoffMs, Sleeper sleeper) {
        this(maxAttempts, initialBackoffMs, 0L, sleeper);
    }

    public ExponentialBackoffRetry(int maxAttempts, long initialBackoffMs, long jitterBoundMs, Sleeper sleeper) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        this.maxAttempts = maxAttempts;
        this.initialBackoffMs = initialBackoffMs;
        this.jitterBoundMs = Math.max(0L, jitterBoundMs);
        this.sleeper = sleeper;
    }

    public <T> T execute(String operation, Supplier<T> action) {
        long backoff = initialBackoffMs;
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                if (!isRetryable(ex) || attempt >= maxAttempts) {
                    throw ex;
                }
                long jitter = jitterBoundMs > 0 ? ThreadLocalRandom.current().nextLong(jitterBoundMs) : 0L;
                long waitMs = backoff + jitter;
                log.warn("exponential_backoff_retry operation={} attempt={}/{} backoffMs={} cause={}",
                        operation, attempt, maxAttempts, waitMs, ex.getMessage());
                sleepQuietly(waitMs);
                backoff *= 2;
            }
        }
    }

    /**
     * 仅瞬时故障可重试；永久错误（参数非法、鉴权失败、资源不存在）立即失败。
     */
    public static boolean isRetryable(Throwable ex) {
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth < 8) {
            if (current instanceof AiClientException aiEx) {
                return aiEx.isRetryable();
            }
            if (current instanceof IOException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    private void sleepQuietly(long millis) {
        try {
            sleeper.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiClientException("重试等待被中断", false, null, e);
        }
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }
}
