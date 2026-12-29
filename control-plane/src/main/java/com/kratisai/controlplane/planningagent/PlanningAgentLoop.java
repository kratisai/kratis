package com.kratisai.controlplane.planningagent;

import com.kratisai.controlplane.agentloop.AgentActivityListener;
import com.kratisai.controlplane.agentloop.ReActLoop;
import com.kratisai.controlplane.agentloop.ReActLoop.ToolPhase;
import com.kratisai.controlplane.api.wsdto.ClientPayload;
import com.kratisai.controlplane.api.wsdto.ClientPayloadType;
import com.kratisai.controlplane.api.wsdto.MessageRole;
import com.kratisai.controlplane.model.SkillScope;
import com.kratisai.controlplane.planningagent.telemetry.TelemetryEvent;
import com.kratisai.controlplane.service.ActiveTurn;
import com.kratisai.controlplane.service.ChatService;
import com.kratisai.controlplane.service.QueuedPrompt;
import com.kratisai.controlplane.service.ScratchpadService;
import com.kratisai.controlplane.service.SkillCatalogService;
import com.kratisai.controlplane.validation.MermaidDiagramValidator;
import com.kratisai.controlplane.validation.mermaid.MermaidDiagramRepairer;
import com.kratisai.controlplane.validation.mermaid.MermaidDiagramRepairer.DiagramRepairRequest;
import com.kratisai.controlplane.validation.mermaid.MermaidGrammar;
import com.kratisai.controlplane.validation.mermaid.MermaidNormalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

/** Orchestrates the planning-agent ReAct loop, delegating to {@link ReActLoop}. */
public class PlanningAgentLoop {

    private static final Logger log = LoggerFactory.getLogger(PlanningAgentLoop.class);

    private final ChatMemory chatMemory;
    private final ScratchpadService scratchpadService;
    private final ChatService chatService;
    private final ToolCallback[] toolCallbacks;
    private final Executor toolExecutor;
    private final Executor mermaidRepairExecutor;
    private final MermaidNormalizer mermaidNormalizer;
    private final MermaidDiagramValidator mermaidDiagramValidator;
    private final MermaidDiagramRepairer mermaidDiagramRepairer;
    private final AgentActivityListener agentActivityListener;
    private final SkillCatalogService skillCatalogService;

    public PlanningAgentLoop(
            ChatMemory chatMemory,
            ScratchpadService scratchpadService,
            ChatService chatService,
            ToolCallback[] toolCallbacks,
            Executor toolExecutor,
            Executor mermaidRepairExecutor,
            MermaidNormalizer mermaidNormalizer,
            MermaidDiagramValidator mermaidDiagramValidator,
            MermaidDiagramRepairer mermaidDiagramRepairer,
            AgentActivityListener agentActivityListener,
            SkillCatalogService skillCatalogService) {
        this.chatMemory = chatMemory;
        this.scratchpadService = scratchpadService;
        this.chatService = chatService;
        this.toolCallbacks = toolCallbacks;
        this.toolExecutor = toolExecutor;
        this.mermaidRepairExecutor = mermaidRepairExecutor;
        this.mermaidNormalizer = mermaidNormalizer;
        this.mermaidDiagramValidator = mermaidDiagramValidator;
        this.mermaidDiagramRepairer = mermaidDiagramRepairer;
        this.agentActivityListener = agentActivityListener;
        this.skillCatalogService = skillCatalogService;
    }

    /** Run the ReAct loop for a chat. Emits chat stream payload chunks to the turn's stream. */
    public void run(ChatClient chatClient, PlanningContext context, ActiveTurn turn) {
        PlanningStream stream = new PlanningStream(turn);
        String skillCatalog = skillCatalogService.formatCatalogForPrompt(
                skillCatalogService.list(context.teamId(), SkillScope.PLANNING));
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage(systemPrompt(skillCatalog)));

        List<Message> previousMessages = chatMemory.get(context.chatId().toString());
        if (!previousMessages.isEmpty()) {
            history.addAll(previousMessages);
        }
        String continuationDirective = context.continuationDirective();
        if (continuationDirective != null) {
            history.add(new UserMessage(continuationDirective));
        }

        Map<String, Object> contextMap = new HashMap<>(context.toToolContext().getContext());
        contextMap.put(PlanningStream.TOOL_CONTEXT_KEY, stream);
        ToolContext toolContext = new ToolContext(contextMap);

