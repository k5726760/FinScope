package com.soloproject.backend.auth.dto;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;

import com.soloproject.backend.global.config.TimeConfig;
import com.soloproject.backend.user.User;

/** 회원가입·내 정보 응답 (API §2.4). 일시는 KST 오프셋, 초 단위. */
public record UserResponse(Long userId, String email, OffsetDateTime createdAt) {

    public static UserResponse from(User user) {
        return new UserResponse(user.getId(), user.getEmail(),
                user.getCreatedAt().truncatedTo(ChronoUnit.SECONDS).atZone(TimeConfig.BUSINESS_ZONE).toOffsetDateTime());
    }
}
