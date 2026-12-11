package io.photon.security;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

public class PythonSandboxRunner {
    public record ExecutionResult(String output, int exitCode, boolean timedOut) {}

    private final Path sandboxJail;
    private final Duration timeout;
    private final int maxOutputBytes;
    private final SecurityGuardrails guardrails;

    public PythonSandboxRunner(Path sandboxJail, SecurityGuardrails guardrails, Duration timeout, int maxOutputBytes) {
        this.sandboxJail = sandboxJail;
        this.guardrails = guardrails;
        this.timeout = timeout != null ? timeout : Duration.ofSeconds(30);
        this.maxOutputBytes = maxOutputBytes > 0 ? maxOutputBytes : 100_000;
    }

    public PythonSandboxRunner(Path sandboxJail, SecurityGuardrails guardrails) {
        this(sandboxJail, guardrails, Duration.ofSeconds(30), 100_000);
    }

    public ExecutionResult run(String pythonCode) throws Exception {
        guardrails.checkCommandSafety(pythonCode);

        // Disallow dangerous system manipulation in untrusted script
        String lower = pythonCode.toLowerCase();
        if (lower.contains("import os") && (lower.contains("os.system") || lower.contains("os.popen") || lower.contains("os.kill"))) {
            throw new SecurityException("Restricted execution: os system/popen calls are blocked.");
        }
        if (lower.contains("import subprocess") || lower.contains("from subprocess")) {
            throw new SecurityException("Restricted execution: subprocess spawning is blocked.");
        }

        File tempScript = File.createTempFile("photon_sandbox_", ".py", sandboxJail.toFile());
        try {
            Files.writeString(tempScript.toPath(), pythonCode);

            ProcessBuilder pb = new ProcessBuilder("python3", tempScript.getName());
            pb.directory(sandboxJail.toFile());

            // Isolate environment variables
            Map<String, String> env = pb.environment();
            env.clear();
            String pathEnv = System.getenv("PATH");
            if (pathEnv != null) env.put("PATH", pathEnv);
            env.put("PYTHONUNBUFFERED", "1");
            env.put("PYTHONDONTWRITEBYTECODE", "1");

            pb.redirectErrorStream(true);
            Process proc = pb.start();

            // Close stdin immediately
            proc.getOutputStream().close();

            ExecutorService ioPool = Executors.newSingleThreadExecutor();
            Future<String> readFuture = ioPool.submit(() -> {
                try (InputStream is = proc.getInputStream()) {
                    byte[] buffer = new byte[4096];
                    StringBuilder sb = new StringBuilder();
                    int read;
                    int total = 0;
                    while ((read = is.read(buffer)) != -1) {
                        total += read;
                        if (total <= maxOutputBytes) {
                            sb.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                        } else {
                            sb.append("\n[Output truncated at limit]");
                            break;
                        }
                    }
                    return sb.toString();
                }
            });

            boolean completed = proc.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!completed) {
                proc.destroyForcibly();
                readFuture.cancel(true);
                ioPool.shutdownNow();
                return new ExecutionResult("Execution timed out (" + timeout.getSeconds() + "s limit).", -1, true);
            }

            String output = "";
            try {
                output = readFuture.get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {}
            ioPool.shutdown();

            return new ExecutionResult(output.isBlank() ? "[Script completed with no output]" : output, proc.exitValue(), false);
        } finally {
            try { Files.deleteIfExists(tempScript.toPath()); } catch (Exception ignored) {}
        }
    }
}
