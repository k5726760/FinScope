package com.soloproject.backend.profile;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.soloproject.backend.global.db.DeadlockRetry;
import com.soloproject.backend.global.security.CurrentUser;
import com.soloproject.backend.global.web.EntityTags;
import com.soloproject.backend.profile.dto.ProfileRequest;
import com.soloproject.backend.profile.dto.ProfileResponse;

import jakarta.validation.Valid;

/** 재무 프로필 (API §3). 사용자 ID는 JWT sub에서만 얻는다. */
@RestController
public class ProfileController {

    private final ProfileService service;
    private final DeadlockRetry deadlockRetry;

    public ProfileController(ProfileService service, DeadlockRetry deadlockRetry) {
        this.service = service;
        this.deadlockRetry = deadlockRetry;
    }

    @GetMapping("/api/v1/me/financial-profile")
    public ResponseEntity<ProfileResponse> get(@AuthenticationPrincipal Jwt jwt) {
        ProfileService.Result r = service.get(CurrentUser.id(jwt));
        return ResponseEntity.ok().header(HttpHeaders.ETAG, EntityTags.format(r.version())).body(r.body());
    }

    @PutMapping("/api/v1/me/financial-profile")
    public ResponseEntity<ProfileResponse> put(@AuthenticationPrincipal Jwt jwt,
                                               @RequestHeader(value = EntityTags.IF_MATCH, required = false) String ifMatch,
                                               @Valid @RequestBody ProfileRequest request) {
        Long version = ifMatch == null || ifMatch.isBlank() ? null : EntityTags.parse(ifMatch);
        long userId = CurrentUser.id(jwt);
        ProfileService.Result r = deadlockRetry.run("profile.put", () -> service.put(userId, request, version));
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.ETAG, EntityTags.format(r.version()))
                .body(r.body());
    }
}
