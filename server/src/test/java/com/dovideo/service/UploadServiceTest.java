package com.dovideo.service;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UploadServiceTest {

    private static final String SAMPLE_MD5 = "d41d8cd98f00b204e9800998ecf8427e";
    private static final Long USER_ID = 1001L;

    @Mock
    private VideoTaskRecordMapper taskRecordMapper;
    @Mock
    private MinioService minioService;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private SetOperations<String, String> setOperations;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RLock mergeLock;
    @Mock
    private RLock archiveLock;

    private AppProperties appProperties;
    private UploadService uploadService;
    private UploadReconciliationJob reconciliationJob;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        uploadService = new UploadService(
                taskRecordMapper, minioService, redisTemplate, redissonClient, appProperties);
        reconciliationJob = new UploadReconciliationJob(
                taskRecordMapper, minioService, redisTemplate, uploadService, null);
    }

    @Test
    void shouldReturnDeduplicatedTrueWhenSameUserVideoAlreadyArchivedEvenIfAnalysisFailed() {
        VideoTaskRecord existing = VideoTaskRecord.builder()
                .id(88L)
                .userId(USER_ID)
                .videoMd5(SAMPLE_MD5)
                .fileName("java-course.mp4")
                .fileUrl("videos/" + SAMPLE_MD5 + "/java-course.mp4")
                .status(TaskStatusEnum.FAILED.getCode())
                .build();
        when(taskRecordMapper.selectOne(any())).thenReturn(existing);
        when(minioService.isStagingObjectKey(existing.getFileUrl())).thenReturn(false);

        UploadCheckResponse resp = uploadService.checkUpload(
                SAMPLE_MD5, "java-course.mp4", 10485760L, 2, USER_ID);

        assertTrue(resp.isDeduplicated());
        assertEquals(88L, resp.getTaskId());
        assertEquals("videos/" + SAMPLE_MD5 + "/java-course.mp4", resp.getFileUrl());
    }

    @Test
    void shouldReturnUserIsolatedUploadedChunkSetFromRedisForBreakpointResume() {
        when(taskRecordMapper.selectOne(any())).thenReturn(null);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members("upload:task:" + USER_ID + ":" + SAMPLE_MD5))
                .thenReturn(Set.of("0", "1", "4"));

        UploadCheckResponse resp = uploadService.checkUpload(
                SAMPLE_MD5, "java-course.mp4", 52428800L, 10, USER_ID);

        assertFalse(resp.isDeduplicated());
        assertEquals(Set.of(0, 1, 4), resp.getUploadedChunks());
    }

    @Test
    void shouldRejectCorruptedChunkWithoutWritingToMinio() {
        byte[] content = "hello-chunk-0".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile chunkFile = new MockMultipartFile("file", "chunk0", "application/octet-stream", content);

        BusinessException ex = assertThrows(BusinessException.class, () ->
                uploadService.uploadChunk(USER_ID, SAMPLE_MD5, 0, 3, "0".repeat(32), chunkFile));

        assertEquals(ErrorCode.CHUNK_CORRUPTED, ex.getErrorCode());
        verify(minioService, never()).putChunkObject(any(), any(), anyInt(), any(), anyLong());
    }

    @Test
    void shouldStreamToUserIsolatedMinioPathFirstThenRecordChunkIndexInRedisSet() {
        byte[] content = "valid-chunk-data".getBytes(StandardCharsets.UTF_8);
        String validChunkMd5 = uploadService.calculateMd5Hex(content);
        MockMultipartFile chunkFile = new MockMultipartFile("file", "chunk1", "application/octet-stream", content);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);

        uploadService.uploadChunk(USER_ID, SAMPLE_MD5, 1, 5, validChunkMd5, chunkFile);

        InOrder inOrder = inOrder(minioService, setOperations, redisTemplate);
        inOrder.verify(minioService).putChunkObject(
                eq(USER_ID), eq(SAMPLE_MD5), eq(1), any(), eq((long) content.length));
        inOrder.verify(setOperations).add("upload:task:" + USER_ID + ":" + SAMPLE_MD5, "1");
        inOrder.verify(redisTemplate).expire("upload:task:" + USER_ID + ":" + SAMPLE_MD5, Duration.ofHours(24));
    }

    @Test
    void shouldComposeIntoStagingVerifyMd5PromoteToCanonicalAndCleanupStaging() throws Exception {
        String stagingKey = "staging/500/lecture.mp4";
        String canonicalKey = "videos/" + SAMPLE_MD5 + "/lecture.mp4";
        when(redissonClient.getLock("dovideo:merge:" + USER_ID + ":" + SAMPLE_MD5)).thenReturn(mergeLock);
        when(mergeLock.tryLock()).thenReturn(true);
        when(mergeLock.isHeldByCurrentThread()).thenReturn(true);
        when(redissonClient.getLock("dovideo:archive:" + SAMPLE_MD5)).thenReturn(archiveLock);
        when(archiveLock.tryLock(anyLong(), any())).thenReturn(true);
        when(archiveLock.isHeldByCurrentThread()).thenReturn(true);
        when(taskRecordMapper.selectOne(any())).thenReturn(null);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members("upload:task:" + USER_ID + ":" + SAMPLE_MD5))
                .thenReturn(Set.of("0", "1", "2"));
        when(minioService.stagingObjectKey(500L, "lecture.mp4")).thenReturn(stagingKey);
        when(minioService.composeChunksToStaging(USER_ID, SAMPLE_MD5, 3, 500L, "lecture.mp4"))
                .thenReturn(stagingKey);
        when(minioService.calculateObjectMd5(stagingKey)).thenReturn(SAMPLE_MD5);
        when(minioService.videoObjectKey(SAMPLE_MD5, "lecture.mp4")).thenReturn(canonicalKey);
        when(minioService.objectExists(canonicalKey)).thenReturn(false);
        doAnswer(inv -> {
            VideoTaskRecord r = inv.getArgument(0);
            r.setId(500L);
            return 1;
        }).when(taskRecordMapper).insert(any(VideoTaskRecord.class));

        UploadMergeRequest req = new UploadMergeRequest();
        req.setFileMd5(SAMPLE_MD5);
        req.setFileName("lecture.mp4");
        req.setTotalSize(15728640L);
        req.setTotalChunks(3);

        UploadMergeResponse resp = uploadService.mergeChunks(req, USER_ID);

        assertEquals(500L, resp.getTaskId());
        assertEquals(canonicalKey, resp.getFileUrl());
        assertEquals(TaskStatusEnum.UPLOADED.getCode(), resp.getStatus());
        verify(minioService).copyObject(stagingKey, canonicalKey);
        verify(minioService).removeObject(stagingKey);
        verify(redisTemplate).delete("upload:task:" + USER_ID + ":" + SAMPLE_MD5);
        verify(minioService).removeChunkObjects(USER_ID, SAMPLE_MD5, 3);
        verify(mergeLock).unlock();
    }

    @Test
    void shouldOnlyDeleteStagingObjectWhenMd5MismatchesNeverTouchingCanonicalVideo() {
        String stagingKey = "staging/501/lecture.mp4";
        String existingCanonicalKey = "videos/" + SAMPLE_MD5 + "/lecture.mp4";
        when(redissonClient.getLock("dovideo:merge:" + USER_ID + ":" + SAMPLE_MD5)).thenReturn(mergeLock);
        when(mergeLock.tryLock()).thenReturn(true);
        when(mergeLock.isHeldByCurrentThread()).thenReturn(true);
        when(taskRecordMapper.selectOne(any())).thenReturn(null);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.size("upload:task:" + USER_ID + ":" + SAMPLE_MD5)).thenReturn(3L);
        when(minioService.stagingObjectKey(501L, "lecture.mp4")).thenReturn(stagingKey);
        when(minioService.composeChunksToStaging(USER_ID, SAMPLE_MD5, 3, 501L, "lecture.mp4"))
                .thenReturn(stagingKey);
        when(minioService.calculateObjectMd5(stagingKey)).thenReturn("0".repeat(32));
        doAnswer(inv -> {
            VideoTaskRecord record = inv.getArgument(0);
            record.setId(501L);
            return 1;
        }).when(taskRecordMapper).insert(any(VideoTaskRecord.class));

        UploadMergeRequest request = new UploadMergeRequest();
        request.setFileMd5(SAMPLE_MD5);
        request.setFileName("lecture.mp4");
        request.setTotalSize(15728640L);
        request.setTotalChunks(3);

        BusinessException error = assertThrows(
                BusinessException.class, () -> uploadService.mergeChunks(request, USER_ID));

        assertEquals(ErrorCode.FILE_MD5_MISMATCH, error.getErrorCode());
        verify(minioService).removeObject(stagingKey);
        verify(minioService, never()).removeObject(existingCanonicalKey);
        verify(redisTemplate).delete("upload:task:" + USER_ID + ":" + SAMPLE_MD5);
        verify(minioService).removeChunkObjects(USER_ID, SAMPLE_MD5, 3);
        verify(taskRecordMapper).update(isNull(), any(UpdateWrapper.class));
        verify(mergeLock).unlock();
    }

    @Test
    void shouldReuseCompletedObjectAcrossUsersOnlyAfterFullMd5Validation() throws Exception {
        String stagingKey = "staging/502/lecture.mp4";
        String sharedKey = "videos/" + SAMPLE_MD5 + "/existing.mp4";
        VideoTaskRecord shared = VideoTaskRecord.builder()
                .id(77L)
                .userId(2002L)
                .videoMd5(SAMPLE_MD5)
                .fileUrl(sharedKey)
                .status(TaskStatusEnum.UPLOADED.getCode())
                .build();
        when(redissonClient.getLock("dovideo:merge:" + USER_ID + ":" + SAMPLE_MD5)).thenReturn(mergeLock);
        when(mergeLock.tryLock()).thenReturn(true);
        when(mergeLock.isHeldByCurrentThread()).thenReturn(true);
        when(redissonClient.getLock("dovideo:archive:" + SAMPLE_MD5)).thenReturn(archiveLock);
        when(archiveLock.tryLock(anyLong(), any())).thenReturn(true);
        when(archiveLock.isHeldByCurrentThread()).thenReturn(true);
        when(taskRecordMapper.selectOne(any())).thenReturn(null, null, shared);
        when(minioService.isStagingObjectKey(sharedKey)).thenReturn(false);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members("upload:task:" + USER_ID + ":" + SAMPLE_MD5))
                .thenReturn(Set.of("0", "1", "2"));
        when(minioService.stagingObjectKey(502L, "lecture.mp4")).thenReturn(stagingKey);
        when(minioService.composeChunksToStaging(USER_ID, SAMPLE_MD5, 3, 502L, "lecture.mp4"))
                .thenReturn(stagingKey);
        when(minioService.calculateObjectMd5(stagingKey)).thenReturn(SAMPLE_MD5);
        doAnswer(inv -> {
            VideoTaskRecord record = inv.getArgument(0);
            record.setId(502L);
            return 1;
        }).when(taskRecordMapper).insert(any(VideoTaskRecord.class));

        UploadMergeRequest request = new UploadMergeRequest();
        request.setFileMd5(SAMPLE_MD5);
        request.setFileName("lecture.mp4");
        request.setTotalSize(15728640L);
        request.setTotalChunks(3);

        UploadMergeResponse response = uploadService.mergeChunks(request, USER_ID);

        assertEquals(sharedKey, response.getFileUrl());
        verify(minioService, never()).copyObject(any(), any());
        verify(minioService).removeObject(stagingKey);
    }

    @Test
    void shouldRejectMergeWhenUploadedChunksAreNonContiguousEvenIfCountMatches() {
        when(redissonClient.getLock("dovideo:merge:" + USER_ID + ":" + SAMPLE_MD5)).thenReturn(mergeLock);
        when(mergeLock.tryLock()).thenReturn(true);
        when(mergeLock.isHeldByCurrentThread()).thenReturn(true);
        when(taskRecordMapper.selectOne(any())).thenReturn(null);
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        // 数量虽为 3，但序号为 {0, 2, 5} 而非连续的 {0, 1, 2}
        when(setOperations.members("upload:task:" + USER_ID + ":" + SAMPLE_MD5))
                .thenReturn(Set.of("0", "2", "5"));

        UploadMergeRequest request = new UploadMergeRequest();
        request.setFileMd5(SAMPLE_MD5);
        request.setFileName("lecture.mp4");
        request.setTotalSize(15728640L);
        request.setTotalChunks(3);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> uploadService.mergeChunks(request, USER_ID));

        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        verify(taskRecordMapper, never()).insert(any(VideoTaskRecord.class));
        verify(mergeLock).unlock();
    }

    @Test
    void shouldReconcileStuckMergingTaskByPromotingStagingObjectWhenMd5Matches() throws Exception {
        String stagingKey = "staging/600/lecture.mp4";
        String canonicalKey = "videos/" + SAMPLE_MD5 + "/lecture.mp4";
        VideoTaskRecord stuck = VideoTaskRecord.builder()
                .id(600L)
                .userId(USER_ID)
                .fileName("lecture.mp4")
                .videoMd5(SAMPLE_MD5)
                .totalChunks(3)
                .fileUrl(stagingKey)
                .status(TaskStatusEnum.MERGING.getCode())
                .build();
        when(taskRecordMapper.selectList(any())).thenReturn(List.of(stuck));
        when(minioService.objectExists(stagingKey)).thenReturn(true);
        when(minioService.calculateObjectMd5(stagingKey)).thenReturn(SAMPLE_MD5);
        when(minioService.isStagingObjectKey(stagingKey)).thenReturn(true);
        when(redissonClient.getLock("dovideo:archive:" + SAMPLE_MD5)).thenReturn(archiveLock);
        when(archiveLock.tryLock(anyLong(), any())).thenReturn(true);
        when(archiveLock.isHeldByCurrentThread()).thenReturn(true);
        when(taskRecordMapper.selectOne(any())).thenReturn(null);
        when(minioService.videoObjectKey(SAMPLE_MD5, "lecture.mp4")).thenReturn(canonicalKey);
        when(minioService.objectExists(canonicalKey)).thenReturn(false);
        when(taskRecordMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        int repaired = reconciliationJob.reconcileStuckMergingTasks();

        assertEquals(1, repaired);
        verify(minioService).copyObject(stagingKey, canonicalKey);
        verify(minioService).removeObject(stagingKey);
        verify(taskRecordMapper).update(isNull(), any(UpdateWrapper.class));
        verify(minioService).removeChunkObjects(USER_ID, SAMPLE_MD5, 3);
    }

    @Test
    void shouldReconcileStuckMergingTaskByDiscardingStagingObjectWithMismatchedMd5() {
        String stagingKey = "staging/601/lecture.mp4";
        VideoTaskRecord stuck = VideoTaskRecord.builder()
                .id(601L)
                .userId(USER_ID)
                .videoMd5(SAMPLE_MD5)
                .totalChunks(3)
                .fileUrl(stagingKey)
                .status(TaskStatusEnum.MERGING.getCode())
                .build();
        when(taskRecordMapper.selectList(any())).thenReturn(List.of(stuck));
        when(minioService.objectExists(stagingKey)).thenReturn(true);
        when(minioService.calculateObjectMd5(stagingKey)).thenReturn("0".repeat(32));
        when(taskRecordMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        int repaired = reconciliationJob.reconcileStuckMergingTasks();

        assertEquals(1, repaired);
        verify(minioService).removeObject(stagingKey);
        verify(redisTemplate).delete("upload:task:" + USER_ID + ":" + SAMPLE_MD5);
        verify(minioService).removeChunkObjects(USER_ID, SAMPLE_MD5, 3);
        verify(taskRecordMapper).update(isNull(), any(UpdateWrapper.class));
    }

    @Test
    void shouldSkipReconcilingTaskWhenUserMergeLockIsCurrentlyHeldByForegroundMerge() {
        RLock jobLock = org.mockito.Mockito.mock(RLock.class);
        when(redissonClient.getLock(UploadReconciliationJob.JOB_LOCK_KEY)).thenReturn(jobLock);
        when(jobLock.tryLock()).thenReturn(true);
        when(jobLock.isHeldByCurrentThread()).thenReturn(true);

        VideoTaskRecord activeMerging = VideoTaskRecord.builder()
                .id(602L)
                .userId(USER_ID)
                .videoMd5(SAMPLE_MD5)
                .fileUrl("staging/602/lecture.mp4")
                .status(TaskStatusEnum.MERGING.getCode())
                .build();
        when(taskRecordMapper.selectList(any())).thenReturn(List.of(activeMerging));
        when(redissonClient.getLock("dovideo:merge:" + USER_ID + ":" + SAMPLE_MD5)).thenReturn(mergeLock);
        when(mergeLock.tryLock()).thenReturn(false);

        UploadReconciliationJob jobWithLocks = new UploadReconciliationJob(
                taskRecordMapper, minioService, redisTemplate, uploadService, redissonClient);

        assertEquals(0, jobWithLocks.reconcileStuckMergingTasks());
        verify(minioService, never()).objectExists(any());
        verify(taskRecordMapper, never()).update(any(), any());
        verify(jobLock).unlock();
    }
}
