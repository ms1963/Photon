package io.photon.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.*;

class PythonSandboxRunnerTest {

    @TempDir
    Path tempSandbox;

    private PythonSandboxRunner runner;
    private SecurityGuardrails guardrails;

    @BeforeEach
    void setUp() {
        guardrails = new SecurityGuardrails(tempSandbox);
        runner = new PythonSandboxRunner(tempSandbox, guardrails, Duration.ofSeconds(5), 10_000);
    }

    @Test
    void run_basicPythonExecution_success() throws Exception {
        var res = runner.run("print('Photon Sandbox OK')");
        assertThat(res.output().trim()).isEqualTo("Photon Sandbox OK");
        assertThat(res.exitCode()).isEqualTo(0);
        assertThat(res.timedOut()).isFalse();
    }

    @Test
    void run_blockedSystemImports_throwsSecurityException() {
        assertThatThrownBy(() -> runner.run("import os\nos.system('ls')"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Restricted execution");

        assertThatThrownBy(() -> runner.run("import subprocess\nsubprocess.Popen(['ls'])"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void run_syntaxError_capturesNonZeroExit() throws Exception {
        var res = runner.run("def foo( broken");
        assertThat(res.exitCode()).isNotEqualTo(0);
        assertThat(res.output()).contains("SyntaxError");
    }
}
