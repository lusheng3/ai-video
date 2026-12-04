package com.dovideo.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class UploadMergeRequest {

    @NotBlank(message = "文件MD5不能为空")
    @Pattern(regexp = "^[a-fA-F0-9]{32}$", message = "文件MD5必须为32位十六进制字符串")
    private String fileMd5;

    @NotBlank(message = "文件名不能为空")
    @Size(max = 200, message = "文件名长度不能超过200个字符")
    private String fileName;

    @NotNull(message = "文件总大小不能为空")
    @Min(value = 1, message = "文件大小必须大于0")
    private Long totalSize;

    @NotNull(message = "总分片数不能为空")
    @Min(value = 1, message = "总分片数必须大于等于1")
    @Max(value = 10000, message = "总分片数不能超过10000")
    private Integer totalChunks;
}
