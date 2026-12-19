package com.kratisai.controlplane.api.rest;

import com.kratisai.controlplane.api.restdto.CreateHitlRuleRequest;
import com.kratisai.controlplane.api.restdto.ResolveHitlRequest;
import com.kratisai.controlplane.api.wsdto.ActivityDetail;
import com.kratisai.controlplane.api.wsdto.ActivityHitl;
import com.kratisai.controlplane.api.wsdto.ActivityStatus;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.PermissionOption;
import com.kratisai.controlplane.config.SecurityUtil;
import com.kratisai.controlplane.model.HitlRule;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.SandboxExecutionActivity;
import com.kratisai.controlplane.model.SandboxExecutionStatus;
import com.kratisai.controlplane.model.User;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlResolvedEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.model.event.TeamEntityChangedEvent;
import com.kratisai.controlplane.model.event.TeamEntityType;
import com.kratisai.controlplane.repository.HitlRuleRepository;
import com.kratisai.controlplane.repository.SandboxExecutionActivityRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.repository.TeamMemberRepository;
import com.kratisai.controlplane.repository.UserRepository;
import com.kratisai.controlplane.service.ExecutionActivityPersistenceService;
import com.kratisai.controlplane.service.PrFeedbackConsultationService;
import com.kratisai.controlplane.service.SandboxExecutionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/hitl")
@Tag(name = "HITL", description = "Resolve pending human-in-the-loop requests (approvals + questions)")
@SecurityRequirement(name = "bearerAuth")
public class SandboxHitlController {

    private static final Logger logger = LoggerFactory.getLogger(SandboxHitlController.class);

    static final String DISMISSED_SUGGESTION_NOTICE =
            "System notice: the agent's suggestion was dismissed without a follow-up being applied; "
                    + "nothing to act on. Continue the task appropriately or wait for explicit direction.";

    static final String HARNESS_QUESTION_UNANSWERED_NOTICE =
            "System notice: the agent's question was dismissed without an answer; "
                    + "continue the task appropriately or wait for explicit direction.";

    private static final String SUGGESTION_FORM_MARKER = "x-kratis-suggestion";
    private static final String HARNESS_QUESTION_FORM_MARKER = "x-kratis-harness-question";
    private static final int MAX_QUESTION_ANSWER_TEXT = 4000;

    private final SandboxExecutionRepository sandboxExecutionRepository;
    private final HitlRuleRepository hitlRuleRepository;
    private final TeamMemberRepository teamMemberRepository;
    private final UserRepository userRepository;
    private final SandboxExecutionActivityRepository activityRepository;
    private final ExecutionActivityPersistenceService activityPersistenceService;
    private final ApplicationEventPublisher eventPublisher;
    private final SandboxExecutionService sandboxExecutionService;
    private final PrFeedbackConsultationService prFeedbackConsultationService;
    private final TransactionTemplate writeTemplate;
    private final TransactionTemplate readTemplate;

    public SandboxHitlController(
            SandboxExecutionRepository sandboxExecutionRepository,
            HitlRuleRepository hitlRuleRepository,
            TeamMemberRepository teamMemberRepository,
            UserRepository userRepository,
            SandboxExecutionActivityRepository activityRepository,
            ExecutionActivityPersistenceService activityPersistenceService,
            ApplicationEventPublisher eventPublisher,
            SandboxExecutionService sandboxExecutionService,
            PrFeedbackConsultationService prFeedbackConsultationService,
            PlatformTransactionManager transactionManager) {
        this.sandboxExecutionRepository = sandboxExecutionRepository;
        this.hitlRuleRepository = hitlRuleRepository;
        this.teamMemberRepository = teamMemberRepository;
        this.userRepository = userRepository;
        this.activityRepository = activityRepository;
        this.activityPersistenceService = activityPersistenceService;
        this.eventPublisher = eventPublisher;
        this.sandboxExecutionService = sandboxExecutionService;
        this.prFeedbackConsultationService = prFeedbackConsultationService;
        this.writeTemplate = new TransactionTemplate(transactionManager);
        this.readTemplate = new TransactionTemplate(transactionManager);
        this.readTemplate.setReadOnly(true);
    }

