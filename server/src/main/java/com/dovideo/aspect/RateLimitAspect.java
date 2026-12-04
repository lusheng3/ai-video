package com.dovideo.aspect;

import com.dovideo.annotation.RateLimit;
import com.dovideo.common.ErrorCode;
import com.dovideo.config.AppProperties;
import com.dovideo.enums.AccountTypeEnum;
import com.dovideo.exception.BusinessException;
import com.dovideo.service.AnalysisMetrics;
import com.dovideo.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 令牌桶限流切面：
 * 1. 基于 Redis Hash 结构存储桶状态（tokens, last_time），通过 Lua 脚本结合 Redis TIME 单点时钟完成惰性计算与原子扣减；
 * 2. 按账户等级区分免费用户与 VIP 配额；若接口显式指定 rate/capacity，VIP 用户自动按配额倍率放大；
 * 3. 当 Redis 短暂不可用时自动降级为进程内本地令牌桶兜底，避免限流组件单点故障导致核心业务不可用。
 */
@Slf4j
@Aspect
@Component
public class RateLimitAspect {

    public static final String KEY_PREFIX = "rate_limiter:";
    private static final int MAX_LOCAL_BUCKETS = 4096;

    private final StringRedisTemplate redisTemplate;
    private final AppProperties appProperties;
    private final AnalysisMetrics metrics;
    private final DefaultRedisScript<Long> tokenBucketScript;
    private final ConcurrentHashMap<String, LocalTokenBucket> localFallbackBuckets = new ConcurrentHashMap<>();

    public RateLimitAspect(StringRedisTemplate redisTemplate,
                           AppProperties appProperties,
                           AnalysisMetrics metrics) {
        this.redisTemplate = redisTemplate;
        this.appProperties = appProperties;
        this.metrics = metrics;
        this.tokenBucketScript = new DefaultRedisScript<>();
        this.tokenBucketScript.setLocation(new ClassPathResource("lua/token_bucket.lua"));
        this.tokenBucketScript.setResultType(Long.class);
    }

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {
        AppProperties.RateLimitProps props = appProperties.getRateLimit();
        if (!props.isEnabled()) {
            return joinPoint.proceed();
        }

        HttpServletRequest request = currentRequest();
        String apiPath = (rateLimit.apiPath() != null && !rateLimit.apiPath().isBlank())
                ? rateLimit.apiPath()
                : (request != null ? request.getRequestURI() : joinPoint.getSignature().getName());

        Object userIdAttr = request != null ? request.getAttribute(AuthService.ATTR_USER_ID) : null;
        Object accountTypeAttr = request != null ? request.getAttribute(AuthService.ATTR_ACCOUNT_TYPE) : null;

        String subject = userIdAttr != null ? String.valueOf(userIdAttr) : resolveClientSubject(request);
        boolean isVip = accountTypeAttr instanceof Integer type && type == AccountTypeEnum.VIP.getCode();

        double vipRateMultiplier = props.getFreeUserRatePerSec() > 0
                ? Math.max(1.0, props.getVipUserRatePerSec() / props.getFreeUserRatePerSec())
                : 2.0;
        int vipCapMultiplier = props.getFreeUserCapacity() > 0
                ? Math.max(1, props.getVipUserCapacity() / props.getFreeUserCapacity())
                : 2;

        double baseRate = rateLimit.rate() > 0
                ? (isVip ? rateLimit.rate() * vipRateMultiplier : rateLimit.rate())
                : (isVip ? props.getVipUserRatePerSec() : props.getFreeUserRatePerSec());
        int baseCapacity = rateLimit.capacity() > 0
                ? (isVip ? rateLimit.capacity() * vipCapMultiplier : rateLimit.capacity())
                : (isVip ? props.getVipUserCapacity() : props.getFreeUserCapacity());

        boolean allowed = tryAcquire(apiPath, subject, baseRate, baseCapacity, props.getExpireSeconds());
        if (!allowed) {
            metrics.rateLimited(apiPath);
            log.warn("rate_limit_exceeded apiPath={} userId={} vip={} rate={} capacity={}",
                    apiPath, subject, isVip, baseRate, baseCapacity);
            throw new BusinessException(ErrorCode.RATE_LIMITED, "当前请求过多，请稍后再试");
        }

        return joinPoint.proceed();
    }

    /**
     * 执行 Lua 脚本原子获取令牌；若 Redis 异常则自动降级至本地内存令牌桶
     */
    public boolean tryAcquire(String apiPath, String userId, double rate, int capacity, int expireSeconds) {
        String redisKey = KEY_PREFIX + apiPath + ":" + userId;
        long nowMs = System.currentTimeMillis();

        try {
            Long result = redisTemplate.execute(
                    tokenBucketScript,
                    Collections.singletonList(redisKey),
                    String.valueOf(rate),
                    String.valueOf(capacity),
                    String.valueOf(nowMs),
                    String.valueOf(expireSeconds)
            );
            return result != null && result == 1L;
        } catch (RuntimeException ex) {
            log.warn("rate_limit_redis_unavailable_fallback_local key={} reason={}", redisKey, ex.getMessage());
            return tryAcquireLocally(redisKey, rate, capacity, nowMs);
        }
    }

    private boolean tryAcquireLocally(String key, double rate, int capacity, long nowMs) {
        if (localFallbackBuckets.size() >= MAX_LOCAL_BUCKETS && !localFallbackBuckets.containsKey(key)) {
            long staleCutoff = nowMs - 60_000L;
            localFallbackBuckets.entrySet().removeIf(entry -> entry.getValue().lastTimeMs < staleCutoff);
            if (localFallbackBuckets.size() >= MAX_LOCAL_BUCKETS) {
                var iter = localFallbackBuckets.keySet().iterator();
                if (iter.hasNext()) {
                    localFallbackBuckets.remove(iter.next());
                }
            }
        }
        LocalTokenBucket bucket = localFallbackBuckets.computeIfAbsent(
                key, ignored -> new LocalTokenBucket(capacity, nowMs));
        return bucket.tryConsume(rate, capacity, nowMs);
    }

    private String resolveClientSubject(HttpServletRequest request) {
        if (request == null) {
            return "anonymous";
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            String firstIp = (comma > 0 ? forwarded.substring(0, comma) : forwarded).trim();
            if (!firstIp.isEmpty()) {
                return "ip:" + firstIp;
            }
        }
        String remoteAddr = request.getRemoteAddr();
        return (remoteAddr == null || remoteAddr.isBlank()) ? "anonymous" : "ip:" + remoteAddr;
    }

    private HttpServletRequest currentRequest() {
        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        return attrs != null ? attrs.getRequest() : null;
    }

    private static final class LocalTokenBucket {
        private double tokens;
        private long lastTimeMs;

        private LocalTokenBucket(int capacity, long nowMs) {
            this.tokens = capacity;
            this.lastTimeMs = nowMs;
        }

        private synchronized boolean tryConsume(double rate, int capacity, long nowMs) {
            long deltaMs = Math.max(0L, nowMs - lastTimeMs);
            double generated = (deltaMs / 1000.0) * rate;
            tokens = Math.min(capacity, tokens + generated);
            lastTimeMs = nowMs;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
