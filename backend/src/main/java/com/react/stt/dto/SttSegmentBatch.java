package com.react.stt.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class SttSegmentBatch {
    private SttSegmentBatch() {}

    public record Request(@NotNull UUID startKey,
                          @NotNull @Size(min = 1, max = 5) List<@NotNull @Valid Item> segments) {}

    public record Item(@NotBlank @Size(max = 100) String segmentKey, @NotBlank String transcript,
                       @NotNull Instant segmentStartAt, @NotNull Instant segmentEndAt) {
        public SttSegmentRequest withStartKey(UUID startKey) {
            return new SttSegmentRequest(startKey, segmentKey, transcript, segmentStartAt, segmentEndAt);
        }
    }

    public record View(List<SttSegmentView> segments) {}
}