    @PostMapping("/resolve")
    @Operation(
            summary = "Resolve a pending HITL request",
            description =
                    "Resolves approvals with approved/declined/cancelled (+ optionId) and questions with answered/declined/cancelled (+ content). "
                            + "Suggestion questions (harness suggestion tool calls) steer the agent per their form: content.direction (an alternative user direction) "
                            + "wins over content.followUp (the chosen suggested prompt); an empty answer or declined/cancelled dismisses the suggestion. "
                            + "An optional feedback note is delivered to the agent as steering guidance after the resolution; it replaces the dismissal steer when present.")
    public ResponseEntity<Void> resolveHitl(@Valid @RequestBody ResolveHitlRequest request) {
        UUID userId = SecurityUtil.getCurrentUserId();
        PreparedResolution prepared = readTemplate.execute(status -> prepareResolution(request, userId));
        Objects.requireNonNull(prepared);

        boolean structuredQuestions = prepared.kind() == HitlKind.QUESTION
                && prepared.hitl().questions() != null
                && !prepared.hitl().questions().isEmpty()
                && !isSuggestionForm(prepared.hitl().form());
        // Harness `question` waiters are fire-and-forget on the sidecar and advance only via
        // out-of-band steering, so only true in-band consultations skip steering on ANSWERED.
        boolean inBandStructuredQuestions =
                structuredQuestions && !isHarnessQuestionForm(prepared.hitl().form());

        Map<String, Object> resolvedContent = request.content();
        if (structuredQuestions
                && request.response() == HitlResponse.ANSWERED
                && request.feedback() != null
                && !request.feedback().isBlank()) {
            Map<String, Object> withFeedback = new LinkedHashMap<>();
            if (resolvedContent != null) {
                withFeedback.putAll(resolvedContent);
            }
            withFeedback.putIfAbsent("feedback", request.feedback());
            resolvedContent = Collections.unmodifiableMap(withFeedback);
        }

        // External PR replies run outside the DB lock. Claim the activity atomically first so a
        // concurrent resolve fails fast instead of posting the same replies twice.
        boolean claimsActivity = inBandStructuredQuestions && request.response() == HitlResponse.ANSWERED;
        if (claimsActivity) {
            claimActivityForResolution(request);
        }
        try {
            if (inBandStructuredQuestions && request.response() == HitlResponse.ANSWERED) {
                resolvedContent = prFeedbackConsultationService.resolveConsultationReplies(
                        request.executionId(), prepared.hitl(), resolvedContent, request.feedback());
            }

            final Map<String, Object> finalContent = resolvedContent;
            writeTemplate.executeWithoutResult(status ->
                    commitResolution(request, userId, inBandStructuredQuestions, finalContent, claimsActivity));
        } catch (RuntimeException e) {
            if (claimsActivity) {
                releaseResolutionClaim(request);
            }
            throw e;
        }

        logger.info(
                "Resolved HITL '{}' (kind={}, response={}) for execution {} by user {}",
                request.actionId(),
                prepared.kind(),
                request.response(),
                request.executionId(),
                userId);
        return ResponseEntity.noContent().build();
    }

