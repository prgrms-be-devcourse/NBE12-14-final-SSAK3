package com.react.report.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/** 이전에 제출된 생성 작업은 당시 형식으로 저장하고, 새 보고서는 회고와 수업 기본 정보를 함께 보관한다. */
public record ReportContent(JsonNode overview, ReportFollowUp followUp, List<ReportTimeline.Window> timeline,
                            List<String> dataLimitations, String evidencePolicy,
                            @JsonInclude(JsonInclude.Include.NON_NULL) ReportReview review,
                            @JsonInclude(JsonInclude.Include.NON_NULL) LessonInfo lessonInfo) {}
