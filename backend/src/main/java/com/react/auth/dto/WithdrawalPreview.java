package com.react.auth.dto;

public record WithdrawalPreview(int readyCount, int liveCount, int endedCount, int reportCount,
                                Long liveRoomId, String liveRoomTitle, String confirmationToken,
                                String socialProvider, boolean socialReauthenticated) {}
