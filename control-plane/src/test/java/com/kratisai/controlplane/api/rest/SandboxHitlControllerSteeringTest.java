package com.kratisai.controlplane.api.rest;

import static org.assertj.core.api.Assertions.assertThat;

import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlReplyTarget;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit coverage for the post-resolution steering text of suggestion questions. */
class SandboxHitlControllerSteeringTest {

    @Test
    void followUp_appliesTheSuggestedPrompt() {
        assertThat(SandboxHitlController.suggestionSteeringTarget(Map.of("followUp", "/review unpushed")))
                .isEqualTo("The user applied the agent's suggested follow-up. Address exactly this: /review unpushed");
    }

    @Test
    void direction_steersAnAlternativeInsteadOfTheSuggestion() {
        assertThat(SandboxHitlController.suggestionSteeringTarget(Map.of("direction", "Write the docs first")))
                .isEqualTo("Instead of the agent's suggestion, the user directs: Write the docs first");
    }

    @Test
    void direction_winsOverFollowUp() {
        assertThat(SandboxHitlController.suggestionSteeringTarget(
                        Map.of("followUp", "/review unpushed", "direction", "Write the docs first")))
                .isEqualTo("Instead of the agent's suggestion, the user directs: Write the docs first");
    }

    @Test
    void blankAndMissingValues_produceNoTarget() {
        assertThat(SandboxHitlController.suggestionSteeringTarget(null)).isNull();
        assertThat(SandboxHitlController.suggestionSteeringTarget(Map.of())).isNull();
        assertThat(SandboxHitlController.suggestionSteeringTarget(Map.of("followUp", "   ")))
                .isNull();
        assertThat(SandboxHitlController.suggestionSteeringTarget(
                        Map.of("followUp", "   ", "direction", "Unblock staging")))
                .isEqualTo("Instead of the agent's suggestion, the user directs: Unblock staging");
    }

    @Test
    void nonStringContent_isIgnored() {
        assertThat(SandboxHitlController.suggestionSteeringTarget(Map.of("followUp", 42, "direction", true)))
                .isNull();
    }

