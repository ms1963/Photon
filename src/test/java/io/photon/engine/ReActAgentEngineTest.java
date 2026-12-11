package io.photon.engine;

import io.photon.llm.LlmClient;
import io.photon.llm.LlmClient.*;
import io.photon.memory.MemorySubsystem;
import io.photon.security.SecurityGuardrails;
import io.photon.skills.SkillEngine;
import io.photon.multimodal.AttachmentManager;
import io.photon.tools.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class ReActAgentEngineTest {

    @TempDir
    Path tempDir;

    private LlmClient mockLlm;
    private ToolRegistry toolRegistry;
    private SkillEngine skillEngine;
    private MemorySubsystem memory;
    private SecurityGuardrails guardrails;
    private SessionConversationStore sessionStore;
    private ReActAgentEngine engine;

    @BeforeEach
    void setUp() {
        mockLlm = Mockito.mock(LlmClient.class);
        guardrails = new SecurityGuardrails(tempDir);
        toolRegistry = new ToolRegistry(guardrails, tempDir);
        skillEngine = new SkillEngine(tempDir.resolve("skills"));
        memory = new MemorySubsystem(tempDir);
        sessionStore = new SessionConversationStore(tempDir.resolve("sessions"));

        engine = new ReActAgentEngine(mockLlm, "test-model", toolRegistry, skillEngine, memory, guardrails, sessionStore);
    }

    @Test
    void run_directAnswerWithoutTools_completesInOneTurn() {
        when(mockLlm.complete(any())).thenReturn(
                new ChatResponse("Here is the solution.", List.of(), 10, 5)
        );

        List<ReActAgentEngine.AgentStep> steps = new ArrayList<>();
        var result = engine.run("session-1", "Explain photon", steps::add);

        assertThat(result.finalAnswer()).isEqualTo("Here is the solution.");
        assertThat(steps).anyMatch(s -> s.type().equals("ANSWER"));
    }

    @Test
    void run_invokesToolAndReachesResolution() {
        ToolCall tc = new ToolCall("call_1", "function", new FunctionCall("write_file", "{\"path\":\"test.txt\",\"content\":\"abc\"}"));
        ChatResponse respTurn1 = new ChatResponse("I will write the file.", List.of(tc), 10, 10);
        ChatResponse respTurn2 = new ChatResponse("File written successfully.", List.of(), 15, 8);

        when(mockLlm.complete(any())).thenReturn(respTurn1, respTurn2);

        List<ReActAgentEngine.AgentStep> steps = new ArrayList<>();
        var result = engine.run("session-2", "Write abc to test.txt", steps::add);

        assertThat(result.finalAnswer()).isEqualTo("File written successfully.");
        assertThat(steps).anyMatch(s -> s.type().equals("ACTION") && s.toolName().equals("write_file"));
        assertThat(steps).anyMatch(s -> s.type().equals("OBSERVATION"));
    }

    @Test
    void submitApproval_unknownId_returnsFalse() {
        var future = engine.submitApproval("non-existent-id", true);
        assertThat(future.join()).isFalse();
    }

    @Test
    void run_withAttachments_passesContextToModel() {
        when(mockLlm.complete(any())).thenReturn(
                new ChatResponse("Analysis of the attached diagram completed.", List.of(), 15, 10)
        );

        var att = new AttachmentManager.Attachment(
                "att_1", "session-multi", "chart.png", "image/png",
                AttachmentManager.MediaType.IMAGE, 1024, tempDir.resolve("chart.png"),
                "data:image/png;base64,iVBORw0KGgo=", null
        );

        List<ReActAgentEngine.AgentStep> steps = new ArrayList<>();
        var result = engine.run("session-multi", "What does this show?", List.of(att), steps::add);

        assertThat(result.finalAnswer()).contains("Analysis of the attached diagram completed");
    }
}
