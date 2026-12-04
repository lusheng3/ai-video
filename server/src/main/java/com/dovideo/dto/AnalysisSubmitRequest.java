package com.dovideo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class AnalysisSubmitRequest {

    @NotNull(message = "任务ID不能为空")
    private Long taskId;

    @NotBlank(message = "分析目标不能为空")
    @Size(max = 500, message = "分析目标不能超过500个字符")
    private String userGoal;
}
