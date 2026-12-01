package com.react.room.dto;

/** 두 시각은 밀리초 Unix 시각이다. 활성 신호가 없으면 expiresAt은 null이다. */
public record MyConfusionSignal(Long expiresAt, long serverTime) {
}
