package com.dovideo.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.mapper.VideoTaskRecordMapper;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 分片合并最终一致性后台校准任务：
 * 解决“MinIO composeObject 已经合并成功，但紧接着更新 MySQL 状态时数据库宕机或网络中断”导致的数据不一致问题。
 * 多节点部署下通过 Redisson 分布式任务锁 dovideo:job:upload-reconcile 保证单实例互斥巡检。
 */
@Slf4j
@Component
public class UploadReconciliationJob {

    public static final String JOB_LOCK_KEY = "dovideo:job:upload-reconcile";

    private final VideoTaskRecordMapper taskRecordMapper;
    private final MinioService minioService;
    private final StringRedisTemplate redisTemplate;
    private final UploadService uploadService;
    private final RedissonClient redissonClient;

    @Autowired
    public UploadReconciliationJob(VideoTaskRecordMapper taskRecordMapper,
                                   MinioService minioService,
                                   StringRedisTemplate redisTemplate,
                                   UploadService uploadService,
                                   RedissonClient redissonClient) {
        this.taskRecordMapper = taskRecordMapper;
        this.minioService = minioService;
        this.redisTemplate = redisTemplate;
        this.uploadService = uploadService;
        this.redissonClient = redissonClient;
    }

    public UploadReconciliationJob(VideoTaskRecordMapper taskRecordMapper,
                                   MinioService minioService,
                                   StringRedisTemplate redisTemplate) {
        this(taskRecordMapper, minioService, redisTemplate, null, null);
    }

    /**
     * 每 10 分钟巡检一次卡在“合并中(status=5)”超过 5 分钟的任务（走 idx_status_create 联合索引）
     */
    @Scheduled(fixedDelayString = "${app.upload.reconcile-interval-ms:600000}")
    public int reconcileStuckMergingTasks() {
        RLock jobLock = redissonClient == null ? null : redissonClient.getLock(JOB_LOCK_KEY);
        if (jobLock != null && !jobLock.tryLock()) {
            log.debug("upload_reconcile_skipped_locked_by_peer");
            return 0;
        }
        try {
            return doReconcile();
        } finally {
            if (jobLock != null && jobLock.isHeldByCurrentThread()) {
                jobLock.unlock();
            }
        }
    }

    private int doReconcile() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(5);
        List<VideoTaskRecord> stuckRecords = taskRecordMapper.selectList(
                new LambdaQueryWrapper<VideoTaskRecord>()
                        .eq(VideoTaskRecord::getStatus, TaskStatusEnum.MERGING.getCode())
                        .lt(VideoTaskRecord::getCreateTime, threshold));

        int repairedCount = 0;
        for (VideoTaskRecord record : stuckRecords) {
            RLock userMergeLock = null;
            if (redissonClient != null) {
                String mergeKey = record.getUserId() != null
                        ? UploadService.MERGE_LOCK_KEY_PREFIX + record.getUserId() + ":" + record.getVideoMd5()
                        : UploadService.MERGE_LOCK_KEY_PREFIX + record.getVideoMd5();
                userMergeLock = redissonClient.getLock(mergeKey);
                if (!userMergeLock.tryLock()) {
                    // 主合并线程仍在执行中，跳过避免并发误判已转正删除的 staging 对象
                    continue;
                }
            }
            try {
                if (minioService.objectExists(record.getFileUrl())) {
                    String actualMd5;
                    try {
                        actualMd5 = minioService.calculateObjectMd5(record.getFileUrl());
                    } catch (RuntimeException ex) {
                        log.warn("upload_merge_reconcile_md5_read_failed taskId={} videoMd5={}",
                                record.getId(), record.getVideoMd5(), ex);
                        continue;
                    }

                    if (record.getVideoMd5().equalsIgnoreCase(actualMd5)) {
                        String finalUrl = record.getFileUrl();
                        if (uploadService != null && minioService.isStagingObjectKey(finalUrl)) {
                            finalUrl = uploadService.promoteVerifiedStagingObject(
                                    record.getId(),
                                    record.getUserId(),
                                    record.getVideoMd5(),
                                    record.getFileName(),
                                    finalUrl);
                        }
                        int updated = taskRecordMapper.update(null, new UpdateWrapper<VideoTaskRecord>()
                                .eq("id", record.getId())
                                .eq("status", TaskStatusEnum.MERGING.getCode())
                                .set("file_url", finalUrl)
                                .set("status", TaskStatusEnum.UPLOADED.getCode())
                                .set("error_msg", null)
                                .set("update_time", LocalDateTime.now()));
                        if (updated > 0) {
                            clearUploadArtifacts(record);
                            repairedCount++;
                            log.info("upload_merge_reconciled_to_uploaded taskId={} videoMd5={}",
                                    record.getId(), record.getVideoMd5());
                        }
                    } else {
                        if (discardInvalidObject(record, actualMd5)) {
                            repairedCount++;
                            log.error("upload_merge_reconciled_md5_mismatch taskId={} videoMd5={} actualMd5={}",
                                    record.getId(), record.getVideoMd5(), actualMd5);
                        }
                    }
                } else {
                    if (markTaskFailed(record, "分片合并中断，请重新触发合并", false)) {
                        log.warn("upload_merge_reconciled_to_failed taskId={} videoMd5={}",
                                record.getId(), record.getVideoMd5());
                    }
                }
            } finally {
                if (userMergeLock != null && userMergeLock.isHeldByCurrentThread()) {
                    userMergeLock.unlock();
                }
            }
        }
        return repairedCount;
    }

    private boolean discardInvalidObject(VideoTaskRecord record, String actualMd5) {
        if (!markTaskFailed(record, "完整文件内容校验失败，请重新上传", true)) {
            return false;
        }
        try {
            minioService.removeObject(record.getFileUrl());
        } catch (RuntimeException ex) {
            log.error("reconcile_invalid_object_cleanup_failed taskId={} objectKey={}",
                    record.getId(), record.getFileUrl(), ex);
        }
        return true;
    }

    private boolean markTaskFailed(VideoTaskRecord record, String message, boolean clearChunks) {
        int updated = taskRecordMapper.update(null, new UpdateWrapper<VideoTaskRecord>()
                .eq("id", record.getId())
                .eq("status", TaskStatusEnum.MERGING.getCode())
                .set("file_url", null)
                .set("status", TaskStatusEnum.FAILED.getCode())
                .set("error_msg", message)
                .set("update_time", LocalDateTime.now()));
        if (updated > 0 && clearChunks) {
            clearUploadArtifacts(record);
        }
        return updated > 0;
    }

    private void clearUploadArtifacts(VideoTaskRecord record) {
        String key = record.getUserId() != null
                ? UploadService.UPLOAD_SET_KEY_PREFIX + record.getUserId() + ":" + record.getVideoMd5()
                : UploadService.UPLOAD_SET_KEY_PREFIX + record.getVideoMd5();
        try {
            redisTemplate.delete(key);
        } catch (RuntimeException ex) {
            log.warn("reconcile_upload_redis_cleanup_failed taskId={} videoMd5={}",
                    record.getId(), record.getVideoMd5(), ex);
        }
        if (record.getTotalChunks() != null && record.getTotalChunks() > 0) {
            minioService.removeChunkObjects(record.getUserId(), record.getVideoMd5(), record.getTotalChunks());
        }
    }
}
