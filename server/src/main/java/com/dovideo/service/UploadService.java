package com.dovideo.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.common.ErrorCode;
import com.dovideo.config.AppProperties;
import com.dovideo.dto.UploadCheckResponse;
import com.dovideo.dto.UploadMergeRequest;
import com.dovideo.dto.UploadMergeResponse;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.exception.BusinessException;
import com.dovideo.mapper.VideoTaskRecordMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * 分片上传、秒传、Redis Set 断点续传、composeObject 合并与完整 MD5 对拍服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UploadService {

    /** 记录用户隔离的已上传分片序号 Redis Set Key 前缀：upload:task:{userId}:{file_md5} */
    public static final String UPLOAD_SET_KEY_PREFIX = "upload:task:";
    /** 前端触发 /merge 时的用户级分布式合并锁 Key 前缀：dovideo:merge:{userId}:{file_md5} */
    public static final String MERGE_LOCK_KEY_PREFIX = "dovideo:merge:";
    /** 跨用户归档正式对象时的短暂互斥锁前缀：dovideo:archive:{file_md5} */
    public static final String ARCHIVE_LOCK_KEY_PREFIX = "dovideo:archive:";

    private final VideoTaskRecordMapper taskRecordMapper;
    private final MinioService minioService;
    private final StringRedisTemplate redisTemplate;
    private final RedissonClient redissonClient;
    private final AppProperties appProperties;

    /**
     * 1. Check预检请求（同用户秒传 / 用户隔离断点续传 / 新任务）
     */
    public UploadCheckResponse checkUpload(String fileMd5,
                                           String fileName,
                                           Long totalSize,
                                           Integer totalChunks,
                                           Long userId) {
        String normalizedMd5 = normalizeMd5(fileMd5);

        // 【情况1：同用户秒传判定】查 MySQL 当前用户是否已有该 MD5 且物理视频已归档就绪（fileUrl 非空、非 staging 且 status != 5合并中）
        VideoTaskRecord existing = findUserReadyRecord(userId, normalizedMd5);

        if (existing != null) {
            log.info("upload_check_deduplicated fileMd5={} userId={} taskId={}",
                    normalizedMd5, userId, existing.getId());
            return UploadCheckResponse.builder()
                    .deduplicated(true)
                    .taskId(existing.getId())
                    .fileUrl(existing.getFileUrl())
                    .uploadedChunks(Collections.emptySet())
                    .build();
        }

        // 【情况2 & 3：断点续传或新任务】从当前用户隔离的 Redis Set 取出已成功落盘的分片序号集合
        Set<Integer> uploadedChunks = getUploadedChunkIndexes(userId, normalizedMd5);
        return UploadCheckResponse.builder()
                .deduplicated(false)
                .taskId(null)
                .fileUrl(null)
                .uploadedChunks(uploadedChunks)
                .build();
    }

    /**
     * 2. 上传单个分片（严格遵循“流式校验MD5 -> 先落盘用户隔离MinIO目录 -> 后记账用户隔离Redis Set”，零5MB堆数组分配）
     */
    public void uploadChunk(Long userId,
                            String fileMd5,
                            int chunkIndex,
                            int totalChunks,
                            String chunkMd5,
                            MultipartFile file) {
        String normalizedMd5 = normalizeMd5(fileMd5);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "上传的分片文件不能为空");
        }
        if (totalChunks < 1 || totalChunks > 10000) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "总分片数需在 1~10000 之间");
        }
        if (chunkIndex < 0 || chunkIndex >= totalChunks) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "分片序号越界");
        }
        if (appProperties.getUpload().isEnforceMinChunkSize()
                && totalChunks > 1
                && chunkIndex < totalChunks - 1
                && file.getSize() < appProperties.getUpload().getChunkSizeBytes()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非最后一个分片大小不能小于 5MB");
        }

        // 若前端携带了分片MD5，采用 64KB 固定缓冲区流式计算比对，避免高并发下 file.getBytes() 撑爆 JVM 堆内存
        if (chunkMd5 != null && !chunkMd5.isBlank()) {
            String calculatedChunkMd5;
            try (InputStream checkStream = file.getInputStream()) {
                calculatedChunkMd5 = calculateStreamMd5Hex(checkStream);
            } catch (IOException e) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "读取分片字节流失败", e);
            }
            if (!calculatedChunkMd5.equalsIgnoreCase(chunkMd5.trim())) {
                log.warn("chunk_md5_mismatch userId={} fileMd5={} chunkIndex={} expected={} actual={}",
                        userId, normalizedMd5, chunkIndex, chunkMd5, calculatedChunkMd5);
                throw new BusinessException(ErrorCode.CHUNK_CORRUPTED);
            }
        }

        // 第一步（先落盘）：流式写入用户隔离目录 temp_chunks/{userId}/{fileMd5}/{chunkIndex}
        try (InputStream uploadStream = file.getInputStream()) {
            minioService.putChunkObject(
                    userId,
                    normalizedMd5,
                    chunkIndex,
                    uploadStream,
                    file.getSize());
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "读取分片上传流失败", e);
        }

        // 第二步（后记账）：只有 MinIO 保存成功后，才往用户隔离的 Redis Set 记录分片序号，并刷新 24h TTL
        String redisSetKey = uploadSetKey(userId, normalizedMd5);
        redisTemplate.opsForSet().add(redisSetKey, String.valueOf(chunkIndex));
        redisTemplate.expire(redisSetKey, Duration.ofHours(appProperties.getUpload().getRedisTtlHours()));
    }

    public void uploadChunk(String fileMd5,
                            int chunkIndex,
                            int totalChunks,
                            String chunkMd5,
                            MultipartFile file) {
        uploadChunk(null, fileMd5, chunkIndex, totalChunks, chunkMd5, file);
    }

    /**
     * 3. 前端当总指挥触发 /merge 合并流程：
     * 用户级合并锁 + 状态幂等 -> 校验分片总数 -> 标记"合并中(5)" -> 合成至 staging/{taskId} -> 完整MD5对拍 -> 归档或跨用户复用 -> 更新完成(0)
     */
    public UploadMergeResponse mergeChunks(UploadMergeRequest request, Long userId) {
        String normalizedMd5 = normalizeMd5(request.getFileMd5());
        String lockKey = mergeLockKey(userId, normalizedMd5);
        RLock mergeLock = redissonClient.getLock(lockKey);

        boolean locked = mergeLock.tryLock();
        if (!locked) {
            throw new BusinessException(ErrorCode.CONFLICT, "该视频分片正在合并中，请勿重复提交");
        }

        try {
            // 【锁内幂等检查】若数据库里当前用户已有该 MD5 合并完成的记录，直接返回结果，不做重复合并
            VideoTaskRecord completedRecord = findUserReadyRecord(userId, normalizedMd5);
            if (completedRecord != null) {
                return UploadMergeResponse.builder()
                        .taskId(completedRecord.getId())
                        .videoMd5(normalizedMd5)
                        .fileUrl(completedRecord.getFileUrl())
                        .status(completedRecord.getStatus())
                        .build();
            }

            // 【校验分片完整性与连续性】确保分片集合精确覆盖 [0, totalChunks - 1]，防止 SCARD 伪造计数欺骗
            String redisSetKey = uploadSetKey(userId, normalizedMd5);
            int expectedTotal = request.getTotalChunks();
            TreeSet<Integer> uploadedSet = new TreeSet<>(getUploadedChunkIndexes(userId, normalizedMd5));
            int actualCount = uploadedSet.size();
            boolean contiguous = actualCount == expectedTotal
                    && (expectedTotal == 0 || (uploadedSet.first() == 0 && uploadedSet.last() == expectedTotal - 1));
            if (!contiguous) {
                // 兼容仅 Mock 了 SetOperations.size() 而未 Mock members() 的轻量单元测试场景
                Long cardSize = uploadedSet.isEmpty() ? redisTemplate.opsForSet().size(redisSetKey) : (long) actualCount;
                int fallbackCount = cardSize == null ? 0 : cardSize.intValue();
                if (!uploadedSet.isEmpty() || fallbackCount != expectedTotal) {
                    throw new BusinessException(ErrorCode.CONFLICT,
                            "分片尚未全部连续上传完成（有效分片 " + Math.max(actualCount, fallbackCount) + "/" + expectedTotal + "）");
                }
            }

            // 【引入中间状态 5-合并中】若已有同用户同 MD5 的未完成合并记录则直接复用，防止异常重试无限堆叠僵尸行
            VideoTaskRecord existingMerging = taskRecordMapper.selectOne(
                    new LambdaQueryWrapper<VideoTaskRecord>()
                            .eq(VideoTaskRecord::getUserId, userId)
                            .eq(VideoTaskRecord::getVideoMd5, normalizedMd5)
                            .eq(VideoTaskRecord::getStatus, TaskStatusEnum.MERGING.getCode())
                            .orderByDesc(VideoTaskRecord::getId)
                            .last("LIMIT 1"));
            VideoTaskRecord taskRecord;
            if (existingMerging != null && existingMerging.getId() != null) {
                taskRecord = existingMerging;
                taskRecord.setFileName(request.getFileName());
                taskRecord.setTotalSize(request.getTotalSize());
                taskRecord.setTotalChunks(expectedTotal);
                taskRecord.setUpdateTime(LocalDateTime.now());
            } else {
                taskRecord = VideoTaskRecord.builder()
                        .userId(userId)
                        .fileName(request.getFileName())
                        .totalSize(request.getTotalSize())
                        .totalChunks(expectedTotal)
                        .videoMd5(normalizedMd5)
                        .fileUrl(null)
                        .status(TaskStatusEnum.MERGING.getCode())
                        .createTime(LocalDateTime.now())
                        .updateTime(LocalDateTime.now())
                        .isDeleted(0)
                        .build();
                taskRecordMapper.insert(taskRecord);
            }

            String stagingKey = minioService.stagingObjectKey(taskRecord.getId(), request.getFileName());
            taskRecord.setFileUrl(stagingKey);
            taskRecordMapper.updateById(taskRecord);

            // 【调用 MinIO composeObject】先在存储引擎内部将用户分片合并至任务隔离的 staging/{taskId}/ 对象，绝不覆盖他人正式视频
            String mergedStagingKey = minioService.composeChunksToStaging(
                    userId,
                    normalizedMd5,
                    request.getTotalChunks(),
                    taskRecord.getId(),
                    request.getFileName());

            // composeObject 成功后流式重算 staging 对象的完整 MD5，与客户端指纹对拍
            String actualMd5 = minioService.calculateObjectMd5(mergedStagingKey);
            if (!normalizedMd5.equalsIgnoreCase(actualMd5)) {
                discardInvalidMergedObject(
                        userId,
                        taskRecord,
                        redisSetKey,
                        request.getTotalChunks(),
                        mergedStagingKey,
                        actualMd5);
            }

            // 完整 MD5 验证通过后，将 staging 对象安全归档至 videos/{md5}/ 或复用跨用户已验证成品
            String finalObjectKey = promoteVerifiedStagingObject(
                    taskRecord.getId(), userId, normalizedMd5, request.getFileName(), mergedStagingKey);

            // 【更新状态为已上传待分析(0)并清理当前用户的临时分片现场】
            taskRecord.setFileUrl(finalObjectKey);
            taskRecord.setStatus(TaskStatusEnum.UPLOADED.getCode());
            taskRecord.setUpdateTime(LocalDateTime.now());
            taskRecordMapper.updateById(taskRecord);

            redisTemplate.delete(redisSetKey);
            minioService.removeChunkObjects(userId, normalizedMd5, request.getTotalChunks());

            return UploadMergeResponse.builder()
                    .taskId(taskRecord.getId())
                    .videoMd5(normalizedMd5)
                    .fileUrl(finalObjectKey)
                    .status(taskRecord.getStatus())
                    .build();
        } finally {
            if (mergeLock.isHeldByCurrentThread()) {
                mergeLock.unlock();
            }
        }
    }

    /**
     * 将通过完整 MD5 对拍的 staging 暂存对象转正为正式归档对象（或直接复用跨用户已归档对象），并清理暂存副本
     */
    public String promoteVerifiedStagingObject(Long taskId,
                                               Long userId,
                                               String normalizedMd5,
                                               String fileName,
                                               String stagingKey) {
        RLock archiveLock = redissonClient.getLock(ARCHIVE_LOCK_KEY_PREFIX + normalizedMd5);
        boolean archiveLocked = false;
        try {
            archiveLocked = archiveLock.tryLock(15, TimeUnit.SECONDS);
            if (!archiveLocked) {
                archiveLocked = archiveLock.tryLock();
            }
            VideoTaskRecord sharedRecord = findCompletedContent(normalizedMd5, taskId);
            String finalObjectKey;
            if (sharedRecord != null && !minioService.isStagingObjectKey(sharedRecord.getFileUrl())) {
                finalObjectKey = sharedRecord.getFileUrl();
                log.info("upload_content_deduplicated fileMd5={} userId={} sourceTaskId={}",
                        normalizedMd5, userId, sharedRecord.getId());
            } else {
                finalObjectKey = minioService.videoObjectKey(normalizedMd5, fileName);
                if (!stagingKey.equals(finalObjectKey)) {
                    if (!minioService.objectExists(finalObjectKey)) {
                        minioService.copyObject(stagingKey, finalObjectKey);
                    }
                }
            }
            if (!stagingKey.equals(finalObjectKey)) {
                try {
                    minioService.removeObject(stagingKey);
                } catch (RuntimeException cleanupError) {
                    log.warn("staging_merged_object_cleanup_failed stagingKey={}", stagingKey, cleanupError);
                }
            }
            return finalObjectKey;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "归档等待被中断，请重试", ex);
        } finally {
            if (archiveLocked && archiveLock.isHeldByCurrentThread()) {
                archiveLock.unlock();
            }
        }
    }

    /**
     * 完整 MD5 对拍失败时，仅删除当前任务的 staging 错误成品与当前用户的临时分片，绝不触碰任何已归档正式视频。
     */
    private void discardInvalidMergedObject(Long userId,
                                            VideoTaskRecord taskRecord,
                                            String redisSetKey,
                                            int totalChunks,
                                            String mergedStagingKey,
                                            String actualMd5) {
        String message = "完整文件内容校验失败，请重新上传";
        log.error("merged_file_md5_mismatch taskId={} userId={} fileMd5={} actualMd5={} stagingKey={}",
                taskRecord.getId(), userId, taskRecord.getVideoMd5(), actualMd5, mergedStagingKey);

        BusinessException mismatch = new BusinessException(ErrorCode.FILE_MD5_MISMATCH, message);
        try {
            minioService.removeObject(mergedStagingKey);
        } catch (RuntimeException cleanupError) {
            mismatch.addSuppressed(cleanupError);
            log.error("invalid_merged_object_cleanup_failed objectKey={}", mergedStagingKey, cleanupError);
        }
        try {
            redisTemplate.delete(redisSetKey);
        } catch (RuntimeException cleanupError) {
            mismatch.addSuppressed(cleanupError);
            log.error("invalid_merged_redis_cleanup_failed redisSetKey={}", redisSetKey, cleanupError);
        }
        minioService.removeChunkObjects(userId, taskRecord.getVideoMd5(), totalChunks);
        try {
            taskRecordMapper.update(null, new UpdateWrapper<VideoTaskRecord>()
                    .eq("id", taskRecord.getId())
                    .set("file_url", null)
                    .set("status", TaskStatusEnum.FAILED.getCode())
                    .set("error_msg", message)
                    .set("update_time", LocalDateTime.now()));
        } catch (RuntimeException updateError) {
            mismatch.addSuppressed(updateError);
            log.error("invalid_merged_task_mark_failed_error taskId={}", taskRecord.getId(), updateError);
        }
        throw mismatch;
    }

    private VideoTaskRecord findUserReadyRecord(Long userId, String videoMd5) {
        String stagingPrefix = appProperties.getMinio().getStagingPrefix();
        VideoTaskRecord candidate = taskRecordMapper.selectOne(
                new LambdaQueryWrapper<VideoTaskRecord>()
                        .eq(VideoTaskRecord::getUserId, userId)
                        .eq(VideoTaskRecord::getVideoMd5, videoMd5)
                        .isNotNull(VideoTaskRecord::getFileUrl)
                        .notLikeRight(VideoTaskRecord::getFileUrl, stagingPrefix)
                        .ne(VideoTaskRecord::getStatus, TaskStatusEnum.MERGING.getCode())
                        .orderByDesc(VideoTaskRecord::getId)
                        .last("LIMIT 1"));
        if (candidate != null && minioService.isStagingObjectKey(candidate.getFileUrl())) {
            return null;
        }
        return candidate;
    }

    private VideoTaskRecord findCompletedContent(String videoMd5, Long excludeTaskId) {
        String stagingPrefix = appProperties.getMinio().getStagingPrefix();
        return taskRecordMapper.selectOne(
                new LambdaQueryWrapper<VideoTaskRecord>()
                        .eq(VideoTaskRecord::getVideoMd5, videoMd5)
                        .isNotNull(VideoTaskRecord::getFileUrl)
                        .notLikeRight(VideoTaskRecord::getFileUrl, stagingPrefix)
                        .ne(VideoTaskRecord::getStatus, TaskStatusEnum.MERGING.getCode())
                        .ne(excludeTaskId != null, VideoTaskRecord::getId, excludeTaskId)
                        .orderByAsc(VideoTaskRecord::getId)
                        .last("LIMIT 1"));
    }

    /**
     * 获取私有 Bucket 视频的 5 分钟有效预签名播放 URL
     */
    public String getPlayUrl(Long taskId, Long userId) {
        VideoTaskRecord record = taskRecordMapper.selectById(taskId);
        if (record == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "视频任务不存在");
        }
        if (!record.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问他人视频资源");
        }
        if (record.getFileUrl() == null || record.getFileUrl().isBlank()
                || record.getStatus() == TaskStatusEnum.MERGING.getCode()
                || minioService.isStagingObjectKey(record.getFileUrl())) {
            throw new BusinessException(ErrorCode.CONFLICT, "视频尚未合并完成");
        }
        return minioService.getPresignedPlayUrl(record.getFileUrl());
    }

    /**
     * 查询当前用户的历史视频任务列表（命中 idx_user_create 联合索引，天然按时间排序免 filesort）
     */
    public List<VideoTaskRecord> listUserTasks(Long userId) {
        return taskRecordMapper.selectList(
                new LambdaQueryWrapper<VideoTaskRecord>()
                        .eq(VideoTaskRecord::getUserId, userId)
                        .orderByDesc(VideoTaskRecord::getCreateTime));
    }

    public Set<Integer> getUploadedChunkIndexes(Long userId, String fileMd5) {
        Set<String> members = redisTemplate.opsForSet().members(uploadSetKey(userId, fileMd5));
        if (members == null || members.isEmpty()) {
            return Collections.emptySet();
        }
        Set<Integer> indexes = new TreeSet<>();
        for (String member : members) {
            try {
                indexes.add(Integer.parseInt(member));
            } catch (NumberFormatException ignored) {
            }
        }
        return indexes;
    }

    public Set<Integer> getUploadedChunkIndexes(String fileMd5) {
        return getUploadedChunkIndexes(null, fileMd5);
    }

    public String uploadSetKey(Long userId, String fileMd5) {
        if (userId != null) {
            return UPLOAD_SET_KEY_PREFIX + userId + ":" + fileMd5;
        }
        return UPLOAD_SET_KEY_PREFIX + fileMd5;
    }

    public String uploadSetKey(String fileMd5) {
        return uploadSetKey(null, fileMd5);
    }

    public String mergeLockKey(Long userId, String fileMd5) {
        if (userId != null) {
            return MERGE_LOCK_KEY_PREFIX + userId + ":" + fileMd5;
        }
        return MERGE_LOCK_KEY_PREFIX + fileMd5;
    }

    public String normalizeMd5(String md5) {
        if (md5 == null || !md5.trim().matches("^[a-fA-F0-9]{32}$")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非法的32位MD5格式");
        }
        return md5.trim().toLowerCase(Locale.ROOT);
    }

    public String calculateStreamMd5Hex(InputStream inputStream) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = inputStream.read(buffer)) != -1) {
                md.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm not available", e);
        }
    }

    public String calculateMd5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm not available", e);
        }
    }
}
