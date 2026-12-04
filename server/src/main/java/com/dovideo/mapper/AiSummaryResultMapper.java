package com.dovideo.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dovideo.entity.AiSummaryResult;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AiSummaryResultMapper extends BaseMapper<AiSummaryResult> {

    /**
     * 当唯一索引 uk_summary_video_goal 被已逻辑删除(is_deleted=1)的历史行占用时，原子复活并更新结构化结果
     */
    @Update("UPDATE ai_summary_result SET task_id = #{taskId}, structured_data = #{structuredData}, "
            + "token_cost = #{tokenCost}, is_deleted = 0, update_time = NOW(3) "
            + "WHERE video_md5 = #{videoMd5} AND goal_digest = #{goalDigest}")
    int reviveByVideoAndGoal(@Param("taskId") Long taskId,
                             @Param("videoMd5") String videoMd5,
                             @Param("goalDigest") String goalDigest,
                             @Param("structuredData") String structuredData,
                             @Param("tokenCost") int tokenCost);
}
