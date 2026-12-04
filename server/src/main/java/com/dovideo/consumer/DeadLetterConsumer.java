package com.dovideo.consumer;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.client.dto.SummaryResult;
import com.dovideo.dto.AnalysisTaskMessage;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.enums.AnalysisStageEnum;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.mapper.VideoTaskRecordMapper;
import com.dovideo.service.AnalysisStateService;
import com.dovideo.service.TaskEventService;
import com.dovideo.util.AnalysisTaskKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 死信队列消费者（DLQ 兜底）：
 * 当主消费者 3 次 MQ 重投全部耗尽后，消息进入 %DLQ%video-analysis-group。
 * 通过 CAS 条件更新（仅更新仍处于 QUEUED/PROCESSING 且匹配当前 goalDigest 的记录）防止迟到死信覆盖已成功或已切换新目标的任务。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "${app.mq.dlq-topic}",
        consumerGroup = "video-analysis-dlq-group")
public class DeadLetterConsumer implements RocketMQListener<AnalysisTaskMessage> {

    private final VideoTaskRecordMapper taskRecordMapper;
    private final TaskEventService taskEventService;
    private final AnalysisStateService stateService;

    @Override
    public void onMessage(AnalysisTaskMessage msg) {
        if (msg == null || msg.getTaskId() == null) {
            log.error("dead_letter_message_invalid payload={}", msg);
            return;
        }
        Long taskId = msg.getTaskId();
        String errorMsg = "分析重试次数已耗尽，任务进入死信队列，请联系管理员处理";
        String goalDigest = msg.getGoalDigest() != null && !msg.getGoalDigest().isBlank()
                ? msg.getGoalDigest()
                : (msg.getUserGoal() == null || msg.getUserGoal().isBlank()
                        ? null : AnalysisTaskKeys.goalDigest(msg.getUserGoal()));
        String ownerOrGoal = (msg.getOwnerToken() != null && !msg.getOwnerToken().isBlank())
                ? msg.getOwnerToken()
                : goalDigest;

        VideoTaskRecord current = taskRecordMapper.selectById(taskId);
        if (current == null) {
            return;
        }
        if (current.getStatus() != null && current.getStatus() == TaskStatusEnum.SUCCESS.getCode()) {
            log.info("dead_letter_ignored_already_succeeded taskId={}", taskId);
            return;
        }
        if (current.getGoalDigest() != null && goalDigest != null
                && !goalDigest.equals(current.getGoalDigest())) {
            log.info("dead_letter_ignored_stale_goal taskId={} dlqGoal={} currentGoal={}",
                    taskId, goalDigest, current.getGoalDigest());
            return;
        }

        UpdateWrapper<VideoTaskRecord> casUpdate = new UpdateWrapper<VideoTaskRecord>()
                .eq("id", taskId)
                .in("status", List.of(
                        TaskStatusEnum.QUEUED.getCode(),
                        TaskStatusEnum.PROCESSING.getCode()));
        if (goalDigest != null) {
            casUpdate.and(w -> w.isNull("goal_digest").or().eq("goal_digest", goalDigest));
        }
        int updated = taskRecordMapper.update(null, casUpdate
                .set("status", TaskStatusEnum.FAILED.getCode())
                .set("user_goal", msg.getUserGoal())
                .set("goal_digest", goalDigest)
                .set("error_msg", errorMsg)
                .set("update_time", LocalDateTime.now()));

        if (updated == 0) {
            log.info("dead_letter_cas_skipped taskId={}", taskId);
            return;
        }

        stateService.markFailed(taskId, goalDigest, errorMsg);
        if (ownerOrGoal != null) {
            stateService.releaseActiveIfOwned(taskId, ownerOrGoal);
        } else {
            stateService.releaseActive(taskId);
        }

        SummaryResult preserved = goalDigest == null
                ? null : stateService.readSummaryCheckpoint(msg.getVideoMd5(), goalDigest);
        if (preserved != null) {
            log.error("dead_letter_checkpoint_preserved taskId={} videoMd5={} goalDigest={} summaryJson={}",
                    taskId, msg.getVideoMd5(), goalDigest, JSON.toJSONString(preserved));
        } else {
            log.error("dead_letter_task_marked_failed taskId={} videoMd5={}", taskId, msg.getVideoMd5());
        }
        taskEventService.publishStage(
                taskId, AnalysisStageEnum.FAILED, errorMsg, 0, errorMsg);
    }
}
