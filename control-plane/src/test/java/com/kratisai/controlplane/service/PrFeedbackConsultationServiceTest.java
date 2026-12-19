package com.kratisai.controlplane.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlReplyTarget;
import com.kratisai.controlplane.api.wsdto.HitlState;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PostPullRequestReplyCommand;
import com.kratisai.controlplane.git.provider.PullRequestReplyResult;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class PrFeedbackConsultationServiceTest {

    private static final UUID EXECUTION_ID = UUID.randomUUID();

    private final SandboxExecutionRepository executionRepository = mock(SandboxExecutionRepository.class);
    private final RepoProviderRegistry providerRegistry = mock(RepoProviderRegistry.class);
    private final GitCredentialResolver credentialResolver = mock(GitCredentialResolver.class);
    private final RepoProvider provider = mock(RepoProvider.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    private final Repository repository =
            new Repository("repo", "https://github.com/acme/repo.git", "main", RepositoryType.GITHUB);
    private final GitAuthMaterial auth = GitAuthMaterial.ofToken("tok");
    private final SandboxExecution execution = new SandboxExecution();

    private PrFeedbackConsultationService service;

    @BeforeEach
    void setUp() {
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        service = new PrFeedbackConsultationService(
                executionRepository, providerRegistry, credentialResolver, transactionManager);
        execution.setId(EXECUTION_ID);
        execution.setRepository(repository);
        when(executionRepository.findWithPullRequestGraphById(EXECUTION_ID)).thenReturn(Optional.of(execution));
        when(providerRegistry.getProvider(repository)).thenReturn(provider);
        when(provider.supportsPullRequests()).thenReturn(true);
        when(credentialResolver.resolve(repository)).thenReturn(auth);
    }

    private static ActivityHitl consultationHitl() {
        List<HitlQuestion> questions = List.of(
                new HitlQuestion(
                        "q1",
                        "Null check comment",
                        null,
                        true,
                        List.of(
                                new HitlQuestionOption(
                                        "reply-1",
                                        "Post reply",
                                        null,
                                        QuestionOptionKind.REPLY,
                                        new HitlReplyTarget(42L, "t1", null, false, "Already validated upstream")),
                                new HitlQuestionOption(
                                        "fix-1", "Add guard", "Check at boundary", QuestionOptionKind.DECISION, null),
                                new HitlQuestionOption("custom", "Other", null, QuestionOptionKind.CUSTOM, null))),
                new HitlQuestion(
                        "q2",
                        "Naming suggestion",
                        null,
                        true,
                        List.of(
                                new HitlQuestionOption(
                                        "rename", "Rename helper", null, QuestionOptionKind.DECISION, null),
                                new HitlQuestionOption("custom", "Other", null, QuestionOptionKind.CUSTOM, null))));
        return new ActivityHitl(
                HitlKind.QUESTION,
                HitlState.AWAITING_HUMAN,
                "PR feedback",
                null,
                null,
                "PR feedback consultation",
                null,
                null,
                null,
                null,
                questions,
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void postsApprovedReplyAndReturnsAllAnswersAndFeedbackInOnePayload() {
        when(provider.replyToPullRequestComment(eq(repository), eq(auth), any(PostPullRequestReplyCommand.class)))
                .thenReturn(new PullRequestReplyResult(
                        "r1", "https://github.com/acme/repo/pull/42#r1", Instant.parse("2024-01-02T00:00:00Z")));

        Map<String, Object> submitted = Map.of(
                "answers",
                Map.of(
                        "q1", Map.of("optionId", "reply-1", "kind", "reply"),
                        "q2", Map.of("optionId", "custom", "kind", "custom", "text", "Use parseHeader")));

        Map<String, Object> consolidated =
                service.resolveConsultationReplies(EXECUTION_ID, consultationHitl(), submitted, "Keep diffs minimal");

        ArgumentCaptor<PostPullRequestReplyCommand> command =
                ArgumentCaptor.forClass(PostPullRequestReplyCommand.class);
        verify(provider).replyToPullRequestComment(eq(repository), eq(auth), command.capture());
        assertThat(command.getValue().prNumber()).isEqualTo(42L);
        assertThat(command.getValue().threadId()).isEqualTo("t1");
        assertThat(command.getValue().body()).isEqualTo("Already validated upstream");

        Map<String, Object> answers = (Map<String, Object>) consolidated.get("answers");
        assertThat(answers).containsKeys("q1", "q2");
        Map<String, Object> q1 = (Map<String, Object>) answers.get("q1");
        assertThat(q1.get("replyPosted")).isEqualTo(true);
        assertThat(q1.get("replyUrl")).isEqualTo("https://github.com/acme/repo/pull/42#r1");
        Map<String, Object> q2 = (Map<String, Object>) answers.get("q2");
        assertThat(q2.get("kind")).isEqualTo("custom");
        assertThat(q2.get("text")).isEqualTo("Use parseHeader");
        assertThat(consolidated.get("feedback")).isEqualTo("Keep diffs minimal");
    }

    @Test
    @SuppressWarnings("unchecked")
    void replyFailureIsRecordedPerQuestionAndResolutionCompletes() {
        when(provider.replyToPullRequestComment(eq(repository), eq(auth), any(PostPullRequestReplyCommand.class)))
                .thenThrow(new IllegalStateException("credential rejected"));

        Map<String, Object> submitted = Map.of(
                "answers",
                Map.of(
                        "q1", Map.of("optionId", "reply-1", "kind", "reply"),
                        "q2", Map.of("optionId", "rename", "kind", "decision")));

        Map<String, Object> consolidated =
                service.resolveConsultationReplies(EXECUTION_ID, consultationHitl(), submitted, null);

        Map<String, Object> answers = (Map<String, Object>) consolidated.get("answers");
        Map<String, Object> q1 = (Map<String, Object>) answers.get("q1");
        assertThat(q1.get("replyPosted")).isEqualTo(false);
        assertThat((String) q1.get("replyError")).contains("credential rejected");
        Map<String, Object> q2 = (Map<String, Object>) answers.get("q2");
        assertThat(q2.get("optionId")).isEqualTo("rename");
        assertThat(q2).doesNotContainKey("replyError");
    }

    @Test
    @SuppressWarnings("unchecked")
    void replyFailureWithNullMessageIsRecordedWithoutThrowing() {
        when(executionRepository.findWithPullRequestGraphById(EXECUTION_ID)).thenThrow(new NullPointerException());

        Map<String, Object> submitted = Map.of("answers", Map.of("q1", Map.of("optionId", "reply-1", "kind", "reply")));

        Map<String, Object> consolidated =
                service.resolveConsultationReplies(EXECUTION_ID, consultationHitl(), submitted, null);

        Map<String, Object> answers = (Map<String, Object>) consolidated.get("answers");
        Map<String, Object> q1 = (Map<String, Object>) answers.get("q1");
        assertThat(q1.get("replyPosted")).isEqualTo(false);
        assertThat(q1.get("replyError")).isEqualTo("NullPointerException");
    }

    @Test
    @SuppressWarnings("unchecked")
    void replyBodyOverLimitIsRecordedPerQuestionWithoutPosting() {
        ActivityHitl oversized = new ActivityHitl(
                HitlKind.QUESTION,
                HitlState.AWAITING_HUMAN,
                "PR feedback",
                null,
                null,
                "PR feedback consultation",
                null,
                null,
                null,
                null,
                List.of(new HitlQuestion(
                        "q1",
                        "Comment",
                        null,
                        true,
                        List.of(new HitlQuestionOption(
                                "reply-1",
                                "Post reply",
                                null,
                                QuestionOptionKind.REPLY,
                                new HitlReplyTarget(42L, "t1", null, false, "x".repeat(4001)))))),
                null,
                null,
                null,
                null,
                null);

        Map<String, Object> submitted = Map.of("answers", Map.of("q1", Map.of("optionId", "reply-1", "kind", "reply")));

        Map<String, Object> consolidated = service.resolveConsultationReplies(EXECUTION_ID, oversized, submitted, null);

        verify(provider, never()).replyToPullRequestComment(any(), any(), any());
        Map<String, Object> answers = (Map<String, Object>) consolidated.get("answers");
        Map<String, Object> q1 = (Map<String, Object>) answers.get("q1");
        assertThat(q1.get("replyPosted")).isEqualTo(false);
        assertThat((String) q1.get("replyError")).contains("4000");
    }

    @Test
    @SuppressWarnings("unchecked")
    void replyWithoutProviderOrRepositoryIsRecordedNotThrown() {
        when(executionRepository.findWithPullRequestGraphById(EXECUTION_ID)).thenReturn(Optional.empty());
        Map<String, Object> submitted = Map.of("answers", Map.of("q1", Map.of("optionId", "reply-1", "kind", "reply")));

        Map<String, Object> consolidated =
                service.resolveConsultationReplies(EXECUTION_ID, consultationHitl(), submitted, null);

        Map<String, Object> answers = (Map<String, Object>) consolidated.get("answers");
        Map<String, Object> q1 = (Map<String, Object>) answers.get("q1");
        assertThat(q1.get("replyPosted")).isEqualTo(false);
        assertThat((String) q1.get("replyError")).isNotBlank();
    }

    @Test
    void decisionAndCustomOptionsDoNotCallProvider() {
        Map<String, Object> submitted = Map.of(
                "answers",
                Map.of(
                        "q1", Map.of("optionId", "fix-1", "kind", "decision"),
                        "q2", Map.of("optionId", "custom", "kind", "custom", "text", "Leave name as is")));

        Map<String, Object> consolidated =
                service.resolveConsultationReplies(EXECUTION_ID, consultationHitl(), submitted, null);

        verify(provider, never()).replyToPullRequestComment(any(), any(), any());
        assertThat(consolidated).containsKey("answers");
    }
}
