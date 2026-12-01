package com.react.room.controller;

import com.react.global.response.ApiResponse;
import com.react.room.dto.ConfusionSignalCount;
import com.react.room.dto.MyConfusionSignal;
import com.react.room.service.ConfusionSignalService;
import com.react.room.service.ParticipantSessionResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/confusion-signals")
@RequiredArgsConstructor
public class ConfusionSignalController {
    private final ConfusionSignalService signals;
    private final ParticipantSessionResolver participants;

    @PostMapping("/me")
    public ApiResponse<MyConfusionSignal> submit(@PathVariable long roomId, HttpServletRequest request) {
        return ApiResponse.of(signals.submit(roomId, participants.requireParticipantId(request, roomId)));
    }

    @GetMapping("/me")
    public ApiResponse<MyConfusionSignal> mine(@PathVariable long roomId, HttpServletRequest request) {
        return ApiResponse.of(signals.mine(roomId, participants.requireParticipantId(request, roomId)));
    }

    @GetMapping
    public ApiResponse<ConfusionSignalCount> count(@PathVariable long roomId, Authentication authentication) {
        return ApiResponse.of(signals.snapshot(roomId, authentication));
    }
}
