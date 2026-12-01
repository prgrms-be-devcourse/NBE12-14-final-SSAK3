package com.react.ai.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Test-only evaluator for the confirmation-required policy: QUESTION, REQUEST, and MIXED. */
final class AudienceAnalysisConfirmationRequiredEvaluator {
    private static final Set<String> ACTION_REQUIRED_TYPES = Set.of("QUESTION", "REQUEST");
    private static final Set<String> CONFIRMATION_REQUIRED_CATEGORIES = Set.of("QUESTION", "REQUEST", "MIXED");
    private static final Set<String> CLASSIFIABLE_TYPES = Set.of("QUESTION", "REQUEST", "CONFUSION", "OPINION");

    ConfirmationRequiredEvaluation evaluate(Map<Long, String> labelsByMessageId,
                                             List<AudienceAnalysisQuestionTypeEvaluator.ActualTopic> actualTopics) {
        Set<Long> actionRequiredIds = labelsByMessageId.entrySet().stream()
                .filter(entry -> entry.getValue() != null && ACTION_REQUIRED_TYPES.contains(entry.getValue()))
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toSet());

        Set<Long> captured = new HashSet<>();
        int selectedGroupCount = 0;
        int correctSelectedGroupCount = 0;
        for (AudienceAnalysisQuestionTypeEvaluator.ActualTopic topic : actualTopics) {
            if (!CONFIRMATION_REQUIRED_CATEGORIES.contains(topic.category())) {
                continue;
            }
            selectedGroupCount++;
            boolean containsActionRequiredMessage = false;
            for (Long sourceMessageId : topic.sourceMessageIds()) {
                if (actionRequiredIds.contains(sourceMessageId)) {
                    captured.add(sourceMessageId);
                    containsActionRequiredMessage = true;
                }
            }
            if (containsActionRequiredMessage) {
                correctSelectedGroupCount++;
            }
        }
        return new ConfirmationRequiredEvaluation(actionRequiredIds.size(), captured.size(), selectedGroupCount,
                correctSelectedGroupCount, actionRequiredIds.stream().filter(id -> !captured.contains(id)).sorted().toList(),
                actionRequiredIds.isEmpty());
    }

    List<CategoryPolicyViolation> validateCategoryPolicy(
            Map<Long, String> labelsByMessageId,
            List<AudienceAnalysisQuestionTypeEvaluator.ActualTopic> actualTopics
    ) {
        List<CategoryPolicyViolation> violations = new ArrayList<>();
        for (int index = 0; index < actualTopics.size(); index++) {
            AudienceAnalysisQuestionTypeEvaluator.ActualTopic topic = actualTopics.get(index);
            List<Long> unlabelledMessageIds = topic.sourceMessageIds().stream()
                    .filter(messageId -> labelsByMessageId.get(messageId) == null)
                    .toList();
            if (!unlabelledMessageIds.isEmpty()) {
                violations.add(CategoryPolicyViolation.unlabelled(index, topic.category(), unlabelledMessageIds));
                continue;
            }
            Set<String> types = topic.sourceMessageIds().stream()
                    .map(labelsByMessageId::get)
                    .filter(java.util.Objects::nonNull)
                    .filter(CLASSIFIABLE_TYPES::contains)
                    .collect(java.util.stream.Collectors.toSet());
            if (types.isEmpty()) {
                continue;
            }

            Set<String> allowedCategories = allowedCategories(types);
            if (!allowedCategories.contains(topic.category())) {
                violations.add(CategoryPolicyViolation.categoryMismatch(index, topic.category(), types, allowedCategories));
            }
        }
        return List.copyOf(violations);
    }

    private Set<String> allowedCategories(Set<String> types) {
        if (types.size() == 1) {
            return Set.copyOf(types);
        }
        if (types.stream().anyMatch(ACTION_REQUIRED_TYPES::contains)) {
            return Set.of("MIXED");
        }
        return Set.of("OPINION", "CONFUSION");
    }

    record ConfirmationRequiredEvaluation(int labelledActionRequiredCount, int capturedActionRequiredCount,
                                          int selectedGroupCount, int correctSelectedGroupCount,
                                          List<Long> missingActionRequiredMessageIds, boolean notApplicable) {
        static ConfirmationRequiredEvaluation notApplicableResult() {
            return new ConfirmationRequiredEvaluation(0, 0, 0, 0, List.of(), true);
        }

        double recall() {
            return notApplicable ? Double.NaN : (double) capturedActionRequiredCount / labelledActionRequiredCount;
        }

        double groupPrecision() {
            return selectedGroupCount == 0 ? Double.NaN : (double) correctSelectedGroupCount / selectedGroupCount;
        }
    }

    record CategoryPolicyViolation(int topicIndex, String actualCategory, Set<String> messageTypes,
                                   Set<String> allowedCategories, List<Long> unlabelledMessageIds) {
        CategoryPolicyViolation {
            messageTypes = Set.copyOf(messageTypes);
            allowedCategories = Set.copyOf(allowedCategories);
            unlabelledMessageIds = List.copyOf(unlabelledMessageIds);
        }

        static CategoryPolicyViolation categoryMismatch(int topicIndex, String actualCategory, Set<String> messageTypes,
                                                         Set<String> allowedCategories) {
            return new CategoryPolicyViolation(topicIndex, actualCategory, messageTypes, allowedCategories, List.of());
        }

        static CategoryPolicyViolation unlabelled(int topicIndex, String actualCategory,
                                                   List<Long> unlabelledMessageIds) {
            return new CategoryPolicyViolation(topicIndex, actualCategory, Set.of(), Set.of(), unlabelledMessageIds);
        }
    }
}
