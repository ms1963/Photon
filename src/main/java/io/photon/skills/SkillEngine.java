package io.photon.skills;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class SkillEngine {
    public record Skill(
            String id,
            String name,
            String description,
            List<String> requiredTools,
            String systemPromptAddition,
            boolean requiresPermission
    ) {}

    private final Map<String, Skill> skills = new ConcurrentHashMap<>();
    private final Set<String> activeSkills = ConcurrentHashMap.newKeySet();
    private final Set<String> permittedSkills = ConcurrentHashMap.newKeySet();

    public SkillEngine(Path skillsDirectory) {
        registerBuiltinSkill();
        loadSkillsFromDisk(skillsDirectory);
    }

    private void registerBuiltinSkill() {
        Skill codeReviewer = new Skill(
                "code-reviewer",
                "Automated Code Quality & Security Auditor",
                "Performs automated static analysis, identifies security vulnerabilities (CWE/OWASP), and outputs refactoring diffs.",
                List.of("read_file", "write_file", "list_dir"),
                """
                [SKILL ACTIVATED: Code Reviewer]
                When performing code reviews:
                1. Inspect the directory using list_dir and locate target source files.
                2. Read the source files using read_file.
                3. Examine architectural cohesion, resource leaks, race conditions, and injection.
                4. Present findings in a structured Markdown table:
                   | File | Line | Issue Severity | Description | Fix Recommendation |
                5. Provide a git-diff style block illustrating the refactored code.
                """,
                false
        );
        registerSkill(codeReviewer);
        activateSkill(codeReviewer.id());
    }

    public void registerSkill(Skill skill) {
        skills.put(skill.id(), skill);
    }

    public void activateSkill(String skillId) {
        if (skills.containsKey(skillId)) activeSkills.add(skillId);
    }

    public void permitSkill(String skillId) {
        permittedSkills.add(skillId);
    }

    public boolean isPermitted(String skillId) {
        Skill s = skills.get(skillId);
        if (s == null) return false;
        return !s.requiresPermission() || permittedSkills.contains(skillId);
    }

    public Collection<Skill> listSkills() { return skills.values(); }

    public String buildSkillSystemPrompt() {
        StringBuilder sb = new StringBuilder();
        for (String id : activeSkills) {
            Skill s = skills.get(id);
            if (s != null && isPermitted(id)) {
                sb.append("\n").append(s.systemPromptAddition()).append("\n");
            }
        }
        return sb.toString();
    }

    public void loadSkillsFromDisk(Path skillsDir) {
        if (!Files.exists(skillsDir)) return;
        try (var stream = Files.list(skillsDir)) {
            stream.filter(p -> p.toString().endsWith(".skill.md")).forEach(file -> {
                try {
                    String content = Files.readString(file);
                    String id = file.getFileName().toString().replace(".skill.md", "");
                    Skill skill = new Skill(id, id, "Custom external skill", List.of("read_file"), content, true);
                    registerSkill(skill);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
