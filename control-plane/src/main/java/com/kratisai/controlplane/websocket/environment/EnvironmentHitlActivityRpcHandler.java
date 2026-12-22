package com.kratisai.controlplane.websocket.environment;

import com.kratisai.controlplane.api.wsdto.ActivityKind;
import com.kratisai.controlplane.api.wsdto.ApprovalOptionKind;
import com.kratisai.controlplane.api.wsdto.CommandSegment;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload;
import com.kratisai.controlplane.api.wsdto.EnvironmentResponsePayload.HitlActivityResult;
import com.kratisai.controlplane.api.wsdto.EnvironmentRpcPayload;
import com.kratisai.controlplane.api.wsdto.HitlKind;
import com.kratisai.controlplane.api.wsdto.HitlQuestion;
import com.kratisai.controlplane.api.wsdto.HitlQuestionOption;
import com.kratisai.controlplane.api.wsdto.HitlReplyTarget;
import com.kratisai.controlplane.api.wsdto.HitlRequestSnapshot;
import com.kratisai.controlplane.api.wsdto.HitlResolution;
import com.kratisai.controlplane.api.wsdto.HitlResolver;
import com.kratisai.controlplane.api.wsdto.HitlResponse;
import com.kratisai.controlplane.api.wsdto.JsonRpcError;
import com.kratisai.controlplane.api.wsdto.JsonRpcErrorCodes;
import com.kratisai.controlplane.api.wsdto.PermissionOption;
import com.kratisai.controlplane.api.wsdto.QuestionOptionKind;
import com.kratisai.controlplane.api.wsdto.RpcErrorException;
import com.kratisai.controlplane.model.ExecutionEnvironment;
import com.kratisai.controlplane.model.HitlRule;
import com.kratisai.controlplane.model.HitlRuleType;
import com.kratisai.controlplane.model.SandboxExecution;
import com.kratisai.controlplane.model.event.SandboxExecutionHitlRequiredEvent;
import com.kratisai.controlplane.model.event.SandboxExecutionStagedSkillWriteDecidedEvent;
import com.kratisai.controlplane.repository.ExecutionEnvironmentRepository;
import com.kratisai.controlplane.repository.HitlRuleRepository;
import com.kratisai.controlplane.repository.SandboxExecutionRepository;
import com.kratisai.controlplane.service.EnvironmentSessionRegistry;
import com.kratisai.controlplane.service.ExecutionActivityPersistenceService;
import com.kratisai.controlplane.service.HitlRuleService;
import com.kratisai.controlplane.service.command.KratisCliPolicy;
import com.kratisai.controlplane.service.command.ShellCommandSplitter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;

