package com.dovideo.service;

import com.alibaba.fastjson2.JSON;
import com.dovideo.client.dto.SummaryResult;
import com.dovideo.config.AppProperties;
import com.dovideo.util.AnalysisTaskKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisStateService {

    public static final String PROCESSING = "PROCESSING";
    public static final String RETRYING = "RETRYING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED_PREFIX = "FAILED:";

    private static final DefaultRedisScript<Long> RELEASE_IF_OWNED_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('GET', KEYS[1])
            if not current then
                return 0
            end
            local expected = ARGV[1]
            if current == expected or string.sub(current, 1, #expected + 1) == (expected .. ':') then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """,
            Long.class);

    private static final DefaultRedisScript<Long> REFRESH_IF_OWNED_SCRIPT = new DefaultRedisScript<>(
            """
            local current = redis.call('GET', KEYS[1])
            if not current then
                return 0
            end
            local expected = ARGV[1]
            if current == expected or string.sub(current, 1, #expected + 1) == (expected .. ':') then
                return redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
            end
            return 0
            """,
            Long.class);

    private final StringRedisTemplate redisTemplate;
    private final AppProperties appProperties;

    public static String newOwnerToken(String goalDigest) {
        return goalDigest + ":" + UUID.randomUUID().toString().replace("-", "");
    }

    public static String extractGoalDigestFromToken(String tokenOrGoal) {
        if (tokenOrGoal == null) {
            return null;
        }
        int sep = tokenOrGoal.indexOf(':');
        return sep > 0 ? tokenOrGoal.substring(0, sep) : tokenOrGoal;
    }

    public boolean acquireActive(Long taskId, String ownerTokenOrGoalDigest) {
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(
                AnalysisTaskKeys.active(taskId),
                ownerTokenOrGoalDigest,
                Duration.ofHours(appProperties.getAnalysis().getActiveTtlHours())));
    }

    public boolean isActive(Long taskId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(AnalysisTaskKeys.active(taskId)));
    }

    public String activeGoalDigest(Long taskId) {
        String raw = redisTemplate.opsForValue().get(AnalysisTaskKeys.active(taskId));
        return extractGoalDigestFromToken(raw);
    }

    public void refreshActive(Long taskId) {
        redisTemplate.expire(
                AnalysisTaskKeys.active(taskId),
                Duration.ofHours(appProperties.getAnalysis().getActiveTtlHours()));
    }

    /**
     * 原子比对持有者令牌（或所属 goalDigest）一致后才延长活动锁 TTL，防止旧重试消息为他人新锁续命
     */
    public boolean refreshActiveIfOwned(Long taskId, String expectedOwnerOrGoal) {
        if (taskId == null || expectedOwnerOrGoal == null || expectedOwnerOrGoal.isBlank()) {
            return false;
        }
        long ttlSeconds = Duration.ofHours(appProperties.getAnalysis().getActiveTtlHours()).toSeconds();
        Long res = redisTemplate.execute(
                REFRESH_IF_OWNED_SCRIPT,
                Collections.singletonList(AnalysisTaskKeys.active(taskId)),
                expectedOwnerOrGoal,
                String.valueOf(ttlSeconds));
        return res != null && res == 1L;
    }

    public void releaseActive(Long taskId) {
        redisTemplate.delete(AnalysisTaskKeys.active(taskId));
    }

    /**
     * 通过 Lua 脚本原子校验持有者令牌后再删除活动 Key，根绝 GET+DEL 两阶段竞态误删并发新请求的活动锁
     */
    public boolean releaseActiveIfOwned(Long taskId, String expectedOwnerOrGoal) {
        if (taskId == null || expectedOwnerOrGoal == null || expectedOwnerOrGoal.isBlank()) {
            return false;
        }
        Long res = redisTemplate.execute(
                RELEASE_IF_OWNED_SCRIPT,
                Collections.singletonList(AnalysisTaskKeys.active(taskId)),
                expectedOwnerOrGoal);
        return res != null && res == 1L;
    }

    public void markProcessing(Long taskId) {
        mark(taskId, PROCESSING);
    }

    public void markRetrying(Long taskId) {
        mark(taskId, RETRYING);
    }

    public void markSuccess(Long taskId, String videoMd5, String goalDigest) {
        mark(taskId, SUCCESS);
        redisTemplate.opsForValue().set(
                AnalysisTaskKeys.completed(videoMd5, goalDigest),
                String.valueOf(taskId),
                Duration.ofDays(appProperties.getAnalysis().getCompletedTtlDays()));
    }

    public void markFailed(Long taskId, String reason) {
        mark(taskId, FAILED_PREFIX + (reason == null ? "分析失败" : reason));
    }

    public void markFailed(Long taskId, String goalDigest, String reason) {
        String safeReason = reason == null ? "分析失败" : reason;
        if (goalDigest != null && !goalDigest.isBlank()) {
            mark(taskId, FAILED_PREFIX + goalDigest + "|" + safeReason);
        } else {
            markFailed(taskId, safeReason);
        }
    }

    /**
     * 解析缓存的失败原因；若缓存携带了 goalDigest 且与数据库当前任务的 goalDigest 不一致，说明是旧目标残留脏缓存，直接忽略。
     */
    public static String parseMatchingFailedReason(String cachedValue, String currentGoalDigest) {
        if (cachedValue == null || !cachedValue.startsWith(FAILED_PREFIX)) {
            return null;
        }
        String body = cachedValue.substring(FAILED_PREFIX.length());
        int pipeIdx = body.indexOf('|');
        if (pipeIdx == 64) {
            String cachedGoal = body.substring(0, pipeIdx);
            if (currentGoalDigest != null && !currentGoalDigest.equals(cachedGoal)) {
                return null;
            }
            return body.substring(pipeIdx + 1);
        }
        return body;
    }

    public String readStatus(Long taskId) {
        return redisTemplate.opsForValue().get(AnalysisTaskKeys.status(taskId));
    }

    public void clearStatus(Long taskId) {
        redisTemplate.delete(AnalysisTaskKeys.status(taskId));
    }

    public boolean isCompleted(String videoMd5, String goalDigest) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(
                AnalysisTaskKeys.completed(videoMd5, goalDigest)));
    }

    public Long completedTaskId(String videoMd5, String goalDigest) {
        String value = redisTemplate.opsForValue().get(
                AnalysisTaskKeys.completed(videoMd5, goalDigest));
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ex) {
            redisTemplate.delete(AnalysisTaskKeys.completed(videoMd5, goalDigest));
            return null;
        }
    }

    private void mark(Long taskId, String value) {
        redisTemplate.opsForValue().set(
                AnalysisTaskKeys.status(taskId),
                value,
                Duration.ofHours(appProperties.getAnalysis().getStatusTtlHours()));
    }

    public String readAsrSegmentCheckpoint(String videoMd5, int segmentIndex) {
        if (videoMd5 == null || videoMd5.isBlank()) {
            return null;
        }
        try {
            Object cached = redisTemplate.opsForHash().get(
                    AnalysisTaskKeys.asrSegmentCheckpoint(videoMd5),
                    String.valueOf(segmentIndex));
            return cached == null ? null : String.valueOf(cached);
        } catch (RuntimeException ex) {
            log.warn("asr_segment_checkpoint_read_failed videoMd5={} index={}", videoMd5, segmentIndex, ex);
            return null;
        }
    }

    public void saveAsrSegmentCheckpoint(String videoMd5, int segmentIndex, String text) {
        if (videoMd5 == null || videoMd5.isBlank() || text == null) {
            return;
        }
        try {
            String key = AnalysisTaskKeys.asrSegmentCheckpoint(videoMd5);
            redisTemplate.opsForHash().put(key, String.valueOf(segmentIndex), text);
            redisTemplate.expire(key, Duration.ofHours(24));
        } catch (RuntimeException ex) {
            log.warn("asr_segment_checkpoint_save_failed videoMd5={} index={}", videoMd5, segmentIndex, ex);
        }
    }

    public void clearAsrSegmentCheckpoint(String videoMd5) {
        if (videoMd5 == null || videoMd5.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(AnalysisTaskKeys.asrSegmentCheckpoint(videoMd5));
        } catch (RuntimeException ex) {
            log.warn("asr_segment_checkpoint_clear_failed videoMd5={}", videoMd5, ex);
        }
    }

    public void saveSummaryCheckpoint(String videoMd5, String goalDigest, SummaryResult summary) {
        if (videoMd5 == null || goalDigest == null || summary == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(
                    AnalysisTaskKeys.summaryCheckpoint(videoMd5, goalDigest),
                    JSON.toJSONString(summary),
                    Duration.ofHours(24));
        } catch (RuntimeException ex) {
            log.warn("summary_checkpoint_save_failed videoMd5={} goalDigest={}", videoMd5, goalDigest, ex);
        }
    }

    public SummaryResult readSummaryCheckpoint(String videoMd5, String goalDigest) {
        if (videoMd5 == null || goalDigest == null) {
            return null;
        }
        try {
            String json = redisTemplate.opsForValue().get(
                    AnalysisTaskKeys.summaryCheckpoint(videoMd5, goalDigest));
            if (json == null || json.isBlank()) {
                return null;
            }
            return JSON.parseObject(json, SummaryResult.class);
        } catch (RuntimeException ex) {
            log.warn("summary_checkpoint_read_failed videoMd5={} goalDigest={}", videoMd5, goalDigest, ex);
            return null;
        }
    }

    public void clearSummaryCheckpoint(String videoMd5, String goalDigest) {
        if (videoMd5 == null || goalDigest == null) {
            return;
        }
        try {
            redisTemplate.delete(AnalysisTaskKeys.summaryCheckpoint(videoMd5, goalDigest));
        } catch (RuntimeException ex) {
            log.warn("summary_checkpoint_clear_failed videoMd5={} goalDigest={}", videoMd5, goalDigest, ex);
        }
    }
}
