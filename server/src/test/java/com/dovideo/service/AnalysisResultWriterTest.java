package com.dovideo.service;

import com.dovideo.client.dto.SummaryResult;
import com.dovideo.entity.AiSummaryResult;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.entity.VideoTranscription;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.mapper.AiSummaryResultMapper;
import com.dovideo.mapper.VideoTaskRecordMapper;
import com.dovideo.mapper.VideoTranscriptionMapper;
import com.dovideo.util.AnalysisTaskKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AnalysisResultWriterTest {

    @Mock private VideoTranscriptionMapper transcriptionMapper;
    @Mock private AiSummaryResultMapper summaryMapper;
    @Mock private VideoTaskRecordMapper taskRecordMapper;
    @Mock private AnalysisStateService stateService;

    private AnalysisResultWriter writer;

    @BeforeEach
    void setUp() {
        writer = new AnalysisResultWriter(transcriptionMapper, summaryMapper, taskRecordMapper, stateService);
    }

    @Test
    void shouldReviveSoftDeletedRowsWhenUniqueIndexBlocksFreshInsert() {
        String md5 = "d41d8cd98f00b204e9800998ecf8427e";
        String goal = "提炼核心考点";
        String goalDigest = AnalysisTaskKeys.goalDigest(goal);
        VideoTaskRecord task = VideoTaskRecord.builder()
                .id(99L)
                .videoMd5(md5)
                .userGoal(goal)
                .goalDigest(goalDigest)
                .status(TaskStatusEnum.PROCESSING.getCode())
                .build();

        // 活跃查询因 @TableLogic(is_deleted=0) 返回 null，但物理唯一键被历史软删行占用抛出 DuplicateKeyException
        when(transcriptionMapper.selectOne(any())).thenReturn(null);
        doThrow(new DuplicateKeyException("uk_transcription_video_md5"))
                .when(transcriptionMapper).insert(any(VideoTranscription.class));
        when(transcriptionMapper.reviveByVideoMd5(eq(99L), eq(md5), eq("复活逐字稿"), eq(5))).thenReturn(1);

        when(summaryMapper.selectOne(any())).thenReturn(null);
        doThrow(new DuplicateKeyException("uk_summary_video_goal"))
                .when(summaryMapper).insert(any(AiSummaryResult.class));
        when(summaryMapper.reviveByVideoAndGoal(eq(99L), eq(md5), eq(goalDigest), anyString(), anyInt()))
                .thenReturn(1);

        when(taskRecordMapper.update(isNull(), any())).thenReturn(1);

        SummaryResult summary = SummaryResult.builder().summary("复活总结").tokenCost(320).build();
        writer.persist(task, "复活逐字稿", summary);

        assertEquals(TaskStatusEnum.SUCCESS.getCode(), task.getStatus());
        verify(transcriptionMapper).reviveByVideoMd5(99L, md5, "复活逐字稿", 5);
        verify(summaryMapper).reviveByVideoAndGoal(eq(99L), eq(md5), eq(goalDigest), anyString(), eq(320));
    }
}
