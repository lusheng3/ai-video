package com.dovideo.service;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.client.dto.SummaryResult;
import com.dovideo.entity.AiSummaryResult;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.entity.VideoTranscription;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.mapper.AiSummaryResultMapper;
import com.dovideo.mapper.VideoTaskRecordMapper;
import com.dovideo.mapper.VideoTranscriptionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 分析结果落库器：
 * 1. 逐字稿写入 video_transcription（捕获唯一键冲突时核验是否被逻辑删除行占用，必要时原子复活，杜绝空壳成功任务）；
 * 2. 结构化总结写入 ai_summary_result（按 video_md5 + goal_digest 复合唯一键防重与复活兜底）；
 * 3. 主表通过 CAS 条件更新为 SUCCESS（不覆盖并发切换的新目标），并原子释放所属活动锁。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisResultWriter {

    private final VideoTranscriptionMapper transcriptionMapper;
    private final AiSummaryResultMapper summaryMapper;
    private final VideoTaskRecordMapper taskRecordMapper;
    private final AnalysisStateService stateService;

    @Transactional
    public void persist(VideoTaskRecord task, String transcript, SummaryResult summary) {
        saveTranscriptionIfAbsent(task, transcript);
        saveSummary(task, summary);
        markTaskSuccess(task);
    }

    public boolean markTaskSuccess(VideoTaskRecord task) {
        LocalDateTime now = LocalDateTime.now();
        UpdateWrapper<VideoTaskRecord> wrapper = new UpdateWrapper<VideoTaskRecord>()
                .eq("id", task.getId());
        if (task.getGoalDigest() != null && !task.getGoalDigest().isBlank()) {
            wrapper.and(w -> w.isNull("goal_digest")
                    .or().eq("goal_digest", task.getGoalDigest()));
        }
        int rows = taskRecordMapper.update(null, wrapper
                .set("status", TaskStatusEnum.SUCCESS.getCode())
                .set("user_goal", task.getUserGoal())
                .set("goal_digest", task.getGoalDigest())
                .set("error_msg", null)
                .set("update_time", now));
        if (rows > 0) {
            task.setStatus(TaskStatusEnum.SUCCESS.getCode());
            task.setUpdateTime(now);
            task.setErrorMsg(null);
            return true;
        }
        return false;
    }

    @Transactional
    public void saveTranscriptionIfAbsent(VideoTaskRecord task, String transcript) {
        VideoTranscription existing = findActiveTranscription(task.getVideoMd5());
        if (existing != null) {
            log.info("transcription_already_exists videoMd5={} taskId={}", task.getVideoMd5(), task.getId());
            return;
        }
        String safeTranscript = transcript == null ? "" : transcript;
        int wordCount = safeTranscript.length();
        try {
            transcriptionMapper.insert(VideoTranscription.builder()
                    .taskId(task.getId())
                    .videoMd5(task.getVideoMd5())
                    .transcriptionContent(safeTranscript)
                    .wordCount(wordCount)
                    .createTime(LocalDateTime.now())
                    .updateTime(LocalDateTime.now())
                    .isDeleted(0)
                    .build());
        } catch (DuplicateKeyException ex) {
            // 若并发另一线程刚插入有效行则幂等放行；若唯一索引被历史软删行(is_deleted=1)占用则原子复活
            if (findActiveTranscription(task.getVideoMd5()) == null) {
                int revived = transcriptionMapper.reviveByVideoMd5(
                        task.getId(), task.getVideoMd5(), safeTranscript, wordCount);
                if (revived <= 0 && findActiveTranscription(task.getVideoMd5()) == null) {
                    throw new IllegalStateException("逐字稿唯一键冲突且无法复活有效记录", ex);
                }
                log.info("transcription_revived_from_soft_deleted videoMd5={}", task.getVideoMd5());
            } else {
                log.warn("transcription_duplicate_key_ignored videoMd5={}", task.getVideoMd5());
            }
        }
    }

    private void saveSummary(VideoTaskRecord task, SummaryResult summary) {
        AiSummaryResult existing = findActiveSummary(task.getVideoMd5(), task.getGoalDigest());
        if (existing != null) {
            log.info("summary_already_exists videoMd5={} goalDigest={} taskId={}",
                    task.getVideoMd5(), task.getGoalDigest(), task.getId());
            return;
        }
        String structuredJson = JSON.toJSONString(summary);
        int tokenCost = summary.getTokenCost() == null ? 0 : summary.getTokenCost();
        try {
            summaryMapper.insert(AiSummaryResult.builder()
                    .taskId(task.getId())
                    .videoMd5(task.getVideoMd5())
                    .goalDigest(task.getGoalDigest())
                    .structuredData(structuredJson)
                    .tokenCost(tokenCost)
                    .createTime(LocalDateTime.now())
                    .updateTime(LocalDateTime.now())
                    .isDeleted(0)
                    .build());
        } catch (DuplicateKeyException ex) {
            if (findActiveSummary(task.getVideoMd5(), task.getGoalDigest()) == null) {
                int revived = summaryMapper.reviveByVideoAndGoal(
                        task.getId(), task.getVideoMd5(), task.getGoalDigest(), structuredJson, tokenCost);
                if (revived <= 0 && findActiveSummary(task.getVideoMd5(), task.getGoalDigest()) == null) {
                    throw new IllegalStateException("AI总结唯一键冲突且无法复活有效记录", ex);
                }
                log.info("summary_revived_from_soft_deleted videoMd5={} goalDigest={}",
                        task.getVideoMd5(), task.getGoalDigest());
            } else {
                log.warn("summary_duplicate_key_ignored videoMd5={} goalDigest={}",
                        task.getVideoMd5(), task.getGoalDigest());
            }
        }
    }

    private VideoTranscription findActiveTranscription(String videoMd5) {
        return transcriptionMapper.selectOne(
                new LambdaQueryWrapper<VideoTranscription>()
                        .eq(VideoTranscription::getVideoMd5, videoMd5)
                        .last("LIMIT 1"));
    }

    private AiSummaryResult findActiveSummary(String videoMd5, String goalDigest) {
        return summaryMapper.selectOne(
                new LambdaQueryWrapper<AiSummaryResult>()
                        .eq(AiSummaryResult::getVideoMd5, videoMd5)
                        .eq(AiSummaryResult::getGoalDigest, goalDigest)
                        .last("LIMIT 1"));
    }

    public void cacheSuccess(VideoTaskRecord task) {
        cacheSuccess(task, task.getGoalDigest());
    }

    public void cacheSuccess(VideoTaskRecord task, String expectedOwnerOrGoal) {
        stateService.markSuccess(task.getId(), task.getVideoMd5(), task.getGoalDigest());
        if (expectedOwnerOrGoal != null && !expectedOwnerOrGoal.isBlank()) {
            stateService.releaseActiveIfOwned(task.getId(), expectedOwnerOrGoal);
        } else {
            stateService.releaseActive(task.getId());
        }
    }
}
