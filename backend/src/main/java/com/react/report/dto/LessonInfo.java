package com.react.report.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/** 보고서 생성 시점의 강연방·프로필 정보. 수업 시각은 한국 현지 시각이다. */
public record LessonInfo(String title, String hostName,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDateTime startedAt,
                         @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDateTime endedAt,
                         long participantCount) {}
