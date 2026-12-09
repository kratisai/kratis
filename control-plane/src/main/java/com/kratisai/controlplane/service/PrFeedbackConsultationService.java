package com.kratisai.controlplane.service;

import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlReplyTarget;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import com.kratisai.controlplane.git.credential.GitAuthMaterial;
import com.kratisai.controlplane.git.provider.PostPullRequestReplyCommand;
import com.kratisai.controlplane.git.provider.PullRequestReplyResult;
import com.kratisai.controlplane.git.provider.RepoProvider;
import com.kratisai.controlplane.git.provider.RepoProviderRegistry;
import com.kratisai.controlplane.model.ChangeSet;
import com.kratisai.controlplane.model.Repository;
import com.kratisai.controlplane.model.RepositoryType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Executes control-plane side effects (posting approved PR replies) for structured HITL questions
 * and produces one consolidated response payload to deliver synchronously via {@code env.hitl_resolved}.
 */
@Service
public class PrFeedbackConsultationService {

    private static final Logger logger = LoggerFactory.getLogger(PrFeedbackConsultationService.class);
    private static final int MAX_TEXT_CHARS = 4_000;

    private final SandboxExecutionRepository executionRepository;
    private final RepoProviderRegistry providerRegistry;
    private final GitCredentialResolver credentialResolver;
    private final TransactionTemplate readTemplate;

    public PrFeedbackConsultationService(
            SandboxExecutionRepository executionRepository,
            RepoProviderRegistry providerRegistry,
            GitCredentialResolver credentialResolver,
            PlatformTransactionManager transactionManager) {
        this.executionRepository = Objects.requireNonNull(executionRepository);
        this.providerRegistry = Objects.requireNonNull(providerRegistry);
        this.credentialResolver = Objects.requireNonNull(credentialResolver);
        this.readTemplate = new TransactionTemplate(transactionManager);
        this.readTemplate.setReadOnly(true);
    }

    /**
     * Resolves all selected options across {@code hitl.questions()}, posting PR replies directly from
     * the control plane for any approved {@link QuestionOptionKind#REPLY} option, and returns one
     * consolidated payload containing every answer, reply result, and optional user feedback.
     */
    public Map<String, Object> resolveConsultationReplies(
            UUID executionId, ActivityHitl hitl, Map<String, Object> submittedContent, String feedback) {
        List<HitlQuestion> questions = hitl.questions();
        if (questions == null || questions.isEmpty()) {
            return submittedContent;
        }
        Map<String, Object> submittedAnswers = extractAnswersMap(submittedContent);
        Map<String, Object> consolidatedAnswers = new LinkedHashMap<>();
        ReplyContext replyContext = null;

        for (HitlQuestion question : questions) {
            Object rawAnswer = submittedAnswers.get(question.id());
            if (rawAnswer == null) {
                continue;
            }
            Map<String, Object> resolvedEntry = new LinkedHashMap<>();
            boolean replyAttempted = false;
            try {
                AnswerInput input = parseAnswerInput(rawAnswer, question);
                resolvedEntry.put("optionId", input.optionId());
                if (input.label() != null) {
                    resolvedEntry.put("label", input.label());
                }
                if (input.kind() != null) {
                    resolvedEntry.put("kind", input.kind().getValue());
                }
                if (input.text() != null) {
                    resolvedEntry.put("text", input.text());
                }

                if (input.option() != null && input.option().kind() == QuestionOptionKind.REPLY) {
                    replyAttempted = true;
                    if (replyContext == null) {
                        replyContext = loadReplyContext(executionId);
                    }
                    applyReplyOption(replyContext, input.option(), input.text(), resolvedEntry);
                }
            } catch (Exception e) {
                // A failing reply must not abort the whole resolution: earlier replies may already
                // be posted. Record the failure against this question so the agent can report it.
                logger.warn("Failed to resolve answer for question {}: {}", question.id(), e.getMessage());
                String errorMessage = e.getMessage() != null && !e.getMessage().isBlank()
                        ? e.getMessage()
                        : e.getClass().getSimpleName();
                resolvedEntry.putIfAbsent("optionId", "unknown");
                if (replyAttempted) {
                    resolvedEntry.put("replyPosted", false);
                    resolvedEntry.put("replyError", errorMessage);
                } else {
                    resolvedEntry.put("answerError", errorMessage);
                }
            }
            consolidatedAnswers.put(question.id(), Map.copyOf(resolvedEntry));
        }

        Map<String, Object> consolidated = new LinkedHashMap<>();
        consolidated.put("answers", Map.copyOf(consolidatedAnswers));
        String trimmedFeedback = trimToMax(feedback);
        if (trimmedFeedback != null) {
            consolidated.put("feedback", trimmedFeedback);
        }
        return Map.copyOf(consolidated);
    }

