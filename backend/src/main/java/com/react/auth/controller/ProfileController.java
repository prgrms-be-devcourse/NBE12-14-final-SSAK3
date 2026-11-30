package com.react.auth.controller;

import com.react.auth.dto.MeResponse;
import com.react.auth.security.HostPrincipal;
import com.react.auth.service.AvatarThumbnail;
import com.react.auth.service.ProfileService;
import com.react.global.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;

@RestController
@RequestMapping("/api/v1/auth/me")
@RequiredArgsConstructor
public class ProfileController {
    private final ProfileService profiles;

    public record NameRequest(@NotBlank @Size(max = 100) String name) {}

    @GetMapping
    public ApiResponse<MeResponse> me(Authentication authentication) {
        return ApiResponse.of(profiles.me(HostPrincipal.requireUserId(authentication)));
    }

    @PatchMapping
    public ApiResponse<MeResponse> rename(Authentication authentication, @Valid @RequestBody NameRequest request) {
        return ApiResponse.of(profiles.rename(HostPrincipal.requireUserId(authentication), request.name()));
    }

    @GetMapping(value = "/avatar", produces = MediaType.IMAGE_JPEG_VALUE)
    public ResponseEntity<byte[]> avatar(Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .contentType(MediaType.IMAGE_JPEG).body(profiles.avatar(HostPrincipal.requireUserId(authentication)));
    }

    @PutMapping(value = "/avatar", consumes = {MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE})
    public ResponseEntity<Void> upload(Authentication authentication, HttpServletRequest request) throws IOException {
        long userId = HostPrincipal.requireUserId(authentication);
        byte[] image = AvatarThumbnail.from(request.getInputStream(), MediaType.parseMediaType(request.getContentType()));
        profiles.replaceAvatar(userId, image);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/avatar")
    public ResponseEntity<Void> remove(Authentication authentication) {
        profiles.removeAvatar(HostPrincipal.requireUserId(authentication));
        return ResponseEntity.noContent().build();
    }
}
