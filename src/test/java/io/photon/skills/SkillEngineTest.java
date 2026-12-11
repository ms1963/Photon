package io.photon.skills;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class SkillEngineTest {

    @TempDir
    Path tempSkillsDir;

    private SkillEngine skillEngine;

    @BeforeEach
    void setUp() {
        skillEngine = new SkillEngine(tempSkillsDir);
    }

    @Test
    void builtinCodeReviewer_isRegisteredAndActive() {
        assertThat(skillEngine.listSkills()).anyMatch(s -> s.id().equals("code-reviewer"));
        String prompt = skillEngine.buildSkillSystemPrompt();
        assertThat(prompt).contains("SKILL ACTIVATED: Code Reviewer");
    }

    @Test
    void registerAndPermitCustomSkill() {
        SkillEngine.Skill skill = new SkillEngine.Skill(
                "sql-optimizer", "SQL Optimizer", "Optimizes slow SQL queries",
                List.of("read_file"), "Act as senior DBA.", true
        );
        skillEngine.registerSkill(skill);
        skillEngine.activateSkill("sql-optimizer");

        assertThat(skillEngine.isPermitted("sql-optimizer")).isFalse();
        assertThat(skillEngine.buildSkillSystemPrompt()).doesNotContain("Act as senior DBA.");

        skillEngine.permitSkill("sql-optimizer");
        assertThat(skillEngine.isPermitted("sql-optimizer")).isTrue();
        assertThat(skillEngine.buildSkillSystemPrompt()).contains("Act as senior DBA.");
    }

    @Test
    void loadSkillsFromDisk_loadsSkillMarkdownFiles() throws Exception {
        Files.writeString(tempSkillsDir.resolve("kubernetes-expert.skill.md"), "K8s manifest specialist prompt.");

        skillEngine.loadSkillsFromDisk(tempSkillsDir);
        assertThat(skillEngine.listSkills()).anyMatch(s -> s.id().equals("kubernetes-expert"));
    }
}