    private void applyReplyOption(
            ReplyContext ctx, HitlQuestionOption option, String bodyOverride, Map<String, Object> resolvedEntry) {
        HitlReplyTarget reply = option.reply();
        if (reply == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Reply option is missing target metadata");
        }
        Long prNumber = reply.prNumber() != null ? reply.prNumber() : ctx.defaultPrNumber();
        String rawBody = bodyOverride != null ? bodyOverride : reply.body();
        String replyBody = rawBody == null ? null : rawBody.trim();
        if (replyBody != null && replyBody.length() > MAX_TEXT_CHARS) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "Reply body exceeds " + MAX_TEXT_CHARS + " characters");
        }
        if (ctx.provider() == null || ctx.auth() == null || ctx.repository() == null || prNumber == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY, "No pull request provider or credentials available to post reply");
        }
        if (replyBody == null || replyBody.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Reply body is empty");
        }
        try {
            PostPullRequestReplyCommand cmd = new PostPullRequestReplyCommand(
                    prNumber,
                    blankToNull(reply.threadId()),
                    blankToNull(reply.commentId()),
                    Boolean.TRUE.equals(reply.generalComment()),
                    replyBody);
            PullRequestReplyResult posted = ctx.provider().replyToPullRequestComment(ctx.repository(), ctx.auth(), cmd);
            resolvedEntry.put("replyPosted", true);
            if (posted.commentId() != null && !posted.commentId().isBlank()) {
                resolvedEntry.put("replyCommentId", posted.commentId());
            }
            if (posted.url() != null && !posted.url().isBlank()) {
                resolvedEntry.put("replyUrl", posted.url());
            }
        } catch (Exception e) {
            logger.warn("Failed to post approved PR reply for option {}: {}", option.id(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to post PR reply: " + e.getMessage(), e);
        }
    }

    private ReplyContext loadReplyContext(UUID executionId) {
        return readTemplate.execute(status -> {
            SandboxExecution execution = executionRepository
                    .findWithPullRequestGraphById(executionId)
                    .orElse(null);
            if (execution == null) {
                return new ReplyContext(null, null, null, null);
            }
            Repository repository = execution.getRepository();
            ChangeSet latestPr = execution.getLatestPullRequestChangeSet();
            Long defaultPrNumber = latestPr != null ? latestPr.getPrNumber() : null;
            if (repository == null || repository.getRepositoryType() == RepositoryType.GENERIC) {
                return new ReplyContext(null, null, null, defaultPrNumber);
            }
            RepoProvider provider = providerRegistry.getProvider(repository);
            GitAuthMaterial auth = credentialResolver.resolve(repository);
            if (!provider.supportsPullRequests()) {
                return new ReplyContext(null, null, null, defaultPrNumber);
            }
            return new ReplyContext(repository, provider, auth, defaultPrNumber);
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractAnswersMap(Map<String, Object> content) {
        if (content == null) {
            return Map.of();
        }
        Object nested = content.get("answers");
        if (nested instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return content;
    }

    private static AnswerInput parseAnswerInput(Object rawAnswer, HitlQuestion question) {
        if (rawAnswer instanceof Map<?, ?> map) {
            String optionId = asString(map.get("optionId"));
            String text = trimToMax(asString(map.get("text")));
            HitlQuestionOption matched = findOption(question, optionId);
            QuestionOptionKind kind = matched != null
                    ? matched.kind()
                    : ("custom".equals(optionId) ? QuestionOptionKind.CUSTOM : QuestionOptionKind.DECISION);
            String label = matched != null ? matched.label() : asString(map.get("label"));
            return new AnswerInput(optionId != null ? optionId : "custom", label, kind, text, matched);
        }
        String scalar = rawAnswer.toString();
        HitlQuestionOption matched = findOption(question, scalar);
        if (matched != null) {
            return new AnswerInput(matched.id(), matched.label(), matched.kind(), null, matched);
        }
        return new AnswerInput("custom", "Other", QuestionOptionKind.CUSTOM, trimToMax(scalar), null);
    }

    private static HitlQuestionOption findOption(HitlQuestion question, String optionId) {
        if (optionId == null || question.options() == null) {
            return null;
        }
        return question.options().stream()
                .filter(opt -> optionId.equals(opt.id()))
                .findFirst()
                .orElse(null);
    }

    private static String asString(Object val) {
        return val instanceof String s ? s : null;
    }

    private static String blankToNull(String val) {
        return val == null || val.isBlank() ? null : val.trim();
    }

    private static String trimToMax(String val) {
        if (val == null || val.isBlank()) {
            return null;
        }
        String trimmed = val.trim();
        return trimmed.length() <= MAX_TEXT_CHARS ? trimmed : trimmed.substring(0, MAX_TEXT_CHARS);
    }

    private record ReplyContext(
            Repository repository, RepoProvider provider, GitAuthMaterial auth, Long defaultPrNumber) {}

    private record AnswerInput(
            String optionId, String label, QuestionOptionKind kind, String text, HitlQuestionOption option) {}
}