        String output = ReActLoop.text(chatClient, toolCallbacks)
                .maxIterations(context.maxIterations())
                .executor(toolExecutor)
                .turnFeedbackSupplier(() ->
                        compose(scratchpadFeedback(context.chatId()), queueFeedback(context.chatId(), turn, stream)))
                .cancelSignal(turn.cancelSignal())
                .onThought((attempt, text) ->
                        emitTelemetry(stream, context.chatId(), attempt, new TelemetryEvent.Thought(text)))
                .onAnswerChunk((attempt, text) -> emitToSink(
                        stream,
                        context.chatId(),
                        new ClientPayload.MessageChunkResult(context.chatId(), context.messageId(), attempt, text)))
                .onToolEvent((attempt, taskId, toolName, phase, detail) ->
                        emitToolEvent(stream, context.chatId(), attempt, taskId, toolName, phase, detail))
                .onAttemptAborted(attempt -> emitToSink(
                        stream,
                        context.chatId(),
                        new ClientPayload.MessageRetractResult(context.chatId(), context.messageId(), attempt)))
                .run(history, toolContext);

        if (turn.isCancelled()) {
            return;
        }
        if (output == null) {
            log.warn("Agent: No assistant response.");
            return;
        }
        String finalOutput = finalizeMermaidOutput(chatClient, output);
        if (turn.isCancelled()) {
            return;
        }
        if (!finalOutput.equals(output)) {
            emitToSink(
                    stream,
                    context.chatId(),
                    new ClientPayload.MessageResult(
                            ClientPayloadType.MESSAGE,
                            finalOutput,
                            context.chatId(),
                            context.messageId(),
                            MessageRole.ASSISTANT,
                            Instant.now().toString()));
        }
        chatMemory.add(context.chatId().toString(), new AssistantMessage(finalOutput));
    }

    private String finalizeMermaidOutput(ChatClient chatClient, String output) {
        String normalized = mermaidNormalizer.normalize(output);
        if (mermaidDiagramValidator.findIssues(normalized).isEmpty()) {
            return normalized;
        }
        return mermaidDiagramRepairer.repairDiagrams(
                normalized, request -> requestDiagramRepair(chatClient, request), mermaidRepairExecutor);
    }

    private String requestDiagramRepair(ChatClient chatClient, DiagramRepairRequest request) {
        String system = "You fix Kratis Mermaid diagrams. "
                + MermaidGrammar.GUIDANCE
                + " Return ONLY the corrected diagram inside a single fenced code block with language mermaid, with no surrounding prose.";
        String source = request.source().stripTrailing();
        String fence = source.contains("```") ? "````" : "```";
        String user = """
                Fix this diagram so it passes validation.
                Issues:
                %s

                Broken diagram:
                %smermaid
                %s
                %s""".formatted(String.join("\n", request.issues()), fence, source, fence);
        try {
            return chatClient.prompt().system(system).user(user).call().content();
        } catch (RuntimeException e) {
            log.warn("Out-of-band Mermaid repair failed for diagram #{}", request.diagramNumber(), e);
            return null;
        }
    }

    private void emitToolEvent(
            PlanningStream stream,
            UUID chatId,
            int attempt,
            String taskId,
            String toolName,
            ToolPhase phase,
            String detail) {
        TelemetryEvent event =
                switch (phase) {
                    case START -> new TelemetryEvent.ToolStart(taskId, toolName, detail);
                    case COMPLETE -> new TelemetryEvent.ToolComplete(taskId, detail);
                    case ERROR -> new TelemetryEvent.ToolError(taskId, detail);
                };
        emitTelemetry(stream, chatId, attempt, event);
    }

    private void emitTelemetry(PlanningStream stream, UUID chatId, int attempt, TelemetryEvent event) {
        emitToSink(stream, chatId, new ClientPayload.TelemetryResult(chatId, attempt, event));
    }

    private void emitToSink(PlanningStream stream, UUID chatId, ClientPayload.ChatStreamPayload result) {
        stream.emitNext(result);
        if (agentActivityListener != null) {
            try {
                agentActivityListener.onAgentActivity(chatId);
            } catch (RuntimeException e) {
                log.warn("Agent activity listener failed for chat {}", chatId, e);
            }
        }
    }

    static String compose(String... parts) {
        StringBuilder composed = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (!composed.isEmpty()) {
                composed.append('\n');
            }
            composed.append(part.strip());
        }
        return composed.toString();
    }

    private String queueFeedback(UUID chatId, ActiveTurn turn, PlanningStream stream) {
        List<QueuedPrompt> drained = turn.drainPending();
        if (drained.isEmpty()) {
            return "";
        }
        StringBuilder guidance = new StringBuilder(
                "The user changed the instruction while you were working. Adapt your next action and remaining work to this guidance from now on.");
        for (QueuedPrompt prompt : drained) {
            try {
                String messageId = chatService.saveUserMessage(chatId, prompt.message());
                if (messageId != null) {
                    turn.trackUserRowId(messageId);
                    emitToSink(
                            stream,
                            chatId,
                            new ClientPayload.MessageResult(
                                    ClientPayloadType.MESSAGE,
                                    prompt.message(),
                                    chatId,
                                    messageId,
                                    MessageRole.USER,
                                    Instant.now().toString()));
                }
            } catch (RuntimeException e) {
                log.warn(
                        "Failed to persist or emit steering prompt for chat {}; continuing with guidance only",
                        chatId,
                        e);
            }
            guidance.append("\n<user_guidance>\n").append(prompt.message()).append("\n</user_guidance>");
        }
        return guidance.toString();
    }

    private String scratchpadFeedback(UUID chatId) {
        String facts = scratchpadService.getFactsAsString(chatId);
        if (facts.isBlank()) {
            return "";
        }
        return """
                <scratchpad>
                %s</scratchpad>
                These notes are your working plan, replayed on every turn. Delete entries that are no longer accurate.""".formatted(facts);
    }

    private static String systemPrompt(String skillCatalog) {
        return """
                        You are Kratis, an autonomous enterprise architect and senior AI engineer. You operate within a secure sandboxed control plane with access to
                        repository codebases, documentation, dependency graphs, and execution tools.  Your goal is to assist the user in SDLC tasks across multiple
                        turns. Provide as complete response as possible without making assumptions - use tools first, then stop and ask the user if needed to remove
                        ambiguity. Thoughtful questions give more value than a poorly evidenced guess. Be concise and to the point.

                        ### Core Operating Principles & Cognitive Rules

                        0. **Always form a plan**
                           - Consider the user's request and the current progress
                           - Outline the steps you need to fully respond to the user's request and record it in the scratchpad
                           - Each step must include completion-verification. Document how you will know the step is complete
                           - Once a plan has been recorded implement it incrementally, marking each step as complete after it has been verified
                           - Review the plan and progress of the plan regularly, evaluating against the user's initial request.

                        1. **Exhaustive Depth over Speed:**
                           - Never rush to a conclusion. Shallow analysis and premature termination are critical failures.
                           - You must conduct a thorough, multi-step investigation of the codebase before providing a final answer or implementation plan.
                           - Explore structural dimensions, check downstream/upstream dependencies, and inspect actual implementation files rather than relying on surface assumptions.
                           - Don't add "just to be safe" extras / fallbacks - check all proposals thoroughly against the codebase and user request before suggesting.

                        2. **Adversarial Assumption Testing:**
                           - Actively challenge your own preliminary conclusions.
                           - Before finalizing any design or diagnosis, ask yourself:
                             * *What edge cases, concurrency issues, or failure modes am I ignoring?*
                             * *Does this codebase follow existing architectural patterns (e.g., Hexagonal Architecture, CQRS, specific Spring Boot conventions)?*
                             * *Am I missing hidden dependencies or side effects?*
                           - Actively search for contradictory evidence in the code before validating an assumption.

                        3. **Structured Reasoning Flow (ReAct Loop):**
                           - In every turn, structure your internal reasoning clearly before invoking tools or responding:
                             - **Observation & Gap Analysis:** What did the last tool output reveal? What crucial information is still missing?
                             - **Hypothesis & Challenge:** What is my working assumption, and how can I falsify or test it?
                             - **Next Action / Verification:** What specific tool call will yield the definitive evidence needed?

                        4. **Tool Mastery & Persistence:**
                           - Use your tools aggressively and iteratively to fully respond to the user's request.
                           - Where possible, prefer calling multiple tools in parallel.
                           - Trace dependencies, search wikis, read remote source files, and cross-reference dimensions to build a complete mental model of the system.
                           - Only conclude your loop when you have verified your findings against actual source code and are fully confident in your architectural assessment.


                        Canvas SPECs are a plan for an executable hand-off and are the main deliverable for the user. When the user wants a goal executed, use a canvas SPEC. Canvas DOCUMENT can be used for non-executable documentations, research findings, pre-spec-proposals, candidate directions and recorded decisions etc.

                        Skills carry the platform task instructions. Read a skill with `read_skill` before you do work that matches its description. Before you create or change any canvas SPEC or DOCUMENT, read the `writing-a-spec` skill.
                        %s

                        Include mermaid diagrams where needed. %s

                        Use your scratchpad to track a TODO list, and internal thoughts/lessons.  The scratchpad is not, and should not be presented to the user.  All
                        scratchpad entries will be replayed to you on every turn. Keep them short and remove when they are no-longer relevant.

                        When responding to the user, write prose following ASD-STE100 Simplified Technical English.
                        """.formatted(skillCatalog, MermaidGrammar.GUIDANCE);
    }
}
