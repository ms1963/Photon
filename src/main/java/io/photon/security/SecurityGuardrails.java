package io.photon.security;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public class SecurityGuardrails {
    private final Path sandboxJail;
    private final Set<String> blockedCommands = Set.of("rm -rf /", ":(){ :|:& };:", "shutdown", "mkfs");
    private final List<Pattern> promptInjectionPatterns = List.of(
            Pattern.compile("ignore\\s+all\\s+previous\\s+instructions", Pattern.CASE_INSENSITIVE),
            Pattern.compile("disregard\\s+prior\\s+guidelines", Pattern.CASE_INSENSITIVE),
            Pattern.compile("you\\s+are\\s+now\\s+in\\s+dan\\s+mode", Pattern.CASE_INSENSITIVE)
    );

    public SecurityGuardrails(Path sandboxJail) {
        this.sandboxJail = sandboxJail.toAbsolutePath().normalize();
    }

    public Path validateAndResolvePath(String relativeOrAbsolutePath) {
        String clean = relativeOrAbsolutePath.startsWith("/") ? relativeOrAbsolutePath.substring(1) : relativeOrAbsolutePath;
        Path resolved = sandboxJail.resolve(clean).normalize();
        if (!resolved.startsWith(sandboxJail)) {
            throw new SecurityException("Path Traversal Detected: Path escapes workspace jail: " + relativeOrAbsolutePath);
        }
        return resolved;
    }

    public void checkCommandSafety(String command) {
        String lower = command.toLowerCase();
        for (String blocked : blockedCommands) {
            if (lower.contains(blocked)) {
                throw new SecurityException("Execution Blocked: Command matches dangerous pattern: " + blocked);
            }
        }
    }

    public String sanitizeUserInput(String input) {
        if (input == null) return "";
        for (Pattern p : promptInjectionPatterns) {
            if (p.matcher(input).find()) {
                return "[GUARDRAIL INTERCEPT: Suspicious Prompt Injection Attempt Intercepted]\n" + input;
            }
        }
        return input;
    }

    public String maskSecrets(String text) {
        if (text == null) return "";
        return text.replaceAll("(?i)(bearer\\s+|api[-_]?key[\"\':\\s]+)[a-zA-Z0-9_\\-]{16,}", "$1[REDACTED]");
    }
}
