package com.dovideo.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.config.AppProperties;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.enums.AnalysisStageEnum;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.mapper.VideoTaskRecordMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Slf4j
@Component
public class AnalysisRecoveryJob {

    public static final String JOB_LOCK_KEY = "dovideo:job:analysis-recovery";

    private final VideoTaskRecordMapper taskRecordMapper;
    private final AnalysisStateService stateService;
    private final TaskEventService taskEventService;
    private final AnalysisMetrics metrics;
    private final AppProperties appProperties;
    private final RedissonClient redissonClient;

    @Autowired
    public AnalysisRecoveryJob(VideoTaskRecordMapper taskRecordMapper,
                               AnalysisStateService stateService,
                               TaskEventService taskEventService,
                               AnalysisMetrics metrics,
                               AppProperties appProperties,
                               RedissonClient redissonClient) {
        this.taskRecordMapper = taskRecordMapper;
        this.stateService = stateService;
        this.taskEventService = taskEventService;
        this.metrics = metrics;
        this.appProperties = appProperties;
        this.redissonClient = redissonClient;
    }

    public AnalysisRecoveryJob(VideoTaskRecordMapper taskRecordMapper,
                               AnalysisStateService stateService,
                               TaskEventService taskEventService,
                               AnalysisMetrics metrics,
                               AppProperties appProperties) {
        this(taskRecordMapper, stateService, taskEventService, metrics, appProperties, null);
    }

    @Scheduled(fixedDelayString = "${app.analysis.recovery-interval-ms:300000}")
    public int recoverStaleTasks() {
        RLock jobLock = redissonClient == null ? null : redissonClient.getLock(JOB_LOCK_KEY);
        if (jobLock != null && !jobLock.tryLock()) {
            log.debug("analysis_recovery_skipped_locked_by_peer");
            return 0;
        }
        try {
            return doRecoverStaleTasks();
        } finally {
            if (jobLock != null && jobLock.isHeldByCurrentThread()) {
                jobLock.unlock();
            }
        }
    }

    private int doRecoverStaleTasks() {
        LocalDateTime threshold = LocalDateTime.now()
                .minusMinutes(appProperties.getAnalysis().getStaleAfterMinutes());
        List<VideoTaskRecord> candidates = taskRecordMapper.selectList(
                new LambdaQueryWrapper<VideoTaskRecord>()
                        .in(VideoTaskRecord::getStatus,
                                TaskStatusEnum.QUEUED.getCode(),
                                TaskStatusEnum.PROCESSING.getCode())
                        .lt(VideoTaskRecord::getUpdateTime, threshold));

        int recovered = 0;
        for (VideoTaskRecord task : candidates) {
            if (stateService.isActive(task.getId())) {
                continue;
            }
            String message = "分析任务长时间未推进且活动锁已失效，请重新提交";
            UpdateWrapper<VideoTaskRecord> casWrapper = new UpdateWrapper<VideoTaskRecord>()
                    .eq("id", task.getId())
                    .in("status", List.of(
                            TaskStatusEnum.QUEUED.getCode(),
                            TaskStatusEnum.PROCESSING.getCode()));
            if (task.getUpdateTime() != null) {
                casWrapper.eq("update_time", task.getUpdateTime());
            }
            int updated = taskRecordMapper.update(null, casWrapper
                    .set("status", TaskStatusEnum.FAILED.getCode())
                    .set("error_msg", message)
                    .set("update_time", LocalDateTime.now()));
            if (updated == 0) {
                // 扫描与恢复窗口内任务已被消费者正常完成并释放活动锁，跳过不覆盖终态
                continue;
            }
            stateService.markFailed(task.getId(), task.getGoalDigest(), message);
            taskEventService.publishStage(
                    task.getId(), AnalysisStageEnum.FAILED, message, 0, message);
            metrics.staleRecovered();
            recovered++;
            log.warn("analysis_stale_task_recovered taskId={} videoMd5={}",
                    task.getId(), task.getVideoMd5());
        }
        return recovered;
    }
}
