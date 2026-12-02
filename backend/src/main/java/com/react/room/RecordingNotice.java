package com.react.room;

import com.react.global.exception.BusinessException;
import com.react.global.exception.ErrorCode;

public final class RecordingNotice {
    public static final String CURRENT_VERSION = "2026-12-02";

    private RecordingNotice() {}

    public static void requireCurrent(String version) {
        if (!CURRENT_VERSION.equals(version)) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
    }
}
