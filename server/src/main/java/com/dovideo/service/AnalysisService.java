package com.dovideo.service;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.client.dto.SummaryResult;
import com.dovideo.common.ErrorCode;
import com.dovideo.config.AppProperties;
import com.dovideo.dto.AnalysisEvent;
import com.dovideo.dto.AnalysisStatusResponse;
import com.dovideo.dto.AnalysisSubmitResponse;
import com.dovideo.dto.AnalysisTaskMessage;
import com.dovideo.entity.AiSummaryResult;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.entity.VideoTranscription;
import com.dovideo.enums.AnalysisStageEnum;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.exception.BusinessException;
import com.dovideo.mapper.AiSummaryResultMapper;
import com.dovideo.mapper.VideoTaskRecordMapper;
import com.dovideo.mapper.VideoTranscriptionMapper;
import com.dovideo.util.AnalysisTaskKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisService {

    private final VideoTaskRecordMapper taskRecordMapper;
    private final VideoTranscriptionMapper transcriptionMapper;
    private final AiSummaryResultMapper summaryMapper;
    private final RocketMQTemplate rocketMQTemplate;
    private final AnalysisStateService stateService;
    private final AudioExtractionService audioExtractionService;
    private final AnalysisResultWriter resultWriter;
    private final AppProperties appProperties;
    private final TaskEventService taskEventService;
    private final AnalysisMetrics metrics;

    /**
     * API 入口统一通过 Redis SET NX 携带唯一 ownerToken 抢占当前上传任务的活动锁。
     * 无论是命中历史结果直接复用还是投递 MQ，均在持有同一把任务级活动锁内完成主表更新，杜绝并发切换目标时的状态互相覆盖。
     */
    public AnalysisSubmitResponse submit(Long taskId, String userGoal, Long userId) {
        VideoTaskRecord task = requireReadyOwnedTask(taskId, userId);
        String goal = AnalysisTaskKeys.normalizeGoal(userGoal);
        String goalDigest = AnalysisTaskKeys.goalDigest(goal);

        String activeGoalDigest = stateService.activeGoalDigest(taskId);
        if (activeGoalDigest != null && !goalDigest.equals(activeGoalDigest)) {
            metrics.submit("duplicate");
            return response(task, goalDigest, false, "该任务已有其他目标正在分析，请稍后重试",
                    TaskStatusEnum.QUEUED, "DUPLICATE");
        }

        String ownerToken = AnalysisStateService.newOwnerToken(goalDigest);
        if (!stateService.acquireActive(taskId, ownerToken)) {
            metrics.submit("duplicate");
            log.info("analysis_submit_duplicated taskId={} videoMd5={}", taskId, task.getVideoMd5());
            return response(task, goalDigest, false, "该任务正在分析中，请勿重复提交",
                    TaskStatusEnum.QUEUED, "DUPLICATE");
        }

        if (hasExistingResult(task.getVideoMd5(), goalDigest)) {
            try {
                task.setUserGoal(goal);
                task.setGoalDigest(goalDigest);
                task.setStatus(TaskStatusEnum.SUCCESS.getCode());
                task.setErrorMsg(null);
                task.setUpdateTime(LocalDateTime.now());
                taskRecordMapper.update(null, new UpdateWrapper<VideoTaskRecord>()
                        .eq("id", taskId)
                        .set("status", TaskStatusEnum.SUCCESS.getCode())
                        .set("user_goal", goal)
                        .set("goal_digest", goalDigest)
                        .set("error_msg", null)
                        .set("update_time", task.getUpdateTime()));
                resultWriter.cacheSuccess(task, ownerToken);
                taskEventService.publishStage(
                        taskId, AnalysisStageEnum.REUSED, "命中同目标历史结果，已直接复用", 100);
                metrics.submit("reused");
                return response(task, goalDigest, true, "命中同目标历史结果，已直接复用",
                        TaskStatusEnum.SUCCESS, "REUSED");
            } finally {
                stateService.releaseActiveIfOwned(taskId, ownerToken);
            }
        }

        Integer prevStatus = task.getStatus();
        String prevGoal = task.getUserGoal();
        String prevGoalDigest = task.getGoalDigest();
        String prevErrorMsg = task.getErrorMsg();

        try {
            task.setUserGoal(goal);
            task.setGoalDigest(goalDigest);
            task.setStatus(TaskStatusEnum.QUEUED.getCode());
            task.setErrorMsg(null);
            task.setUpdateTime(LocalDateTime.now());
            taskRecordMapper.updateById(task);
            stateService.markProcessing(taskId);
            taskEventService.publishStage(
                    taskId, AnalysisStageEnum.QUEUED, "任务已进入异步分析队列", 0);

            AnalysisTaskMessage message = AnalysisTaskMessage.builder()
                    .taskId(taskId)
                    .userId(userId)
                    .videoMd5(task.getVideoMd5())
                    .minioPath(task.getFileUrl())
                    .userGoal(goal)
                    .goalDigest(goalDigest)
                    .ownerToken(ownerToken)
                    .build();
            SendResult sendResult = rocketMQTemplate.syncSend(
                    appProperties.getMq().getAnalysisTopic(), message);
            if (!isBrokerAccepted(sendResult)) {
                throw new IllegalStateException("RocketMQ 未确认接收任务消息");
            }
            metrics.submit("accepted");
            log.info("analysis_mq_sent taskId={} videoMd5={} msgId={} status={}",
                    taskId, task.getVideoMd5(), sendResult.getMsgId(), sendResult.getSendStatus());
            return response(task, goalDigest, false, "任务已进入异步分析队列",
                    TaskStatusEnum.QUEUED, "ACCEPTED");
        } catch (RuntimeException ex) {
            rollbackFailedSubmissionSafely(
                    task, ownerToken, goalDigest, prevStatus, prevGoal, prevGoalDigest, prevErrorMsg);
            metrics.mqSendFailure();
            metrics.submit("failed");
            log.error("analysis_mq_send_failed taskId={}", taskId, ex);
            throw new BusinessException(
                    ErrorCode.SERVICE_UNAVAILABLE, "系统繁忙，任务投递失败，请重试", ex);
        }
    }

    /**
     * SEND_OK 以及刷盘/主从同步超时状态（FLUSH_DISK_TIMEOUT / FLUSH_SLAVE_TIMEOUT / SLAVE_NOT_AVAILABLE）
     * 均表示消息已进入 Broker 内存队列并将投递给消费者，不可误判为未入队而逆向回滚。
     */
    static boolean isBrokerAccepted(SendResult sendResult) {
        if (sendResult == null || sendResult.getSendStatus() == null) {
            return false;
        }
        SendStatus s = sendResult.getSendStatus();
        return s == SendStatus.SEND_OK
                || s == SendStatus.FLUSH_DISK_TIMEOUT
                || s == SendStatus.FLUSH_SLAVE_TIMEOUT
                || s == SendStatus.SLAVE_NOT_AVAILABLE;
    }

    /**
     * 仅当数据库记录仍停留在本次写入的 QUEUED + goalDigest 时才执行 CAS 条件回滚，
     * 既不覆盖超时期间已被消费者推进为 PROCESSING/SUCCESS 的任务，也完整保留提交前的历史成功状态。
     */
    private void rollbackFailedSubmissionSafely(VideoTaskRecord task,
                                                String ownerToken,
                                                String failedGoalDigest,
                                                Integer prevStatus,
                                                String prevGoal,
                                                String prevGoalDigest,
                                                String prevErrorMsg) {
        Long taskId = task.getId();
        int fallbackStatus = prevStatus == null ? TaskStatusEnum.UPLOADED.getCode() : prevStatus;
        int restored = taskRecordMapper.update(null, new UpdateWrapper<VideoTaskRecord>()
                .eq("id", taskId)
                .eq("status", TaskStatusEnum.QUEUED.getCode())
                .eq("goal_digest", failedGoalDigest)
                .set("status", fallbackStatus)
                .set("user_goal", prevGoal)
                .set("goal_digest", prevGoalDigest)
                .set("error_msg", prevErrorMsg)
                .set("update_time", LocalDateTime.now()));
        if (restored > 0 || prevStatus == null) {
            stateService.clearStatus(taskId);
            taskEventService.clearStage(taskId);
        }
        stateService.releaseActiveIfOwned(taskId, ownerToken);
    }

    public AnalysisStatusResponse getStatus(Long taskId, Long userId) {
        VideoTaskRecord task = requireOwnedTask(taskId, userId);

        // 以 MySQL 持久化的终态 SUCCESS 作为最高优先级权威真源，防止任何旧失败缓存屏蔽已完成结果
        if (task.getStatus() != null && task.getStatus() == TaskStatusEnum.SUCCESS.getCode()) {
            return buildSuccessResponse(task);
        }

        String cached = stateService.readStatus(taskId);
        AnalysisEvent stageSnapshot = taskEventService.readStage(taskId);
        String matchedFailedReason = AnalysisStateService.parseMatchingFailedReason(cached, task.getGoalDigest());

        if (matchedFailedReason != null) {
            return baseStatus(task)
                    .status(TaskStatusEnum.FAILED.getCode())
                    .statusLabel("FAILED")
                    .stage(AnalysisStageEnum.FAILED.name())
                    .stageLabel(AnalysisStageEnum.FAILED.getDefaultMessage())
                    .progress(0)
                    .message(stageSnapshot == null ? "分析失败，请稍后重试" : stageSnapshot.getMessage())
                    .errorMsg(matchedFailedReason)
                    .build();
        }

        TaskStatusEnum status = TaskStatusEnum.fromCode(task.getStatus());
        String message = switch (status) {
            case QUEUED -> "任务已排队，等待消费者处理";
            case PROCESSING -> "正在提取音频并调用 AI 分析";
            case MERGING -> "视频合并中";
            case FAILED -> "分析失败，请稍后重试";
            default -> "任务已提交";
        };
        if (stageSnapshot != null && stageSnapshot.getMessage() != null
                && !stageSnapshot.getMessage().isBlank()) {
            message = stageSnapshot.getMessage();
        }
        if (AnalysisStateService.RETRYING.equals(cached)) {
            message = "本次执行失败，正在等待消息队列自动重试";
        }
        return baseStatus(task)
                .status(status.getCode())
                .statusLabel(status.getRedisLabel())
                .message(message)
                .stage(stageSnapshot == null ? status.getRedisLabel() : stageSnapshot.getStage())
                .stageLabel(stageSnapshot == null ? message : stageSnapshot.getStageLabel())
                .progress(stageSnapshot == null ? 0 : stageSnapshot.getProgress())
                .errorMsg(task.getErrorMsg())
                .build();
    }

    public AnalysisEvent eventSnapshot(Long taskId, Long userId) {
        VideoTaskRecord task = requireOwnedTask(taskId, userId);
        TaskStatusEnum status = TaskStatusEnum.fromCode(task.getStatus());
        if (status == TaskStatusEnum.SUCCESS) {
            return terminalEvent(taskId, AnalysisStageEnum.COMPLETED, "分析完成");
        }
        if (status == TaskStatusEnum.FAILED) {
            return terminalEvent(taskId, AnalysisStageEnum.FAILED,
                    task.getErrorMsg() == null ? "分析失败，请稍后重试" : task.getErrorMsg());
        }
        AnalysisEvent snapshot = taskEventService.readStage(taskId);
        if (snapshot != null) {
            return snapshot;
        }
        AnalysisStageEnum stage = status == TaskStatusEnum.QUEUED
                ? AnalysisStageEnum.QUEUED : AnalysisStageEnum.CONSUMING;
        String message = status == TaskStatusEnum.UPLOADED
                ? "视频已上传，等待提交分析" : stage.getDefaultMessage();
        return AnalysisEvent.builder()
                .taskId(taskId)
                .status(status.getCode())
                .statusLabel(status.getRedisLabel())
                .stage(stage.name())
                .stageLabel(message)
                .message(message)
                .progress(status == TaskStatusEnum.UPLOADED ? 0 : stage.getDefaultProgress())
                .timestamp(System.currentTimeMillis())
                .build();
    }

    public long runSynchronousBenchmark(Long taskId, String userGoal, Long userId) {
        if (!appProperties.isMockEnabled()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "同步对照组接口仅在 Mock 模式开放");
        }
        VideoTaskRecord task = requireReadyOwnedTask(taskId, userId);
        String goal = AnalysisTaskKeys.normalizeGoal(userGoal);
        String goalDigest = AnalysisTaskKeys.goalDigest(goal);
        String ownerToken = AnalysisStateService.newOwnerToken(goalDigest);
        if (!stateService.acquireActive(taskId, ownerToken)) {
            throw new BusinessException(ErrorCode.CONFLICT, "该任务正在分析中，请勿并发执行压测对照");
        }
        try {
            task.setUserGoal(goal);
            task.setGoalDigest(goalDigest);
            long started = System.currentTimeMillis();
            task.setStatus(TaskStatusEnum.PROCESSING.getCode());
            task.setUpdateTime(LocalDateTime.now());
            taskRecordMapper.updateById(task);
            String transcript = audioExtractionService.transcribeFromMinio(task.getVideoMd5(), task.getFileUrl(), null);
            SummaryResult summary = audioExtractionService.analyzeTranscript(transcript, goal);
            resultWriter.persist(task, transcript, summary);
            resultWriter.cacheSuccess(task, ownerToken);
            return System.currentTimeMillis() - started;
        } finally {
            stateService.releaseActiveIfOwned(taskId, ownerToken);
        }
    }

    public VideoTaskRecord requireReadyOwnedTask(Long taskId, Long userId) {
        VideoTaskRecord task = requireOwnedTask(taskId, userId);
        if (task.getStatus() != null && task.getStatus() == TaskStatusEnum.MERGING.getCode()) {
            throw new BusinessException(ErrorCode.CONFLICT, "视频正在合并中，请等待合并完成后再提交分析");
        }
        if (task.getFileUrl() == null || task.getFileUrl().isBlank()
                || task.getFileUrl().startsWith(appProperties.getMinio().getStagingPrefix())) {
            throw new BusinessException(ErrorCode.CONFLICT, "视频文件尚未合并校验完成，无法提交分析");
        }
        return task;
    }

    public VideoTaskRecord requireOwnedTask(Long taskId, Long userId) {
        VideoTaskRecord task = taskRecordMapper.selectById(taskId);
        if (task == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "视频任务不存在");
        }
        if (!task.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权操作他人视频任务");
        }
        return task;
    }

    public boolean hasExistingResult(String videoMd5, String goalDigest) {
        Long transcriptCount = transcriptionMapper.selectCount(
                new LambdaQueryWrapper<VideoTranscription>()
                        .eq(VideoTranscription::getVideoMd5, videoMd5));
        Long summaryCount = summaryMapper.selectCount(
                new LambdaQueryWrapper<AiSummaryResult>()
                        .eq(AiSummaryResult::getVideoMd5, videoMd5)
                        .eq(AiSummaryResult::getGoalDigest, goalDigest));
        return transcriptCount != null && transcriptCount > 0
                && summaryCount != null && summaryCount > 0;
    }

    private AnalysisStatusResponse buildSuccessResponse(VideoTaskRecord task) {
        VideoTranscription transcription = transcriptionMapper.selectOne(
                new LambdaQueryWrapper<VideoTranscription>()
                        .eq(VideoTranscription::getVideoMd5, task.getVideoMd5())
                        .last("LIMIT 1"));
        AiSummaryResult summary = findSummary(task.getVideoMd5(), task.getGoalDigest());
        SummaryResult parsedSummary = null;
        if (summary != null && summary.getStructuredData() != null) {
            parsedSummary = JSON.parseObject(summary.getStructuredData(), SummaryResult.class);
        }
        return baseStatus(task)
                .status(TaskStatusEnum.SUCCESS.getCode())
                .statusLabel(AnalysisStateService.SUCCESS)
                .message("分析完成")
                .stage(AnalysisStageEnum.COMPLETED.name())
                .stageLabel(AnalysisStageEnum.COMPLETED.getDefaultMessage())
                .progress(100)
                .transcription(transcription == null ? null : transcription.getTranscriptionContent())
                .summary(parsedSummary)
                .build();
    }

    private AiSummaryResult findSummary(String videoMd5, String goalDigest) {
        if (goalDigest == null || goalDigest.isBlank()) {
            return null;
        }
        return summaryMapper.selectOne(
                new LambdaQueryWrapper<AiSummaryResult>()
                        .eq(AiSummaryResult::getVideoMd5, videoMd5)
                        .eq(AiSummaryResult::getGoalDigest, goalDigest)
                        .last("LIMIT 1"));
    }

    private AnalysisStatusResponse.AnalysisStatusResponseBuilder baseStatus(VideoTaskRecord task) {
        return AnalysisStatusResponse.builder()
                .taskId(task.getId())
                .videoMd5(task.getVideoMd5())
                .userGoal(task.getUserGoal())
                .goalDigest(task.getGoalDigest());
    }

    private AnalysisEvent terminalEvent(Long taskId, AnalysisStageEnum stage, String message) {
        return AnalysisEvent.builder()
                .taskId(taskId)
                .status(stage.getStatus())
                .statusLabel(stage.getStatusLabel())
                .stage(stage.name())
                .stageLabel(stage.getDefaultMessage())
                .message(message)
                .progress(stage.getDefaultProgress())
                .errorMsg(stage == AnalysisStageEnum.FAILED ? message : null)
                .timestamp(System.currentTimeMillis())
                .build();
    }

    private AnalysisSubmitResponse response(VideoTaskRecord task,
                                            String goalDigest,
                                            boolean reused,
                                            String message,
                                            TaskStatusEnum status,
                                            String disposition) {
        return AnalysisSubmitResponse.builder()
                .taskId(task.getId())
                .videoMd5(task.getVideoMd5())
                .goalDigest(goalDigest)
                .status(status.getCode())
                .statusLabel(status.getRedisLabel())
                .disposition(disposition)
                .reused(reused)
                .message(message)
                .build();
    }
}
