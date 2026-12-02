package com.react.ai.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Test-only evaluator that keeps group composition failures separate from category failures. */
final class AudienceAnalysisMixedPolicyExpectationEvaluator {

    ExpectationEvaluation evaluate(
            List<ExpectedGroup> expectedGroups,
            Map<String, Set<String>> expectedCategories,
            List<AudienceAnalysisQuestionTypeEvaluator.ActualTopic> actualTopics
    ) {
        List<MissingExpectedGroup> missingGroups = new ArrayList<>();
        List<GroupCompositionIssue> groupingIssues = new ArrayList<>();
        List<CategoryExpectationViolation> categoryViolations = new ArrayList<>();

        Map<String, Set<Long>> expectedIdsByGroup = expectedGroups.stream()
                .collect(Collectors.toMap(ExpectedGroup::clusterId, group -> Set.copyOf(group.messageIds())));

        for (ExpectedGroup expectedGroup : expectedGroups) {
            Set<Long> expectedIds = expectedIdsByGroup.get(expectedGroup.clusterId());
            List<ActualMatch> overlaps = overlappingTopics(expectedIds, actualTopics);
            if (overlaps.isEmpty()) {
                missingGroups.add(new MissingExpectedGroup(expectedGroup.clusterId(), expectedIds));
                continue;
            }

            Set<Long> coveredIds = overlaps.stream()
                    .flatMap(match -> match.overlapIds().stream())
                    .collect(Collectors.toSet());
            if (overlaps.size() > 1 || !coveredIds.equals(expectedIds)) {
                groupingIssues.add(GroupCompositionIssue.splitOrPartial(
                        expectedGroup.clusterId(), expectedIds, overlaps, coveredIds));
                continue;
            }

            ActualMatch match = overlaps.getFirst();
            if (!match.topicIds().equals(expectedIds)) {
                groupingIssues.add(GroupCompositionIssue.merged(
                        expectedGroup.clusterId(), expectedIds, match));
                continue;
            }

            Set<String> allowedCategories = expectedCategories.get(expectedGroup.clusterId());
            if (allowedCategories != null && !allowedCategories.contains(match.topic().category())) {
                categoryViolations.add(new CategoryExpectationViolation(
                        expectedGroup.clusterId(), allowedCategories, match.topic().category()));
            }
        }
        return new ExpectationEvaluation(List.copyOf(missingGroups), List.copyOf(groupingIssues),
                List.copyOf(categoryViolations));
    }

    private List<ActualMatch> overlappingTopics(Set<Long> expectedIds,
                                                 List<AudienceAnalysisQuestionTypeEvaluator.ActualTopic> actualTopics) {
        List<ActualMatch> matches = new ArrayList<>();
        for (int index = 0; index < actualTopics.size(); index++) {
            AudienceAnalysisQuestionTypeEvaluator.ActualTopic topic = actualTopics.get(index);
            Set<Long> topicIds = Set.copyOf(topic.sourceMessageIds());
            Set<Long> overlapIds = topicIds.stream().filter(expectedIds::contains).collect(Collectors.toSet());
            if (!overlapIds.isEmpty()) {
                matches.add(new ActualMatch(index, topic, topicIds, overlapIds));
            }
        }
        return matches;
    }

    record ExpectedGroup(String clusterId, List<Long> messageIds) {
        ExpectedGroup {
            messageIds = List.copyOf(messageIds);
        }
    }

    record ExpectationEvaluation(List<MissingExpectedGroup> missingGroups,
                                 List<GroupCompositionIssue> groupingIssues,
                                 List<CategoryExpectationViolation> categoryViolations) {
    }

    record MissingExpectedGroup(String clusterId, Set<Long> expectedMessageIds) {
        MissingExpectedGroup {
            expectedMessageIds = Set.copyOf(expectedMessageIds);
        }
    }

    record GroupCompositionIssue(String clusterId, String type, Set<Long> expectedMessageIds,
                                 Set<Long> coveredMessageIds, List<Integer> actualTopicIndexes,
                                 Set<Long> actualTopicMessageIds) {
        GroupCompositionIssue {
            expectedMessageIds = Set.copyOf(expectedMessageIds);
            coveredMessageIds = Set.copyOf(coveredMessageIds);
            actualTopicIndexes = List.copyOf(actualTopicIndexes);
            actualTopicMessageIds = Set.copyOf(actualTopicMessageIds);
        }

        static GroupCompositionIssue splitOrPartial(String clusterId, Set<Long> expectedIds,
                                                    List<ActualMatch> overlaps, Set<Long> coveredIds) {
            String type = overlaps.size() > 1 ? "SPLIT" : "PARTIAL";
            return new GroupCompositionIssue(clusterId, type, expectedIds, coveredIds,
                    overlaps.stream().map(ActualMatch::index).toList(),
                    overlaps.stream().flatMap(match -> match.topicIds().stream()).collect(Collectors.toSet()));
        }

        static GroupCompositionIssue merged(String clusterId, Set<Long> expectedIds, ActualMatch match) {
            return new GroupCompositionIssue(clusterId, "MERGED", expectedIds, match.overlapIds(),
                    List.of(match.index()), match.topicIds());
        }
    }

    record CategoryExpectationViolation(String clusterId, Set<String> allowedCategories, String actualCategory) {
        CategoryExpectationViolation {
            allowedCategories = Set.copyOf(allowedCategories);
        }
    }

    private record ActualMatch(int index, AudienceAnalysisQuestionTypeEvaluator.ActualTopic topic,
                               Set<Long> topicIds, Set<Long> overlapIds) {
    }
}