    @Test
    void suggestionForm_requiresTheSidecarMarker() {
        assertThat(SandboxHitlController.isSuggestionForm(null)).isFalse();
        assertThat(SandboxHitlController.isSuggestionForm(Map.of("type", "object")))
                .isFalse();
        assertThat(SandboxHitlController.isSuggestionForm(Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                                "followUp", Map.of(),
                                "direction", Map.of()))))
                .isFalse();
        assertThat(SandboxHitlController.isSuggestionForm(Map.of("x-kratis-suggestion", true, "properties", Map.of())))
                .isTrue();
        assertThat(SandboxHitlController.isSuggestionForm(Map.of("x-kratis-suggestion", false)))
                .isFalse();
    }

    @Test
    void feedbackPrompts_areKindAware() {
        assertThat(SandboxHitlController.approvalFeedbackPrompt("use pnpm"))
                .isEqualTo("The user attached this guidance while responding to the approval request: use pnpm");
        assertThat(SandboxHitlController.questionFeedbackPrompt("use pnpm"))
                .isEqualTo("The user attached this guidance while responding to the agent's question: use pnpm");
    }

    @Test
    void dismissalNotice_isPresent() {
        assertThat(SandboxHitlController.DISMISSED_SUGGESTION_NOTICE).isNotBlank();
        assertThat(SandboxHitlController.HARNESS_QUESTION_UNANSWERED_NOTICE).isNotBlank();
    }

    @Test
    void harnessQuestionForm_requiresTheSidecarMarker() {
        assertThat(SandboxHitlController.isHarnessQuestionForm(null)).isFalse();
        assertThat(SandboxHitlController.isHarnessQuestionForm(Map.of("type", "object")))
                .isFalse();
        assertThat(SandboxHitlController.isHarnessQuestionForm(Map.of("x-kratis-harness-question", true)))
                .isTrue();
        assertThat(SandboxHitlController.isHarnessQuestionForm(Map.of("x-kratis-harness-question", false)))
                .isFalse();
    }

    @Test
    void harnessQuestionSteering_digestsAnswersWithCustomText() {
        ActivityHitl hitl = harnessQuestionHitl();
        Map<String, Object> content = Map.of(
                "answers",
                Map.of(
                        "q1", Map.of("kind", "custom", "optionId", "custom", "text", "Resolve the threads manually"),
                        "q2", Map.of("kind", "decision", "optionId", "o2")));
        assertThat(SandboxHitlController.harnessQuestionSteeringPrompt(hitl, HitlResponse.ANSWERED, content, null))
                .isEqualTo("""
                        System notice: the user answered the agent's question.
                        - Thread resolution: Resolve the threads manually
                        - Post a summary?: Not yet""");
    }

    @Test
    void harnessQuestionSteering_decisionAnswerFallsBackToOptionLabel() {
        ActivityHitl hitl = harnessQuestionHitl();
        Map<String, Object> content = Map.of("answers", Map.of("q1", Map.of("kind", "decision", "optionId", "o1")));
        assertThat(SandboxHitlController.harnessQuestionSteeringPrompt(
                        hitl, HitlResponse.ANSWERED, content, "keep it brief"))
                .isEqualTo("""
                        System notice: the user answered the agent's question.
                        - Thread resolution: Replies only
                        Additional guidance: keep it brief""");
    }

    @Test
    void harnessQuestionSteering_unknownOptionAndEmptyAnswers() {
        ActivityHitl hitl = harnessQuestionHitl();
        Map<String, Object> unknown = Map.of("answers", Map.of("q1", Map.of("kind", "decision", "optionId", "ghost")));
        assertThat(SandboxHitlController.harnessQuestionSteeringPrompt(hitl, HitlResponse.ANSWERED, unknown, null))
                .isEqualTo(SandboxHitlController.HARNESS_QUESTION_UNANSWERED_NOTICE);
        assertThat(SandboxHitlController.harnessQuestionSteeringPrompt(hitl, HitlResponse.ANSWERED, null, null))
                .isEqualTo(SandboxHitlController.HARNESS_QUESTION_UNANSWERED_NOTICE);
    }

    @Test
    void harnessQuestionSteering_declinedOrCancelledWithFeedback_doesNotClaimAnswered() {
        ActivityHitl hitl = harnessQuestionHitl();
        assertThat(SandboxHitlController.harnessQuestionSteeringPrompt(
                        hitl, HitlResponse.DECLINED, null, "Skip this for now"))
                .isEqualTo(
                        "System notice: the user did not answer the agent's question (declined). Additional guidance: Skip this for now");
        assertThat(SandboxHitlController.harnessQuestionSteeringPrompt(hitl, HitlResponse.CANCELLED, null, "  "))
                .isEqualTo(SandboxHitlController.HARNESS_QUESTION_UNANSWERED_NOTICE);
    }

    @Test
    void consultAnswerSteering_digestsDecisionsAndReplyOutcomes() {
        ActivityHitl hitl = consultHitl();
        Map<String, Object> content = Map.of(
                "answers",
                Map.of(
                        "q1",
                        Map.of(
                                "kind", "reply",
                                "optionId", "reply-short",
                                "label", "Post short acknowledgement",
                                "text", "Fixed in ede568b0. CI green.",
                                "replyPosted", true,
                                "replyUrl", "https://github.com/acme/repo/pull/42#discussion_r123"),
                        "q2",
                        Map.of("kind", "decision", "optionId", "skip")));
        assertThat(SandboxHitlController.consultAnswerSteeringPrompt(hitl, content, null))
                .isEqualTo("""
                        System notice: the user answered the PR feedback consultation after its tool call \
                        had already reported a timeout; apply these decisions now.
                        - Empty-key guard thread: Fixed in ede568b0. CI green. \
                        [PR reply posted: https://github.com/acme/repo/pull/42#discussion_r123]
                        - Fix in code?: Skip""");
    }

    @Test
    void consultAnswerSteering_reportsFailedReplyAndFeedback() {
        ActivityHitl hitl = consultHitl();
        Map<String, Object> content = Map.of(
                "answers",
                Map.of(
                        "q1",
                        Map.of(
                                "kind",
                                "reply",
                                "optionId",
                                "reply-short",
                                "label",
                                "Post short acknowledgement",
                                "replyPosted",
                                false,
                                "replyError",
                                "Failed to post PR reply: 502")));
        assertThat(SandboxHitlController.consultAnswerSteeringPrompt(hitl, content, "also fix the docs"))
                .isEqualTo("""
                        System notice: the user answered the PR feedback consultation after its tool call \
                        had already reported a timeout; apply these decisions now.
                        - Empty-key guard thread: Post short acknowledgement \
                        [PR reply failed: Failed to post PR reply: 502]
                        Additional guidance: also fix the docs""");
    }

    @Test
    void consultAnswerSteering_postedReplyWithoutProviderUrl_stillReportsSuccess() {
        ActivityHitl hitl = consultHitl();
        Map<String, Object> content = Map.of(
                "answers",
                Map.of(
                        "q1",
                        Map.of(
                                "kind",
                                "reply",
                                "optionId",
                                "reply-short",
                                "label",
                                "Post short acknowledgement",
                                "replyPosted",
                                true,
                                "replyCommentId",
                                "4928083865")));
        assertThat(SandboxHitlController.consultAnswerSteeringPrompt(hitl, content, null))
                .isEqualTo("""
                        System notice: the user answered the PR feedback consultation after its tool call \
                        had already reported a timeout; apply these decisions now.
                        - Empty-key guard thread: Post short acknowledgement [PR reply posted]""");
    }

    @Test
    void consultAnswerSteering_withoutDecisionsReturnsUnusableNotice() {
        ActivityHitl hitl = consultHitl();
        assertThat(SandboxHitlController.consultAnswerSteeringPrompt(hitl, null, null))
                .isEqualTo(SandboxHitlController.CONSULTATION_UNUSABLE_NOTICE);
        assertThat(SandboxHitlController.consultAnswerSteeringPrompt(hitl, Map.of(), "  "))
                .isEqualTo(SandboxHitlController.CONSULTATION_UNUSABLE_NOTICE);
    }

    private static ActivityHitl consultHitl() {
        return new ActivityHitl(
                HitlKind.QUESTION,
                HitlState.AWAITING_HUMAN,
                "PR feedback consultation",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                List.of(
                        new HitlQuestion(
                                "q1",
                                "Empty-key guard thread",
                                null,
                                true,
                                List.of(
                                        new HitlQuestionOption(
                                                "reply-short",
                                                "Post short acknowledgement",
                                                null,
                                                QuestionOptionKind.REPLY,
                                                new HitlReplyTarget(42L, "t1", null, false, "body")),
                                        new HitlQuestionOption(
                                                "custom", "Other", null, QuestionOptionKind.CUSTOM, null))),
                        new HitlQuestion(
                                "q2",
                                "Fix in code?",
                                null,
                                false,
                                List.of(new HitlQuestionOption(
                                        "skip", "Skip", null, QuestionOptionKind.DECISION, null)))),
                null,
                null,
                null,
                null,
                null);
    }

    private static ActivityHitl harnessQuestionHitl() {
        return new ActivityHitl(
                HitlKind.QUESTION,
                HitlState.AWAITING_HUMAN,
                "How should I proceed?",
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of("x-kratis-harness-question", true),
                List.of(
                        new HitlQuestion(
                                "q1",
                                "Thread resolution",
                                "How should I proceed?",
                                null,
                                List.of(
                                        new HitlQuestionOption(
                                                "o1", "Replies only", null, QuestionOptionKind.DECISION, null),
                                        new HitlQuestionOption(
                                                "custom", "Other", null, QuestionOptionKind.CUSTOM, null))),
                        new HitlQuestion(
                                "q2",
                                "Post a summary?",
                                null,
                                null,
                                List.of(new HitlQuestionOption(
                                        "o2", "Not yet", null, QuestionOptionKind.DECISION, null)))),
                null,
                null,
                null,
                null,
                null);
    }
}
