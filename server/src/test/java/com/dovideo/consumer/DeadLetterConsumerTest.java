package com.dovideo.consumer;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.dovideo.dto.AnalysisTaskMessage;
import com.dovideo.entity.VideoTaskRecord;
import com.dovideo.enums.TaskStatusEnum;
import com.dovideo.mapper.VideoTaskRecordMapper;
import com.dovideo.service.AnalysisStateService;
import com.dovideo.service.TaskEventService;
import com.dovideo.util.AnalysisTaskKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DeadLetterConsumerTest {

    @Mock private VideoTaskRecordMapper taskRecordMapper;
    @Mock private TaskEventService taskEventService;
    @Mock private AnalysisStateService stateService;

    @Test
    void shouldMarkTaskFailedAndWriteRedisFailureReasonViaCas() {
        String goalDigest = AnalysisTaskKeys.goalDigest("总结重点");
        VideoTaskRecord task = VideoTaskRecord.builder()
                .id(9L)
                .videoMd5("abc")
                .goalDigest(goalDigest)
                .status(TaskStatusEnum.PROCESSING.getCode())
                .build();
        when(taskRecordMapper.selectById(9L)).thenReturn(task);
        when(taskRecordMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        new DeadLetterConsumer(taskRecordMapper, taskEventService, stateService).onMessage(
                AnalysisTaskMessage.builder()
                        .taskId(9L)
                        .videoMd5("abc")
                        .userGoal("总结重点")
                        .goalDigest(goalDigest)
                        .ownerToken(goalDigest + ":tok1")
                        .build());

        verify(taskRecordMapper).update(isNull(), any(UpdateWrapper.class));
        verify(stateService).markFailed(eq(9L), eq(goalDigest), contains("死信"));
        verify(stateService).releaseActiveIfOwned(eq(9L), eq(goalDigest + ":tok1"));
    }

    @Test
    void shouldIgnoreLateDeadLetterWhenTaskAlreadySucceeded() {
        VideoTaskRecord succeeded = VideoTaskRecord.builder()
                .id(9L)
                .videoMd5("abc")
                .status(TaskStatusEnum.SUCCESS.getCode())
                .build();
        when(taskRecordMapper.selectById(9L)).thenReturn(succeeded);

        new DeadLetterConsumer(taskRecordMapper, taskEventService, stateService).onMessage(
                AnalysisTaskMessage.builder().taskId(9L).videoMd5("abc").userGoal("总结重点").build());

        verify(taskRecordMapper, never()).update(any(), any());
        verify(stateService, never()).markFailed(any(), anyString(), anyString());
    }

    @Test
    void shouldIgnoreStaleDeadLetterWhenUserAlreadySwitchedGoal() {
        String oldGoalDigest = AnalysisTaskKeys.goalDigest("旧目标");
        String newGoalDigest = AnalysisTaskKeys.goalDigest("新目标");
        VideoTaskRecord switched = VideoTaskRecord.builder()
                .id(9L)
                .videoMd5("abc")
                .goalDigest(newGoalDigest)
                .status(TaskStatusEnum.PROCESSING.getCode())
                .build();
        when(taskRecordMapper.selectById(9L)).thenReturn(switched);

        new DeadLetterConsumer(taskRecordMapper, taskEventService, stateService).onMessage(
                AnalysisTaskMessage.builder()
                        .taskId(9L)
                        .videoMd5("abc")
                        .userGoal("旧目标")
                        .goalDigest(oldGoalDigest)
                        .build());

        verify(taskRecordMapper, never()).update(any(), any());
        verify(stateService, never()).releaseActiveIfOwned(any(), anyString());
        verify(stateService, never()).releaseActive(any());
    }
}
