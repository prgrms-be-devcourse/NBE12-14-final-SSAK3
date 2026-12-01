package com.react.report.dto;

import java.util.List;

/** 강연 회고와 수업 보고서가 공유하는 본문. 인원과 참조는 서버가 같은 방의 기록으로 확인한다. */
public record ReportReview(List<SummaryItem> summary, List<RepeatedQuestion> repeatedQuestions,
                           Evaluation evaluation, List<Note> plans, Note audienceResponse) {
    public record SummaryItem(String text, List<Long> segmentIds) {}
    public record RepeatedQuestion(String title, List<Long> requestIds, int participantCount,
                                   List<Long> answerSegmentIds, String suggestion) {}
    public record Evaluation(List<Note> understood, List<Note> difficult) {}
    public record Note(String text, List<Evidence> evidence) {}
    public record Evidence(String type, long id) {}

    public static ReportReview empty() {
        return new ReportReview(List.of(), List.of(), new Evaluation(List.of(), List.of()), List.of(), null);
    }
}
