package com.react.report.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/** 웹 미리보기와 단건·일괄 PDF가 같은 순서로 읽는 수업 보고서 본문. */
public record LessonSheet(List<Section> sections, @JsonInclude(JsonInclude.Include.NON_NULL) String recordNote) {
    public record Section(String title, List<String> lines) {}
}