@Component
public class EnvironmentHitlActivityRpcHandler
        implements EnvironmentRpcHandler<EnvironmentRpcPayload.HitlActivity, EnvironmentResponsePayload> {
    private static final Logger logger = LoggerFactory.getLogger(EnvironmentHitlActivityRpcHandler.class);
    private static final String RULE_RESOLVER = "Remembered rule";
    private static final String POLICY_RESOLVER = "Auto approve";
    private static final String CLI_POLICY_RESOLVER = "Kratis CLI";

    private final EnvironmentSessionRegistry sessionRegistry;
    private final HitlRuleRepository ruleRepository;
    private final ExecutionEnvironmentRepository environmentRepository;
    private final SandboxExecutionRepository executionRepository;
    private final EnvironmentExecutionGuard executionGuard;
    private final ApplicationEventPublisher eventPublisher;
    private final ExecutionActivityPersistenceService activityPersistenceService;

    public EnvironmentHitlActivityRpcHandler(
            EnvironmentSessionRegistry sessionRegistry,
            HitlRuleRepository ruleRepository,
            ExecutionEnvironmentRepository environmentRepository,
            SandboxExecutionRepository executionRepository,
            EnvironmentExecutionGuard executionGuard,
            ApplicationEventPublisher eventPublisher,
            ExecutionActivityPersistenceService activityPersistenceService) {
        this.sessionRegistry = sessionRegistry;
        this.ruleRepository = ruleRepository;
        this.environmentRepository = environmentRepository;
        this.executionRepository = executionRepository;
        this.executionGuard = executionGuard;
        this.eventPublisher = eventPublisher;
        this.activityPersistenceService = activityPersistenceService;
    }

    @Override
    public String getMethodName() {
        return EnvironmentRpcPayload.HitlActivity.METHOD;
    }

    @Override
    public Class<EnvironmentRpcPayload.HitlActivity> getPayloadType() {
        return EnvironmentRpcPayload.HitlActivity.class;
    }

    @Override
    @Transactional
    public Flux<EnvironmentResponsePayload> handle(
            String sessionId, Object requestId, EnvironmentRpcPayload.HitlActivity params) {
        logger.info("Received env.hitl_activity from session {} with request id {}", sessionId, requestId);

        Optional<UUID> envIdOpt = sessionRegistry.getEnvironmentId(sessionId);
        if (envIdOpt.isEmpty()) {
            logger.warn("Received env.hitl_activity from unmapped session: {}", sessionId);
            throw new RpcErrorException(
                    JsonRpcError.error(-32001, "Registration required", "Environment session not registered"));
        }

        UUID envId = envIdOpt.get();
        Optional<ExecutionEnvironment> envOpt = environmentRepository.findById(envId);
        if (envOpt.isEmpty()) {
            throw new RpcErrorException(
                    JsonRpcError.error(-32002, "Environment not found", "Environment not found in repository"));
        }
        ExecutionEnvironment env = envOpt.get();
        UUID teamId = env.getTeam().getId();

        return switch (params.kind()) {
            case APPROVAL -> handleApproval(sessionId, requestId, params, envId, teamId);
            case QUESTION -> handleQuestion(params, envId, teamId);
        };
    }

    private Flux<EnvironmentResponsePayload> handleApproval(
            String sessionId, Object requestId, EnvironmentRpcPayload.HitlActivity params, UUID envId, UUID teamId) {
        if (params.command() == null || params.command().isBlank()) {
            throw new RpcErrorException(JsonRpcError.InvalidParams("Invalid params: 'command' is required"));
        }

        String command = params.command();
        String toolKind = params.toolKind();
        UUID execId = UUID.fromString(params.executionId());
        SandboxExecution execution = executionRepository.findById(execId).orElse(null);
        if (execution == null) {
            logger.warn("Execution {} not found for environment {} — rejecting command '{}'", execId, envId, command);
            return Flux.just(HitlActivityResult.cancelled());
        }
        executionGuard.verifyExecutionInEnvironment(execution, envId);
        rejectDuplicateApproval(execution.getId(), params.actionId());

        if (!isValidApprovalOptions(params.options())) {
            activityPersistenceService.recordExecutionWarning(
                    execution.getId(),
                    "Invalid approval request from agent/sidecar: options must not be empty",
                    params.actionId());
            throw new RpcErrorException(JsonRpcError.InvalidParams(
                    "Invalid approval request from agent/sidecar: options must not be empty"));
        }

        List<HitlRule> rules = ruleRepository.findByTeamId(teamId);

        String parseWarning = null;
        if (ActivityKind.isCommandLike(toolKind)) {
            var parse = ShellCommandSplitter.parse(command);
            if (!parse.fullyParsed()) {
                parseWarning = "Command contains complex shell syntax and cannot be split into remembered rules.";
            }
        }

        HitlRequestSnapshot payload = new HitlRequestSnapshot(
                execution.getId(),
                params.actionId(),
                HitlKind.APPROVAL,
                params.message(),
                command,
                approvalSegments(command, toolKind, rules),
                parseWarning,
                params.title(),
                toolKind,
                sanitizeOptions(params.options()),
                params.diff(),
                null,
                null,
                params.locations(),
                params.skillWrite());

        // Topic opt-in is decided before rules so the untrusted-parse guard never gates it. Already
        // pending requests are untouched: this reads the flag only when a request first arrives.
        if (execution.getChat().isAllowAllPermissions()) {
            String allowOptionId = selectAllowOptionId(params.options());
            logger.info(
                    "Auto-approved command '{}' for execution {} via topic allow-all (optionId={})",
                    command,
                    execution.getId(),
                    allowOptionId);
            recordPolicyResolution(teamId, payload, allowOptionId, POLICY_RESOLVER);
            publishStagedSkillWriteDecision(teamId, execution, params);
            return Flux.just(HitlActivityResult.approved(allowOptionId));
        }

        logger.debug("Checking HITL rules for team {} and command '{}'", teamId, command);
        Optional<HitlResponse> autoResolution = HitlRuleService.autoResolve(rules, command, toolKind);

        String allowOptionId = null;
        if (autoResolution.isPresent() && autoResolution.get() != HitlResponse.DECLINED) {
            allowOptionId = selectAllowOptionId(params.options());
        }

        if (autoResolution.isPresent()) {
            if (autoResolution.get() == HitlResponse.DECLINED) {
                logger.info("Command '{}' rejected by DENY HITL rule for team {}", command, teamId);
                recordRuleResolution(teamId, payload, HitlResponse.DECLINED, null);
                publishStagedSkillWriteDecision(teamId, execution, params);
                return Flux.just(HitlActivityResult.declined());
            }
            logger.info(
                    "Auto-approved command '{}' for session {} (request id {}), optionId={}",
                    command,
                    sessionId,
                    requestId,
                    allowOptionId);
            recordRuleResolution(teamId, payload, HitlResponse.APPROVED, allowOptionId);
            publishStagedSkillWriteDecision(teamId, execution, params);
            return Flux.just(HitlActivityResult.approved(allowOptionId));
        }

        if (params.skillWrite() == null && KratisCliPolicy.autoApproved(command, toolKind)) {
            String cliAllowOptionId = selectAllowOptionId(params.options());
            logger.info(
                    "Auto-approved sandbox CLI command '{}' for execution {} via Kratis CLI policy",
                    command,
                    execution.getId());
            recordPolicyResolution(teamId, payload, cliAllowOptionId, CLI_POLICY_RESOLVER);
            return Flux.just(HitlActivityResult.approved(cliAllowOptionId));
        }

        eventPublisher.publishEvent(new SandboxExecutionHitlRequiredEvent(teamId, payload));
        logger.info(
                "Deferred command '{}' to HITL for execution {} and team {} — resolution arrives as env.hitl_resolved",
                command,
                execution.getId(),
                teamId);
        return Flux.empty();
    }

    private Flux<EnvironmentResponsePayload> handleQuestion(
            EnvironmentRpcPayload.HitlActivity params, UUID envId, UUID teamId) {
        UUID execId = UUID.fromString(params.executionId());
        SandboxExecution execution = executionRepository.findById(execId).orElse(null);
        boolean hasQuestions = params.questions() != null && !params.questions().isEmpty();
        boolean hasForm = params.form() != null && !params.form().isEmpty();
        if (!hasQuestions && !hasForm) {
            if (execution != null) {
                activityPersistenceService.recordExecutionWarning(
                        execution.getId(),
                        "Invalid question request from agent/sidecar: questions and form are both empty",
                        params.actionId());
            }
            throw new RpcErrorException(JsonRpcError.InvalidParams(
                    "Invalid question request from agent/sidecar: questions or a form schema is required"));
        }
        validateQuestionPayload(params.questions());
        if (execution == null) {
            logger.warn(
                    "Execution {} not found for environment {} — cancelling question '{}'",
                    execId,
                    envId,
                    params.actionId());
            return Flux.just(HitlActivityResult.cancelled());
        }
        executionGuard.verifyExecutionInEnvironment(execution, envId);

        HitlRequestSnapshot payload = new HitlRequestSnapshot(
                execution.getId(),
                params.actionId(),
                HitlKind.QUESTION,
                params.message(),
                null,
                null,
                null,
                params.title(),
                null,
                null,
                null,
                params.form(),
                params.questions(),
                null,
                null);

        rejectDuplicateQuestion(execution.getId(), params.actionId());
        eventPublisher.publishEvent(new SandboxExecutionHitlRequiredEvent(teamId, payload));
        logger.info(
                "Deferred question '{}' to HITL for execution {} and team {} — resolution arrives as env.hitl_resolved",
                params.actionId(),
                execution.getId(),
                teamId);
        return Flux.empty();
    }

    private void validateQuestionPayload(List<HitlQuestion> questions) {
        if (questions == null || questions.isEmpty()) {
            return;
        }
        Set<String> questionIds = new HashSet<>();
        for (HitlQuestion question : questions) {
            if (question == null || isBlank(question.id()) || isBlank(question.title())) {
                throw invalidQuestion("Each question requires a non-blank id and title");
            }
            if (question.options() == null || question.options().isEmpty()) {
                throw invalidQuestion("Question '" + question.id() + "' must define at least one option");
            }
            if (!questionIds.add(question.id())) {
                throw invalidQuestion("Duplicate question id '" + question.id() + "'");
            }
            Set<String> optionIds = new HashSet<>();
            int customOptions = 0;
            for (HitlQuestionOption option : question.options()) {
                if (option == null || isBlank(option.id()) || isBlank(option.label())) {
                    throw invalidQuestion("Question '" + question.id() + "' has an option without an id or label");
                }
                if (!optionIds.add(option.id())) {
                    throw invalidQuestion(
                            "Question '" + question.id() + "' has duplicate option id '" + option.id() + "'");
                }
                if (option.kind() == QuestionOptionKind.CUSTOM) {
                    customOptions++;
                }
                if (option.kind() == QuestionOptionKind.REPLY) {
                    validateReplyOption(question.id(), option);
                }
            }
            if (customOptions > 1) {
                throw invalidQuestion("Question '" + question.id() + "' has more than one custom option");
            }
        }
    }

    private void validateReplyOption(String questionId, HitlQuestionOption option) {
        HitlReplyTarget reply = option.reply();
        if (reply == null) {
            throw invalidQuestion("Question '" + questionId + "' reply option requires reply metadata");
        }
        if (reply.prNumber() != null && reply.prNumber() <= 0) {
            throw invalidQuestion("Question '" + questionId + "' reply option requires a positive pull request number");
        }
        if (isBlank(reply.body())) {
            throw invalidQuestion("Question '" + questionId + "' reply option requires a body");
        }
        boolean hasThread = !isBlank(reply.threadId());
        boolean hasComment = !isBlank(reply.commentId());
        boolean general = Boolean.TRUE.equals(reply.generalComment());
        int targets = (hasThread ? 1 : 0) + (hasComment ? 1 : 0) + (general ? 1 : 0);
        if (targets != 1) {
            throw invalidQuestion("Question '" + questionId
                    + "' reply option requires exactly one of threadId, commentId, or generalComment");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private RpcErrorException invalidQuestion(String message) {
        return new RpcErrorException(JsonRpcError.InvalidParams(message));
    }

    private void rejectDuplicateApproval(UUID executionId, String actionId) {
        if (activityPersistenceService.hasPendingHitl(executionId, actionId)) {
            throw duplicateHitlRequest(HitlKind.APPROVAL, executionId, actionId);
        }
    }

    private void rejectDuplicateQuestion(UUID executionId, String actionId) {
        if (activityPersistenceService.hasPendingHitl(executionId, actionId)) {
            throw duplicateHitlRequest(HitlKind.QUESTION, executionId, actionId);
        }
    }

    private RpcErrorException duplicateHitlRequest(HitlKind kind, UUID executionId, String actionId) {
        String message =
                "Duplicate HITL " + kind.name().toLowerCase(Locale.ROOT) + " request for actionId '" + actionId + "'";
        logger.error("Rejecting duplicate {} HITL request for execution {} actionId='{}'", kind, executionId, actionId);
        return new RpcErrorException(
                JsonRpcError.error(JsonRpcErrorCodes.RESOURCE_CONFLICT, "Duplicate HITL request", message));
    }

    /** The activity row records the rule decision directly; the UI never sees an awaiting-human state for it. */
    private void recordRuleResolution(
            UUID teamId, HitlRequestSnapshot request, HitlResponse response, String optionId) {
        activityPersistenceService.recordAutoResolved(
                teamId,
                request,
                new HitlResolution(
                        request.executionId(),
                        request.actionId(),
                        HitlKind.APPROVAL,
                        response,
                        optionId,
                        null,
                        HitlResolver.rule(RULE_RESOLVER)));
    }

    /**
     * Signals that a freshly auto-resolved approval is decided so the staged-write consumer can read
     * the archive back (approval) or discard it (decline). Deferred approvals are signalled by the
     * resolution commit paths instead. Only fires for approvals that carry a staged skill archive.
     */
    private void publishStagedSkillWriteDecision(
            UUID teamId, SandboxExecution execution, EnvironmentRpcPayload.HitlActivity params) {
        if (params.skillWrite() == null) {
            return;
        }
        eventPublisher.publishEvent(
                new SandboxExecutionStagedSkillWriteDecidedEvent(teamId, execution.getId(), params.actionId()));
    }

    /** Records a platform policy auto-approval so the activity log shows which policy decided it. */
    private void recordPolicyResolution(UUID teamId, HitlRequestSnapshot request, String optionId, String displayName) {
        activityPersistenceService.recordAutoResolved(
                teamId,
                request,
                new HitlResolution(
                        request.executionId(),
                        request.actionId(),
                        HitlKind.APPROVAL,
                        HitlResponse.APPROVED,
                        optionId,
                        null,
                        HitlResolver.policy(displayName)));
    }

    /** Unknown tool kinds get no segments, so nothing unrememberable can be persisted. */
    private static List<CommandSegment> approvalSegments(String command, String toolKind, List<HitlRule> rules) {
        if (ActivityKind.isCommandLike(toolKind)) {
            var parse = ShellCommandSplitter.parse(command);
            if (!parse.fullyParsed()) {
                return List.of();
            }
            return parse.uniqueRoots().stream()
                    .map(segment -> {
                        Boolean preApproved = null;
                        if (HitlRuleService.anyAllowMatches(rules, segment.text())) {
                            preApproved = true;
                        }
                        return new CommandSegment(
                                segment.text(), segment.suggestedRoot(), HitlRuleType.PREFIX_WILD, preApproved);
                    })
                    .toList();
        }
        String kind = ActivityKind.effectiveWireValue(toolKind);
        if (ActivityKind.fromWireValue(kind).isEmpty()) {
            return List.of();
        }
        return List.of(new CommandSegment(kind, kind, HitlRuleType.TOOL_KIND));
    }

    /** Strips "always" variants when a "once" variant exists, so persistent memory stays exclusively team rules. */
    static List<PermissionOption> sanitizeOptions(List<PermissionOption> options) {
        if (options == null || options.isEmpty()) {
            return options;
        }
        boolean hasAllowOnce = hasKind(options, ApprovalOptionKind.ALLOW_ONCE);
        boolean hasRejectOnce = hasKind(options, ApprovalOptionKind.REJECT_ONCE);
        List<PermissionOption> sanitized = new ArrayList<>(options.size());
        for (PermissionOption option : options) {
            if (option == null) {
                continue;
            }
            if (option.kind() == ApprovalOptionKind.ALLOW_ALWAYS && hasAllowOnce) {
                continue;
            }
            if (option.kind() == ApprovalOptionKind.REJECT_ALWAYS && hasRejectOnce) {
                continue;
            }
            sanitized.add(option);
        }
        return sanitized;
    }

    private static boolean hasKind(List<PermissionOption> options, ApprovalOptionKind kind) {
        return options.stream().anyMatch(option -> option != null && option.kind() == kind);
    }

    /** Prefers {@code allow_once} so an auto-approval never seeds agent-side session memory. */
    private static String selectAllowOptionId(List<PermissionOption> options) {
        if (options == null || options.isEmpty()) {
            return null;
        }
        String firstAllowAlways = null;
        String firstAllowOnce = null;
        String first = null;
        for (PermissionOption option : options) {
            if (option == null) {
                continue;
            }
            if (first == null) {
                first = option.optionId();
            }
            if (option.kind() == ApprovalOptionKind.ALLOW_ONCE && firstAllowOnce == null) {
                firstAllowOnce = option.optionId();
            } else if (option.kind() == ApprovalOptionKind.ALLOW_ALWAYS && firstAllowAlways == null) {
                firstAllowAlways = option.optionId();
            }
        }
        if (firstAllowOnce != null) {
            return firstAllowOnce;
        }
        if (firstAllowAlways != null) {
            return firstAllowAlways;
        }
        return first;
    }

    private static boolean isValidApprovalOptions(List<PermissionOption> options) {
        if (options == null || options.isEmpty()) {
            return false;
        }
        for (PermissionOption option : options) {
            if (option == null || option.optionId() == null || option.optionId().isBlank() || option.kind() == null) {
                return false;
            }
        }
        return true;
    }
}
