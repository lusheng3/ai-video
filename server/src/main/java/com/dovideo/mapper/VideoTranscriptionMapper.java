package com.dovideo.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dovideo.entity.VideoTranscription;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface VideoTranscriptionMapper extends BaseMapper<VideoTranscription> {

    /**
     * 当唯一索引 uk_transcription_md5 被已逻辑删除(is_deleted=1)的历史行占用时，原子复活并刷新内容，防止产生空壳成功任务
     */
    @Update("UPDATE video_transcription SET task_id = #{taskId}, transcription_content = #{content}, "
            + "word_count = #{wordCount}, is_deleted = 0, update_time = NOW(3) WHERE video_md5 = #{videoMd5}")
    int reviveByVideoMd5(@Param("taskId") Long taskId,
                         @Param("videoMd5") String videoMd5,
                         @Param("content") String content,
                         @Param("wordCount") int wordCount);
}