    private void claimActivityForResolution(ResolveHitlRequest request) {
        Integer claimed = writeTemplate.execute(status -> activityRepository.transitionStatus(
                request.executionId(),
                request.actionId(),
                ActivityStatus.PENDING,
                ActivityStatus.IN_PROGRESS,
                Instant.now()));
        if (claimed == null || claimed == 0) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "This request has expired or was resolved elsewhere");
        }
    }

    private void releaseResolutionClaim(ResolveHitlRequest request) {
        try {
            writeTemplate.executeWithoutResult(status -> activityRepository.transitionStatus(
                    request.executionId(),
                    request.actionId(),
                    ActivityStatus.IN_PROGRESS,
                    ActivityStatus.PENDING,
                    Instant.now()));
        } catch (RuntimeException e) {
            logger.warn(
                    "Failed to release resolution claim for HITL '{}' in execution {}",
                    request.actionId(),
                    request.executionId(),
                    e);
        }
    }

    private PreparedResolution prepareResolution(ResolveHitlRequest request, UUID userId) {
        SandboxExecution execution = findAndVerifyMembership(request.executionId(), userId);
        UUID teamId = execution.getEnvironment().getTeam().getId();
        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionId(request.executionId(), request.actionId())
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "No HITL request exists for this action"));
        if (activity.getStatus() != ActivityStatus.PENDING) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "This HITL request has expired or was resolved elsewhere");
        }
        ActivityDetail detail = activityPersistenceService.detailOf(activity);
        ActivityHitl hitl = detail != null ? detail.hitl() : null;
        if (hitl == null || hitl.kind() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "HITL request has no resolvable state");
        }
        HitlResponse response = request.response();
        HitlKind kind = hitl.kind();
        if (kind == HitlKind.APPROVAL) {
            validateApprovalResponse(response, request.optionId());
            validateKnownOption(hitl, request.optionId());
        } else {
            validateQuestionResponse(response);
            if (isSuggestionForm(hitl.form())) {
                validateQuestionContent(request.content());
            } else if (response == HitlResponse.ANSWERED) {
                validateRequiredAnswers(hitl.questions(), request.content());
            }
            if (request.rules() != null && !request.rules().isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "rules are only valid for approvals");
            }
        }
        return new PreparedResolution(teamId, kind, hitl);
    }

    private void commitResolution(
            ResolveHitlRequest request,
            UUID userId,
            boolean inBandStructuredQuestions,
            Map<String, Object> finalContent,
            boolean claimed) {
        SandboxExecution execution = findAndVerifyMembership(request.executionId(), userId);
        UUID teamId = execution.getEnvironment().getTeam().getId();
        SandboxExecutionActivity activity = activityRepository
                .findByExecutionIdAndActionIdForUpdate(request.executionId(), request.actionId())
                .orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "No HITL request exists for this action"));
        ActivityStatus expected = claimed ? ActivityStatus.IN_PROGRESS : ActivityStatus.PENDING;
        if (activity.getStatus() != expected) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "This HITL request has expired or was resolved elsewhere");
        }
        ActivityDetail detail = activityPersistenceService.detailOf(activity);
        ActivityHitl hitl = detail != null ? detail.hitl() : null;
        if (hitl == null || hitl.kind() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "HITL request has no resolvable state");
        }

        HitlResponse response = request.response();
        User resolvingUser = userRepository
                .findById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found"));
        HitlKind kind = hitl.kind();
        if (kind == HitlKind.APPROVAL) {
            persistRememberedRules(request, response, execution, teamId, resolvingUser);
        }

        if (kind == HitlKind.APPROVAL && hitl.skillWrite() != null) {
            eventPublisher.publishEvent(
                    new SandboxExecutionStagedSkillWriteDecidedEvent(teamId, execution.getId(), request.actionId()));
        }
        eventPublisher.publishEvent(new SandboxExecutionHitlResolvedEvent(
                teamId,
                new HitlResolution(
                        request.executionId(),
                        request.actionId(),
                        kind,
                        response,
                        request.optionId(),
                        finalContent,
                        HitlResolver.user(userId, resolvingUser.getDisplayName()))));

        if (!inBandStructuredQuestions || response != HitlResponse.ANSWERED) {
            dispatchFeedbackSteering(request, execution, kind, hitl);
        } else if (execution.getStatus() != SandboxExecutionStatus.RUNNING) {
            steeringAfterCommit(execution, consultAnswerSteeringPrompt(hitl, finalContent, request.feedback()));
        }
    }

    private void dispatchFeedbackSteering(
            ResolveHitlRequest request, SandboxExecution execution, HitlKind kind, ActivityHitl hitl) {
        if (kind == HitlKind.APPROVAL) {
            if (request.feedback() != null) {
                steeringAfterCommit(execution, approvalFeedbackPrompt(request.feedback()));
            }
            return;
        }
        if (!isSuggestionForm(hitl.form())) {
            if (isHarnessQuestionForm(hitl.form())) {
                steeringAfterCommit(
                        execution,
                        harnessQuestionSteeringPrompt(hitl, request.response(), request.content(), request.feedback()));
                return;
            }
            if (request.feedback() != null) {
                steeringAfterCommit(execution, questionFeedbackPrompt(request.feedback()));
            }
            return;
        }
        String target = suggestionSteeringTarget(request.content());
        if (target != null) {
            steeringAfterCommit(execution, target);
            return;
        }
        if (request.feedback() != null) {
            steeringAfterCommit(execution, questionFeedbackPrompt(request.feedback()));
            return;
        }
        steeringAfterCommit(execution, DISMISSED_SUGGESTION_NOTICE);
    }

    /**
     * Resolves the suggestion answer into the text to dispatch: an explicit
     * alternative direction
     * wins over the suggested prompt; null when neither was provided. Supports both
     * the unified
     * {@code answers.followUp} shape and legacy {@code followUp}/{@code direction}
     * flat maps.
     */
    static String suggestionSteeringTarget(Map<String, Object> content) {
        if (content == null) {
            return null;
        }
        Object rawAnswers = content.get("answers");
        if (rawAnswers instanceof Map<?, ?> answersMap) {
            Object rawFollowUp = answersMap.get("followUp");
            if (rawFollowUp instanceof Map<?, ?> entry) {
                String kind = asText(entry.get("kind"));
                String text = asText(entry.get("text"));
                String optionId = asText(entry.get("optionId"));
                if ("custom".equals(kind) || "custom".equals(optionId)) {
                    return text != null ? "Instead of the agent's suggestion, the user directs: " + text : null;
                }
                if (optionId != null) {
                    return "The user applied the agent's suggested follow-up. Address exactly this: " + optionId;
                }
            }
        }
        String direction = contentText(content, "direction");
        if (direction != null) {
            return "Instead of the agent's suggestion, the user directs: " + direction;
        }
        String followUp = contentText(content, "followUp");
        if (followUp != null) {
            return "The user applied the agent's suggested follow-up. Address exactly this: " + followUp;
        }
        return null;
    }

    /** The agent's `question` tool translation: resolution steers with the answer digest. */
    private static final int MAX_STEERING_ANSWER_TEXT = 4000;

    static boolean isHarnessQuestionForm(Map<String, Object> form) {
        return form != null && Boolean.TRUE.equals(form.get(HARNESS_QUESTION_FORM_MARKER));
    }

    /**
     * Builds the steering prompt for a harness question tool call from the
     * submitted answers and any attached feedback. The blocked harness prompt
     * unblocks on the next turn, so the digest must carry the decision itself.
     */
    static String harnessQuestionSteeringPrompt(
            ActivityHitl hitl, HitlResponse response, Map<String, Object> content, String feedback) {
        if (response != HitlResponse.ANSWERED) {
            if (feedback != null && !feedback.isBlank()) {
                return "System notice: the user did not answer the agent's question ("
                        + response.name().toLowerCase(Locale.ROOT)
                        + "). Additional guidance: "
                        + truncateAnswer(feedback.trim());
            }
            return HARNESS_QUESTION_UNANSWERED_NOTICE;
        }
        StringBuilder prompt = new StringBuilder("System notice: the user answered the agent's question.");
        List<HitlQuestion> questions = hitl.questions();
        boolean answeredAnything = false;
        if (questions != null && content != null && content.get("answers") instanceof Map<?, ?> answers) {
            for (HitlQuestion question : questions) {
                Object rawEntry = answers.get(question.id());
                if (!(rawEntry instanceof Map<?, ?> entry)) {
                    continue;
                }
                String text = asText(entry.get("text"));
                String optionId = asText(entry.get("optionId"));
                String answer = text != null && !text.isBlank() ? text : selectorAnswer(question, optionId);
                if (answer == null || answer.isBlank()) {
                    continue;
                }
                prompt.append("\n- ").append(question.title()).append(": ").append(truncateAnswer(answer));
                answeredAnything = true;
            }
        }
        if (feedback != null && !feedback.isBlank()) {
            prompt.append("\nAdditional guidance: ").append(truncateAnswer(feedback.trim()));
            answeredAnything = true;
        }
        if (!answeredAnything) {
            return HARNESS_QUESTION_UNANSWERED_NOTICE;
        }
        return prompt.toString();
    }

    /** Resolves the selected option's label for a decision/reply answer without a typed text. */
    private static String selectorAnswer(HitlQuestion question, String optionId) {
        if (optionId == null) {
            return null;
        }
        for (HitlQuestionOption option : question.options()) {
            if (optionId.equals(option.id())) {
                return option.label();
            }
        }
        return null;
    }

    static final String CONSULTATION_UNUSABLE_NOTICE =
            "System notice: the user answered the PR feedback consultation, but no per-question "
                    + "decisions were recorded; continue the task appropriately or wait for explicit direction.";

    /**
     * Builds the out-of-band steering digest for a consultation answered after its consuming agent
     * turn already ended (the in-band {@code env.hitl_resolved} delivery is dropped in that case).
     * Reports each decision plus whether the control plane's PR reply side effects succeeded, so
     * the agent never believes a timeout means nothing was answered.
     */
    static String consultAnswerSteeringPrompt(ActivityHitl hitl, Map<String, Object> content, String feedback) {
        StringBuilder prompt =
                new StringBuilder("System notice: the user answered the PR feedback consultation after its tool call "
                        + "had already reported a timeout; apply these decisions now.");
        boolean answeredAnything = false;
        if (hitl.questions() != null && content != null && content.get("answers") instanceof Map<?, ?> answers) {
            for (HitlQuestion question : hitl.questions()) {
                Object rawEntry = answers.get(question.id());
                if (!(rawEntry instanceof Map<?, ?> entry)) {
                    continue;
                }
                String text = asText(entry.get("text"));
                String optionId = asText(entry.get("optionId"));
                String answer = text != null && !text.isBlank() ? text : selectorAnswer(question, optionId);
                if (answer == null || answer.isBlank()) {
                    answer = asText(entry.get("label"));
                }
                if (answer == null || answer.isBlank()) {
                    continue;
                }
                answeredAnything = true;
                prompt.append("\n- ").append(question.title()).append(": ").append(truncateAnswer(answer));
                if ("reply".equals(entry.get("kind"))) {
                    // replyUrl is only populated by providers that return one (GitHub); the recorded
                    // flag is the single success signal across all providers.
                    if (Boolean.TRUE.equals(entry.get("replyPosted"))) {
                        String replyUrl = asText(entry.get("replyUrl"));
                        prompt.append(" [PR reply posted");
                        if (replyUrl != null) {
                            prompt.append(": ").append(replyUrl);
                        }
                        prompt.append(']');
                    } else {
                        String replyError = asText(entry.get("replyError"));
                        if (replyError != null) {
                            prompt.append(" [PR reply failed: ")
                                    .append(truncateAnswer(replyError))
                                    .append(']');
                        }
                    }
                }
            }
        }
        if (feedback != null && !feedback.isBlank()) {
            prompt.append("\nAdditional guidance: ").append(truncateAnswer(feedback.trim()));
            answeredAnything = true;
        }
        if (!answeredAnything) {
            return CONSULTATION_UNUSABLE_NOTICE;
        }
        return prompt.toString();
    }

    private static String truncateAnswer(String answer) {
        if (answer.length() <= MAX_STEERING_ANSWER_TEXT) {
            return answer;
        }
        return answer.substring(0, MAX_STEERING_ANSWER_TEXT) + "…";
    }

    static boolean isSuggestionForm(Map<String, Object> form) {
        return form != null && Boolean.TRUE.equals(form.get(SUGGESTION_FORM_MARKER));
    }

    private static String contentText(Map<String, Object> content, String key) {
        return asText(content.get(key));
    }

    private static String asText(Object value) {
        return value instanceof String text && !text.isBlank() ? text.trim() : null;
    }

    private static void validateRequiredAnswers(List<HitlQuestion> questions, Map<String, Object> content) {
        if (questions == null || questions.isEmpty()) {
            return;
        }
        Map<String, Object> answers = extractAnswers(content);
        for (HitlQuestion question : questions) {
            if (Boolean.FALSE.equals(question.required())) {
                continue;
            }
            Object raw = answers.get(question.id());
            if (raw == null || isBlankAnswer(raw)) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "Missing answer for required question: " + question.id());
            }
        }
    }

    private static Map<String, Object> extractAnswers(Map<String, Object> content) {
        if (content == null) {
            return Map.of();
        }
        Object nested = content.get("answers");
        if (nested instanceof Map<?, ?> answers) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : answers.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    result.put(key, entry.getValue());
                }
            }
            return result;
        }
        return content;
    }

    private static boolean isBlankAnswer(Object raw) {
        if (raw instanceof String text) {
            return text.isBlank();
        }
        if (raw instanceof Map<?, ?> answer) {
            Object optionId = answer.get("optionId");
            Object text = answer.get("text");
            boolean hasOption = optionId instanceof String id && !id.isBlank();
            boolean hasText = text instanceof String value && !value.isBlank();
            return !hasOption && !hasText;
        }
        if (raw instanceof Collection<?> values) {
            return values.isEmpty();
        }
        if (raw instanceof Object[] values) {
            return values.length == 0;
        }
        return false;
    }

    private static void validateQuestionContent(Map<String, Object> content) {
        if (content == null) {
            return;
        }
        for (String key : List.of("followUp", "direction")) {
            Object value = content.get(key);
            if (value instanceof String text && text.length() > MAX_QUESTION_ANSWER_TEXT) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST,
                        "Question answer '" + key + "' exceeds " + MAX_QUESTION_ANSWER_TEXT + " characters");
            }
        }
        if (content.get("answers") instanceof Map<?, ?> answers) {
            for (Map.Entry<?, ?> entry : answers.entrySet()) {
                Object rawValue = entry.getValue();
                if (rawValue == null) {
                    continue;
                }
                String text;
                if (rawValue instanceof String rawText) {
                    text = rawText;
                } else if (rawValue instanceof Map<?, ?> answer) {
                    Object rawAnswerText = answer.get("text");
                    if (rawAnswerText != null && !(rawAnswerText instanceof String)) {
                        throw new ResponseStatusException(
                                HttpStatus.BAD_REQUEST,
                                "Question answer '" + entry.getKey() + "' text must be a string");
                    }
                    text = (String) rawAnswerText;
                } else {
                    throw new ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "Question answer '" + entry.getKey() + "' must be a string or answer object");
                }
                if (text != null && text.length() > MAX_QUESTION_ANSWER_TEXT) {
                    throw new ResponseStatusException(
                            HttpStatus.BAD_REQUEST,
                            "Question answer '" + entry.getKey() + "' exceeds " + MAX_QUESTION_ANSWER_TEXT
                                    + " characters");
                }
            }
        }
    }

    static String approvalFeedbackPrompt(String feedback) {
        return "The user attached this guidance while responding to the approval request: " + feedback.trim();
    }

    static String questionFeedbackPrompt(String feedback) {
        return "The user attached this guidance while responding to the agent's question: " + feedback.trim();
    }

    private void steeringAfterCommit(SandboxExecution execution, String prompt) {
        UUID executionId = execution.getId();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                sandboxExecutionService.dispatchSystemSteering(executionId, prompt);
            }
        });
    }

    private void persistRememberedRules(
            ResolveHitlRequest request,
            HitlResponse response,
            SandboxExecution execution,
            UUID teamId,
            User resolvingUser) {
        List<CreateHitlRuleRequest> choices = request.rules();
        if (choices == null || choices.isEmpty()) {
            return;
        }
        if (response != HitlResponse.APPROVED && response != HitlResponse.DECLINED) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "rules can only be remembered when approving or declining");
        }
        boolean created = false;
        for (CreateHitlRuleRequest choice : choices) {
            if (choice == null) {
                continue;
            }
            boolean exists = hitlRuleRepository.existsByTeamIdAndCommandRootAndRuleTypeAndAction(
                    teamId, choice.commandRoot(), choice.ruleType(), choice.action());
            if (exists) {
                continue;
            }
            HitlRule rule = new HitlRule();
            rule.setTeam(execution.getEnvironment().getTeam());
            rule.setRuleType(choice.ruleType());
            rule.setAction(choice.action());
            rule.setCommandRoot(choice.commandRoot());
            rule.setCreatedBy(resolvingUser);
            rule.setCreatedAt(Instant.now());
            hitlRuleRepository.save(rule);
            created = true;
            logger.info(
                    "Saved remembered {} rule for command root '{}' (team {})",
                    choice.action(),
                    choice.commandRoot(),
                    teamId);
        }
        if (created) {
            eventPublisher.publishEvent(new TeamEntityChangedEvent(teamId, TeamEntityType.PERMISSIONS));
        }
    }

    private static void validateApprovalResponse(HitlResponse response, String optionId) {
        if (response == HitlResponse.APPROVED && (optionId == null || optionId.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "optionId is required when approved");
        }
        if (response == HitlResponse.ANSWERED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "answered is not valid for approval");
        }
    }

    private static void validateQuestionResponse(HitlResponse response) {
        if (response == HitlResponse.APPROVED) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "approved is not valid for question");
        }
    }

    private void validateKnownOption(ActivityHitl hitl, String optionId) {
        if (optionId == null || optionId.isBlank()) {
            return;
        }
        List<PermissionOption> options = hitl.options();
        if (options == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "HITL request carried no options");
        }
        boolean known = options.stream().anyMatch(option -> option != null && optionId.equals(option.optionId()));
        if (!known) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown optionId: " + optionId);
        }
    }

    private SandboxExecution findAndVerifyMembership(UUID executionId, UUID userId) {
        SandboxExecution execution = sandboxExecutionRepository
                .findById(executionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Execution not found"));
        UUID teamId = execution.getEnvironment().getTeam().getId();
        if (!teamMemberRepository.existsByTeamIdAndUserId(teamId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of this team");
        }
        return execution;
    }

    private record PreparedResolution(UUID teamId, HitlKind kind, ActivityHitl hitl) {}
}
