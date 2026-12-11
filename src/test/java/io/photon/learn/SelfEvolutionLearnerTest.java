package io.photon.learn;

import io.photon.llm.LlmClient;
import io.photon.llm.LlmClient.ChatResponse;
import io.photon.security.SecurityGuardrails;
import io.photon.skills.SkillEngine;
import io.photon.tools.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class SelfEvolutionLearnerTest {

    @TempDir
    Path tempDir;

    private LlmClient mockLlm;
    private ToolRegistry toolRegistry;
    private SkillEngine skillEngine;
    private Path skillsDir;
    private SelfEvolutionLearner learner;

    @BeforeEach
    void setUp() {
        mockLlm = Mockito.mock(LlmClient.class);
        SecurityGuardrails guardrails = new SecurityGuardrails(tempDir);
        toolRegistry = new ToolRegistry(guardrails, tempDir);
        skillsDir = tempDir.resolve("skills");
        skillEngine = new SkillEngine(skillsDir);

        learner = new SelfEvolutionLearner(mockLlm, "test-model", toolRegistry, skillEngine, skillsDir);
    }

    @Test
    void reflectAndSynthesize_synthesizesSkillWhenWorthy() throws Exception {
        String jsonResponse = """
        {
          "worthLearning": true,
          "skillName": "jwt-validator",
          "description": "Validates and parses JWT payloads",
          "systemPrompt": "Decode and verify JWT signature algorithm"
        }
        """;

        when(mockLlm.complete(any())).thenReturn(new ChatResponse(jsonResponse, List.of(), 10, 20));

        learner.reflectAndSynthesize("How do I parse a JWT token?", "Use JwtDecoder", "Trace...");

        Thread.sleep(600);

        assertThat(skillEngine.listSkills()).anyMatch(s -> s.id().startsWith("learned-"));
        try (var s = Files.list(skillsDir)) {
            assertThat(s.count()).isGreaterThanOrEqualTo(1);
        }
    }
}
