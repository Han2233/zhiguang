package com.tongji.user.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 注解说明：
 * @Data - 自动生成 getter/setter、toString、equals、hashCode 等方法；
 * @Builder - 提供 builder 模式以便更灵活地构建对象；
 * @NoArgsConstructor - 生成无参构造函数；
 * @AllArgsConstructor - 生成包含所有字段的全参构造函数。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class User {
    private Long id;
    private String phone;
    private String email;
    private String passwordHash;
    private String nickname;
    private String avatar;
    private String bio;
    private String zgId;
    private String gender;
    private LocalDate birthday;
    private String school;
    private String tagsJson;
    private Instant createdAt;
    private Instant updatedAt;
}
