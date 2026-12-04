package com.dovideo.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class AuthRequest {

    @NotBlank(message = "用户名不能为空")
    @Size(min = 3, max = 32, message = "用户名长度需在3~32个字符之间")
    @Pattern(regexp = "^\\S{3,32}$", message = "用户名不能包含空白字符且长度需为3~32位")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需在6~64个字符之间")
    private String password;

    @Size(max = 64, message = "昵称长度不能超过64个字符")
    private String nickname;

    /** 兼容旧客户端字段；服务端注册时始终忽略，新用户固定为免费用户。 */
    private Integer accountType;
}
