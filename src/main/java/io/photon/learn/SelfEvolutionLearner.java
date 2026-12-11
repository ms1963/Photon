package io.photon.learn;

import io.photon.llm.LlmClient;
import io.photon.llm.LlmClient.*;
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

    public void reflectAndSynthesize(String userQuery, String finalResolution, String fullTrace) {
        Thread.ofVirtual().start(() -> {
            try {
                String metaPrompt = """
                        Analyze this agent interaction. Did the agent formulate a novel, reusable pattern or workflow
                        that should become a persistent skill or tool?
                        
                        User Request: %s
                        Final Outcome: %s
                        Execution Trace: %s
                        
                        Respond ONLY in JSON format:
                        {
                          "worthLearning": true/false,
                          "skillName": "kebab-case-name",
                          "description": "...",
                          "systemPrompt": "..."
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
}
