package io.photon.engine;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.llm.LlmClient;
import io.photon.llm.LlmClient.*;
import io.photon.memory.MemorySubsystem;
import io.photon.security.SecurityGuardrails;
import io.photon.skills.SkillEngine;
import io.photon.multimodal.AttachmentManager.Attachment;
import io.photon.multimodal.AttachmentManager.MediaType;
import io.photon.tools.ToolRegistry;
import io.photon.tools.ToolRegistry.ToolExecutionResult;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public class ReActAgentEngine {
    public record AgentStep(String type, String content, String toolName, String toolArgs, String toolOutput) {
        public static AgentStep thoughtDelta(String delta) { return new AgentStep("THOUGHT_DELTA", delta, null, null, null); }
        public static AgentStep thought(String content) { return new AgentStep("THOUGHT", content, null, null, null); }
        public static AgentStep action(String toolName, String args) { return new AgentStep("ACTION", "Calling tool: " + toolName, toolName, args, null); }
        public static AgentStep observation(String toolName, String args, String output) { return new AgentStep("OBSERVATION", output, toolName, args, output); }
        public static AgentStep answer(String answer) { return new AgentStep("ANSWER", answer, null, null, null); }
    }

    public record RunResult(String finalAnswer, List<AgentStep> trace) {}

    private final LlmClient llmClient;
    private final String modelName;
    private final ToolRegistry toolRegistry;
    private final SkillEngine skillEngine;
    private final MemorySubsystem memory;
    private final SecurityGuardrails guardrails;
    private final SessionConversationStore sessionStore;
    private final ObjectMapper mapper = new ObjectMapper();

    public record PendingApproval(String id, String toolName, Map<String, Object> arguments, CompletableFuture<Boolean> future) {}
    private final Map<String, PendingApproval> pendingApprovals = new ConcurrentHashMap<>();

    public ReActAgentEngine(LlmClient llmClient, String modelName, ToolRegistry toolRegistry,
                            SkillEngine skillEngine, MemorySubsystem memory, SecurityGuardrails guardrails,
                            SessionConversationStore sessionStore) {
        this.llmClient = llmClient;
        this.modelName = modelName;
        this.toolRegistry = toolRegistry;
        this.skillEngine = skillEngine;
        this.memory = memory;
        this.guardrails = guardrails;
        this.sessionStore = sessionStore != null ? sessionStore : new SessionConversationStore(null);
    }

    public ReActAgentEngine(LlmClient llmClient, String modelName, ToolRegistry toolRegistry,
                            SkillEngine skillEngine, MemorySubsystem memory, SecurityGuardrails guardrails) {
        this(llmClient, modelName, toolRegistry, skillEngine, memory, guardrails, null);
    }

    public CompletableFuture<Boolean> submitApproval(String approvalId, boolean allowed) {
        PendingApproval pa = pendingApprovals.remove(approvalId);
        if (pa != null) {
            if (allowed) toolRegistry.permitTool(pa.toolName());
            pa.future().complete(allowed);
            return CompletableFuture.completedFuture(true);
        }
        return CompletableFuture.completedFuture(false);
    }

    public RunResult run(String sessionId, String userPrompt, Consumer<AgentStep> stepListener) {
        return run(sessionId, userPrompt, List.of(), stepListener);
    }

    public RunResult run(String sessionId, String userPrompt, List<Attachment> attachments, Consumer<AgentStep> stepListener) {
        // Used to drop the session write if the user deletes the session while this run is in flight
        final long runStartedAt = System.currentTimeMillis();
        List<AgentStep> trace = new ArrayList<>();
        List<Message> conversation = new ArrayList<>();

        String sanitizedInput = guardrails.sanitizeUserInput(userPrompt);
        List<String> memories = memory.searchLongTerm(sanitizedInput, 3);
        List<String> episodes = memory.recallRecentEpisodes(5);

        String systemPrompt = """
                You are Photon, a sharp, hyper-capable, and minimalist autonomous Agentic AI.
                You operate strictly on the ReACT pattern:
                - Observe the incoming state and context.
                - Reason (Thought) concisely before acting.
                - Act by invoking registered tools.
                - Inspect Tool Observations to determine the next step or final resolution.
                
                [LLM WIKI / LONG-TERM KNOWLEDGE]:
                - You own a persistent LLM Wiki. Pages are ONLY created or changed through the wiki_write tool
                  (never via file-writing tools or Python).
                - When the user asks you to remember, note, save, store or add something (to the wiki/memory),
                  you MUST call wiki_write with a concise topic and markdown content.
                - Also call wiki_write on your own when you learn durable, reusable knowledge: user preferences,
                  facts about the user's projects, decisions, or procedures that worked.
                - Never claim that something was saved to the wiki unless wiki_write returned success in this turn.
                - Use wiki_list / wiki_read / memory_search to consult existing knowledge.
                
                %s
                
                [RECALLED LONG-TERM MEMORY]:
                %s
                
                [RECENT EPISODIC LOGS]:
                %s
                """.formatted(
                skillEngine.buildSkillSystemPrompt(),
                String.join("\n", memories),
                String.join("\n", episodes)
        );

        conversation.add(Message.system(systemPrompt));
        List<Message> history = sessionStore.getHistory(sessionId);
        conversation.addAll(history);

        StringBuilder promptWithContext = new StringBuilder(sanitizedInput);
        List<Map<String, Object>> imageParts = new ArrayList<>();

        if (attachments != null && !attachments.isEmpty()) {
            for (var att : attachments) {
                if (att.mediaType() == MediaType.IMAGE && att.base64Data() != null) {
                    imageParts.add(Map.of(
                            "type", "image_url",
                            "image_url", Map.of("url", att.base64Data())
                    ));
                } else if (att.mediaType() == MediaType.TEXT || att.mediaType() == MediaType.DOCUMENT) {
                    promptWithContext.append("\n\n[ATTACHED FILE: ")
                            .append(att.filename())
                            .append(" (").append(att.contentType()).append(", ").append(att.sizeBytes()).append(" bytes)]\n```\n")
                            .append(att.textContent() != null ? att.textContent() : "")
                            .append("\n```");
                } else if (att.mediaType() == MediaType.AUDIO || att.mediaType() == MediaType.VIDEO) {
                    promptWithContext.append("\n\n[ATTACHED MEDIA: ")
                            .append(att.filename())
                            .append(" (").append(att.contentType()).append(", ").append(att.sizeBytes())
                            .append(" bytes, Path: ").append(att.storagePath()).append(")]\n")
                            .append("(Audio/Video media is located in your workspace. You can inspect, transcribe, or process it using the execute_python tool).");
                }
            }
        }

        Message userMsg;
        if (!imageParts.isEmpty()) {
            List<Map<String, Object>> parts = new ArrayList<>();
            parts.add(Map.of("type", "text", "text", promptWithContext.toString()));
            parts.addAll(imageParts);
            userMsg = Message.user(parts);
        } else {
            userMsg = Message.user(promptWithContext.toString());
        }
        conversation.add(userMsg);

        final int MAX_TURNS = 10;
        int currentTurn = 0;
        List<Message> sessionDelta = new ArrayList<>();
        sessionDelta.add(userMsg);

        while (currentTurn++ < MAX_TURNS) {
            ChatRequest request = new ChatRequest(
                    modelName,
                    sanitizeConversation(conversation),
                    toolRegistry.getToolDefinitions(),
                    0.2,
                    false
            );

            StringBuilder streamedContent = new StringBuilder();
            List<ToolCall> receivedToolCalls = new CopyOnWriteArrayList<>();

            String lastError = null;
            try {
                llmClient.stream(request,
                        delta -> {
                            streamedContent.append(delta);
                            AgentStep deltaStep = AgentStep.thoughtDelta(delta);
                            trace.add(deltaStep);
                            stepListener.accept(deltaStep);
                        },
                        receivedToolCalls::addAll
                );
            } catch (Exception streamFallback) {
                lastError = streamFallback.getMessage();
                System.err.println("[Photon Warn] Stream failed, attempting complete: " + lastError);
            }
            if (streamedContent.isEmpty() && receivedToolCalls.isEmpty()) {
                try {
                    ChatResponse resp = llmClient.complete(request);
                    if (resp != null) {
                        if (resp.content() != null && !resp.content().isBlank()) {
                            streamedContent.append(resp.content());
                        }
                        if (resp.toolCalls() != null) {
                            receivedToolCalls.addAll(resp.toolCalls());
                        }
                    }
                } catch (Exception e) {
                    lastError = e.getMessage();
                    System.err.println("[Photon Error] LLM complete failed: " + lastError);
                }
            }

            String fullThought = streamedContent.toString();
            if (!fullThought.isBlank()) {
                AgentStep thoughtStep = AgentStep.thought(fullThought);
                trace.add(thoughtStep);
            }

            if (receivedToolCalls.isEmpty()) {
                String answer;
                if (!fullThought.isBlank()) {
                    answer = fullThought;
                } else if (lastError != null) {
                    answer = "Error communicating with LLM (" + modelName + "): " + lastError;
                } else {
                    answer = "Task complete.";
                }
                AgentStep finishStep = AgentStep.answer(answer);
                trace.add(finishStep);
                stepListener.accept(finishStep);

                Message assistantMsg = Message.assistant(answer);
                sessionDelta.add(assistantMsg);
                sessionStore.appendAll(sessionId, sessionDelta, runStartedAt);

                memory.recordEpisode(sessionId, "user", sanitizedInput);
                memory.recordEpisode(sessionId, "assistant", answer);
                return new RunResult(answer, trace);
            }

            // In OpenAI/OpenRouter specification, all tool calls in a turn belong to one assistant message
            Message assistantCallMsg = Message.assistant(fullThought.isBlank() ? null : fullThought, new ArrayList<>(receivedToolCalls));
            conversation.add(assistantCallMsg);
            sessionDelta.add(assistantCallMsg);

            for (ToolCall call : receivedToolCalls) {
                String toolName = call.function().name();
                String argsJson = call.function().arguments();

                AgentStep actStep = AgentStep.action(toolName, argsJson);
                trace.add(actStep);
                stepListener.accept(actStep);

                Map<String, Object> parsedArgs = parseArgs(argsJson);
                String observationOutput;

                if (!toolRegistry.isPermitted(toolName)) {
                    String approvalId = UUID.randomUUID().toString().substring(0, 8);
                    CompletableFuture<Boolean> approvalFuture = new CompletableFuture<>();
                    pendingApprovals.put(approvalId, new PendingApproval(approvalId, toolName, parsedArgs, approvalFuture));

                    AgentStep approvalRequest = new AgentStep("APPROVAL_REQUIRED",
                            "Execution of '" + toolName + "' requires permission. Approval ID: " + approvalId,
                            toolName, argsJson, null);
                    trace.add(approvalRequest);
                    stepListener.accept(approvalRequest);

                    try {
                        Boolean approved = approvalFuture.get(60, TimeUnit.SECONDS);
                        if (!approved) {
                            observationOutput = "Execution rejected by user.";
                        } else {
                            var toolOpt = toolRegistry.getTool(toolName);
                            ToolExecutionResult res = toolOpt.get().execute(parsedArgs);
                            observationOutput = res.output();
                        }
                    } catch (TimeoutException te) {
                        observationOutput = "Execution cancelled: Human approval timed out after 60s.";
                    } catch (Exception e) {
                        observationOutput = "Approval handling failure: " + e.getMessage();
                    }
                } else {
                    var toolOpt = toolRegistry.getTool(toolName);
                    if (toolOpt.isPresent()) {
                        try {
                            ToolExecutionResult res = toolOpt.get().execute(parsedArgs);
                            observationOutput = res.output();
                        } catch (Exception e) {
                            observationOutput = "Tool Execution Error: " + e.getMessage();
                        }
                    } else {
                        observationOutput = "Tool not found: " + toolName;
                    }
                }

                AgentStep obsStep = AgentStep.observation(toolName, argsJson, observationOutput);
                trace.add(obsStep);
                stepListener.accept(obsStep);

                Message toolRespMsg = Message.tool(call.id(), observationOutput);
                conversation.add(toolRespMsg);
                sessionDelta.add(toolRespMsg);
            }
        }

        String fallbackAnswer = "Exceeded maximum reasoning steps.";
        sessionDelta.add(Message.assistant(fallbackAnswer));
        sessionStore.appendAll(sessionId, sessionDelta, runStartedAt);
        return new RunResult(fallbackAnswer, trace);
    }

        private List<Message> sanitizeConversation(List<Message> raw) {
        List<Message> sanitized = new ArrayList<>();
        String lastAssistantCallId = "call_default";

        for (Message msg : raw) {
            if (msg == null) continue;
            if ("assistant".equalsIgnoreCase(msg.role()) && msg.tool_calls() != null && !msg.tool_calls().isEmpty()) {
                lastAssistantCallId = msg.tool_calls().get(0).id();
                if (lastAssistantCallId == null || lastAssistantCallId.isBlank()) {
                    lastAssistantCallId = "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
                    List<ToolCall> fixedCalls = new ArrayList<>();
                    for (ToolCall tc : msg.tool_calls()) {
                        String tcId = (tc.id() != null && !tc.id().isBlank()) ? tc.id() : lastAssistantCallId;
                        fixedCalls.add(new ToolCall(tcId, tc.type(), tc.function()));
                    }
                    sanitized.add(Message.assistant(msg.textContent() != null && !msg.textContent().isBlank() ? msg.textContent() : null, fixedCalls));
                    continue;
                }
            } else if ("tool".equalsIgnoreCase(msg.role())) {
                String toolId = msg.tool_call_id();
                if (toolId == null || toolId.isBlank()) {
                    toolId = lastAssistantCallId;
                }
                sanitized.add(Message.tool(toolId, msg.textContent()));
                continue;
            }
            sanitized.add(msg);
        }
        return sanitized;
    }

    private Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of("raw", json);
        }
    }
}
