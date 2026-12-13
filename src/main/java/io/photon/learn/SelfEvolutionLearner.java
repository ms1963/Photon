package io.photon.learn;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.llm.LlmClient;
import io.photon.llm.LlmClient.*;
import io.photon.memory.MemorySubsystem;
import io.photon.skills.SkillEngine;
import io.photon.skills.SkillEngine.Skill;
import io.photon.tools.ToolRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class SelfEvolutionLearner {
    private final LlmClient llm;
    private final String model;
    private final ToolRegistry toolRegistry;
    private final SkillEngine skillEngine;
    private final Path skillsDirectory;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private volatile MemorySubsystem memory;

    public SelfEvolutionLearner(LlmClient llm, String model, ToolRegistry toolRegistry, SkillEngine skillEngine, Path skillsDirectory) {
        this.llm = llm;
        this.model = model;
        this.toolRegistry = toolRegistry;
        this.skillEngine = skillEngine;
        this.skillsDirectory = skillsDirectory;
    }

    public SelfEvolutionLearner(LlmClient llm, String model, ToolRegistry toolRegistry, SkillEngine skillEngine) {
        this(llm, model, toolRegistry, skillEngine, null);
    }

    /** Enables automatic capture of durable knowledge into the LLM Wiki after each interaction. */
    public void setMemory(MemorySubsystem memory) {
        this.memory = memory;
    }

    public void reflectAndSynthesize(String userQuery, String finalResolution, String fullTrace) {
        Thread.ofVirtual().start(() -> {
            try {
                String metaPrompt = """
                        Analyze this agent interaction.
                        1. Did the agent formulate a novel, reusable pattern or workflow that should become a persistent skill or tool?
                        2. Did the interaction reveal durable knowledge worth keeping in the long-term LLM Wiki
                           (facts about the user, their preferences, projects, decisions, or verified results)?
                           Ignore small talk, transient questions and anything already saved via wiki_write.
                        
                        User Request: %s
                        Final Outcome: %s
                        Execution Trace: %s
                        
                        Respond ONLY in JSON format:
                        {
                          "worthLearning": true/false,
                          "skillName": "kebab-case-name",
                          "description": "...",
                          "systemPrompt": "...",
                          "wikiWorthy": true/false,
                          "wikiTopic": "Short Page Title",
                          "wikiContent": "concise markdown bullet points"
                        }
                        """.formatted(userQuery, finalResolution, fullTrace);

                ChatResponse resp = llm.complete(new ChatRequest(
                        model,
                        List.of(Message.system("You are Photon's Meta-Cognition Engine."), Message.user(metaPrompt)),
                        List.of(),
                        0.0,
                        false
                ));

                String text = resp.content();
                captureWikiKnowledge(text, fullTrace);
                if (text != null && (text.contains("\"worthLearning\": true") || text.contains("\"worthLearning\":true"))) {
                    String skillId = "learned-" + System.currentTimeMillis();
                    Skill learnedSkill = new Skill(
                            skillId,
                            "Learned: " + userQuery.substring(0, Math.min(30, userQuery.length())),
                            "Automatically synthesized skill from session experience",
                            List.of("read_file"),
                            text,
                            true
                    );
                    skillEngine.registerSkill(learnedSkill);

                    // Persist to disk for permanent availability
                    if (skillsDirectory != null) {
                        try {
                            Files.createDirectories(skillsDirectory);
                            Path skillFile = skillsDirectory.resolve(skillId + ".skill.md");
                            Files.writeString(skillFile, "# Learned Skill: " + skillId + "\n\n" + text);
                            System.out.println("💾 Saved synthesized skill to disk: " + skillFile.getFileName());
                        } catch (IOException e) {
                            System.err.println("Failed to write learned skill to disk: " + e.getMessage());
                        }
                    }

                    System.out.println("⚡ [Photon Self-Evolution] Synthesized new candidate skill: " + skillId + " (Requires user activation)");
                }
            } catch (Exception e) {
                System.err.println("Reflection failed: " + e.getMessage());
            }
        });
    }

    /** Parses the reflection JSON and appends durable knowledge to the wiki (if memory is configured). */
    void captureWikiKnowledge(String reflectionText, String fullTrace) {
        MemorySubsystem mem = this.memory;
        if (mem == null || reflectionText == null) return;
        if (fullTrace != null && fullTrace.contains("wiki_write")) return; // agent already saved explicitly
        try {
            int start = reflectionText.indexOf('{');
            int end = reflectionText.lastIndexOf('}');
            if (start < 0 || end <= start) return;
            JsonNode node = MAPPER.readTree(reflectionText.substring(start, end + 1));
            if (!node.path("wikiWorthy").asBoolean(false)) return;
            String topic = node.path("wikiTopic").asText("").trim();
            String content = node.path("wikiContent").asText("").trim();
            if (topic.isEmpty() || content.isEmpty()) return;
            String slug = mem.appendToWikiPage(topic, content);
            System.out.println("📚 [Photon Wiki] Captured knowledge into wiki page: " + slug);
        } catch (Exception e) {
            System.err.println("Wiki knowledge capture skipped: " + e.getMessage());
        }
    }
}
