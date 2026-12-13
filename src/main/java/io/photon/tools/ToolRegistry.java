package io.photon.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.llm.LlmClient.ToolDefinition;
import io.photon.security.PythonSandboxRunner;
import io.photon.security.SecurityGuardrails;

import javax.script.ScriptEngine;
import javax.script.ScriptEngineManager;
import java.awt.Desktop;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

public class ToolRegistry {
    public record ToolExecutionResult(String output, boolean isError, boolean requiresUserApproval) {}

    public interface AgentTool {
        String name();
        String description();
        Map<String, Object> parameterSchema();
        boolean requiresPermission();
        ToolExecutionResult execute(Map<String, Object> arguments) throws Exception;
    }

    private final Map<String, AgentTool> tools = new ConcurrentHashMap<>();
    private final Set<String> permittedTools = ConcurrentHashMap.newKeySet();
    private final SecurityGuardrails guardrails;
    private final Path currentDir;
    private final PythonSandboxRunner pythonRunner;
    private final SearchService searchService;
    private final ObjectMapper mapper = new ObjectMapper();

    public ToolRegistry(SecurityGuardrails guardrails, Path initialDir, PythonSandboxRunner pythonRunner, SearchService searchService) {
        this.guardrails = guardrails;
        this.currentDir = initialDir;
        this.pythonRunner = pythonRunner != null ? pythonRunner : new PythonSandboxRunner(initialDir, guardrails);
        this.searchService = searchService != null ? searchService : new SearchService();
        registerBuiltins();
    }

    public ToolRegistry(SecurityGuardrails guardrails, Path initialDir) {
        this(guardrails, initialDir, null, null);
    }

    public void registerTool(AgentTool tool) {
        tools.put(tool.name(), tool);
    }

    public void permitTool(String name) {
        permittedTools.add(name);
    }

    public void revokeTool(String name) {
        permittedTools.remove(name);
    }

    public boolean isPermitted(String name) {
        AgentTool t = tools.get(name);
        if (t == null) return false;
        return !t.requiresPermission() || permittedTools.contains(name);
    }

    public Collection<AgentTool> getAllTools() {
        return Collections.unmodifiableCollection(tools.values());
    }

    public Optional<AgentTool> getTool(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    public List<ToolDefinition> getToolDefinitions() {
        return tools.values().stream()
                .map(t -> ToolDefinition.of(t.name(), t.description(), t.parameterSchema()))
                .toList();
    }

    private void registerBuiltins() {
        registerTool(new AgentTool() {
            public String name() { return "read_file"; }
            public String description() { return "Read the content of a text file within the workspace."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string", "description", "Relative path to file")), "required", List.of("path"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                Path p = guardrails.validateAndResolvePath((String) args.get("path"));
                if (!Files.exists(p)) return new ToolExecutionResult("File not found: " + args.get("path"), true, false);
                return new ToolExecutionResult(Files.readString(p), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "write_file"; }
            public String description() { return "Overwrite or write content to a file."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of(
                        "path", Map.of("type", "string"),
                        "content", Map.of("type", "string")), "required", List.of("path", "content"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                Path p = guardrails.validateAndResolvePath((String) args.get("path"));
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                Files.writeString(p, (String) args.get("content"));
                return new ToolExecutionResult("Successfully wrote " + args.get("path"), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "create_file"; }
            public String description() { return "Create a new empty file."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string")), "required", List.of("path"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                Path p = guardrails.validateAndResolvePath((String) args.get("path"));
                if (Files.exists(p)) return new ToolExecutionResult("File already exists: " + args.get("path"), true, false);
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                Files.createFile(p);
                return new ToolExecutionResult("Created file: " + args.get("path"), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "open_file"; }
            public String description() { return "Open file with the host system viewer."; }
            public boolean requiresPermission() { return true; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string")), "required", List.of("path"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                Path p = guardrails.validateAndResolvePath((String) args.get("path"));
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                    Desktop.getDesktop().open(p.toFile());
                    return new ToolExecutionResult("Opened " + p.getFileName() + " in default viewer.", false, false);
                }
                return new ToolExecutionResult("File verified at: " + p, false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "list_dir"; }
            public String description() { return "List files and directories in a given path."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string", "default", ".")), "required", List.of());
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String sub = (String) args.getOrDefault("path", ".");
                Path p = guardrails.validateAndResolvePath(sub);
                if (!Files.isDirectory(p)) return new ToolExecutionResult("Not a directory: " + sub, true, false);
                List<String> entries = new ArrayList<>();
                try (var s = Files.list(p)) {
                    s.forEach(entry -> entries.add((Files.isDirectory(entry) ? "[DIR] " : "[FILE] ") + entry.getFileName()));
                }
                return new ToolExecutionResult(String.join("\n", entries), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "change_dir"; }
            public String description() { return "Validate existence of target directory."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string")), "required", List.of("path"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                Path p = guardrails.validateAndResolvePath((String) args.get("path"));
                if (!Files.isDirectory(p)) return new ToolExecutionResult("Directory does not exist: " + args.get("path"), true, false);
                return new ToolExecutionResult("Switched context to: " + p.getFileName(), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "web_fetch"; }
            public String description() { return "Fetch the text content of a public HTTP/HTTPS URL."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("url", Map.of("type", "string")), "required", List.of("url"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String urlStr = (String) args.get("url");
                HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
                var req = HttpRequest.newBuilder().uri(URI.create(urlStr)).header("User-Agent", "PhotonAgent/1.0").GET().build();
                var resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                String body = resp.body().replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                return new ToolExecutionResult(body.substring(0, Math.min(4000, body.length())), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "web_search"; }
            public String description() { return "Query the web for live search results using multi-provider fallback."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")), "required", List.of("query"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String q = (String) args.get("query");
                String result = searchService.search(q, 5);
                return new ToolExecutionResult(result, false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "execute_python"; }
            public String description() { return "Execute a Python script in a hardened sandboxed runner."; }
            public boolean requiresPermission() { return true; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of("code", Map.of("type", "string")), "required", List.of("code"));
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String code = (String) args.get("code");
                var runRes = pythonRunner.run(code);
                return new ToolExecutionResult(runRes.output(), runRes.exitCode() != 0 || runRes.timedOut(), false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "calculate_expression"; }
            public String description() { return "Evaluates mathematical expressions safely in the sandboxed runner."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of("expr", Map.of("type", "string", "description", "Math expression, e.g. 2 + 2 or math.sqrt(16)")),
                        "required", List.of("expr")
                );
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String expr = (String) args.get("expr");
                if (expr == null || expr.isBlank()) {
                    return new ToolExecutionResult("Empty expression", true, false);
                }
                var runRes = pythonRunner.run("import math\nprint(" + expr + ")");
                return new ToolExecutionResult(
                        runRes.exitCode() == 0 ? "Evaluated " + expr + " = " + runRes.output().trim() : "Calculation error: " + runRes.output().trim(),
                        runRes.exitCode() != 0 || runRes.timedOut(),
                        false
                );
            }
        });
    }

    public void loadDynamicTools(Path pluginsDir) {
        if (!Files.exists(pluginsDir)) return;
        try (var s = Files.list(pluginsDir)) {
            s.filter(p -> p.toString().endsWith(".groovy")).forEach(path -> {
                try {
                    String script = Files.readString(path);
                    ScriptEngine engine = new ScriptEngineManager().getEngineByName("groovy");
                    if (engine != null) {
                        Object toolObj = engine.eval(script);
                        if (toolObj instanceof AgentTool dynTool) {
                            registerTool(dynTool);
                            System.out.println("Loaded dynamic runtime tool: " + dynTool.name());
                        }
                    }
                } catch (Throwable t) {
                    System.err.println("Notice: Dynamic Groovy plugin " + path.getFileName() + 
                            " bypassed on JDK " + System.getProperty("java.version") + " (" + t.getMessage() + ")");
                }
            });
        } catch (IOException ignored) {}
    }

    public void registerSchedulerTools(io.photon.schedule.DelegatedTaskScheduler scheduler) {
        if (scheduler == null) return;

        registerTool(new AgentTool() {
            public String name() { return "schedule_task"; }
            public String description() {
                return "Schedule an autonomous agent task to execute either once at a user-defined datetime (e.g. '2026-12-15 13:00' or '+4h') "
                        + "or periodically on a recurring schedule (e.g. 'from 13.00 every 4 hours', 'every 2 hours', 'daily at 09:00', or standard cron).";
            }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "prompt", Map.of("type", "string", "description", "The instruction/prompt for Photon to execute when the task runs"),
                                "type", Map.of("type", "string", "enum", List.of("one_off", "recurring"), "description", "Schedule type: 'one_off' or 'recurring'"),
                                "datetime", Map.of("type", "string", "description", "For one_off: ISO datetime string ('2026-12-15 13:00') or relative offset ('+4h', '+30m', '+1d')"),
                                "recurrence", Map.of("type", "string", "description", "For recurring: natural phrase ('from 13.00 every 4 hours', 'daily at 09:00') or 5-part cron ('0 1,5,9,13,17,21 * * *')"),
                                "description", Map.of("type", "string", "description", "Optional human-readable label for this schedule")
                        ),
                        "required", List.of("prompt", "type")
                );
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String prompt = (String) args.get("prompt");
                String type = (String) args.get("type");
                String desc = (String) args.get("description");
                if (prompt == null || prompt.isBlank()) {
                    return new ToolExecutionResult("Error: prompt is required to schedule a task.", true, false);
                }

                if ("one_off".equalsIgnoreCase(type)) {
                    String dtStr = (String) args.get("datetime");
                    if (dtStr == null || dtStr.isBlank()) {
                        return new ToolExecutionResult("Error: 'datetime' is required for one_off task (e.g. '2026-12-15 13:00' or '+4h').", true, false);
                    }
                    try {
                        java.time.Instant runAt = io.photon.schedule.DelegatedTaskScheduler.parseDatetime(dtStr);
                        String taskId = scheduler.scheduleOneOff(prompt, runAt, desc != null ? desc : dtStr);
                        return new ToolExecutionResult(
                                "Successfully scheduled one-off task [" + taskId + "] to run at " + runAt + ". Prompt: '" + prompt + "'",
                                false, false
                        );
                    } catch (Exception e) {
                        return new ToolExecutionResult("Failed to schedule one-off task: " + e.getMessage(), true, false);
                    }
                } else if ("recurring".equalsIgnoreCase(type)) {
                    String recStr = (String) args.get("recurrence");
                    if (recStr == null || recStr.isBlank()) {
                        return new ToolExecutionResult("Error: 'recurrence' is required for recurring task (e.g. 'from 13.00 every 4 hours' or '0 9 * * *').", true, false);
                    }
                    try {
                        String cronExpr = io.photon.schedule.DelegatedTaskScheduler.parseCronOrRecurrence(recStr);
                        String cronId = scheduler.schedulePeriodic(prompt, cronExpr, desc != null ? desc : recStr);
                        return new ToolExecutionResult(
                                "Successfully scheduled recurring task [" + cronId + "] with cron '" + cronExpr + "' (" + (desc != null ? desc : recStr) + "). Prompt: '" + prompt + "'",
                                false, false
                        );
                    } catch (Exception e) {
                        return new ToolExecutionResult("Failed to schedule recurring task: " + e.getMessage(), true, false);
                    }
                } else {
                    return new ToolExecutionResult("Error: type must be 'one_off' or 'recurring'.", true, false);
                }
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "list_scheduled_tasks"; }
            public String description() { return "List all active one-off and periodic scheduled delegated tasks."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                var list = scheduler.listTasks();
                if (list.isEmpty()) {
                    return new ToolExecutionResult("No scheduled tasks currently active.", false, false);
                }
                StringBuilder sb = new StringBuilder("Active Scheduled Tasks (" + list.size() + "):\n");
                for (var t : list) {
                    sb.append("- [").append(t.id()).append("] ");
                    if (t.isOneOff()) {
                        sb.append("ONE-OFF: runAt=").append(t.runAt()).append(" (executed=").append(t.executed()).append(")");
                    } else {
                        sb.append("RECURRING: cron='").append(t.scheduleExpr()).append("'");
                    }
                    if (t.description() != null && !t.description().isBlank()) {
                        sb.append(" [").append(t.description()).append("]");
                    }
                    sb.append(" Prompt: \"").append(t.prompt()).append("\"\n");
                }
                return new ToolExecutionResult(sb.toString().trim(), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "cancel_scheduled_task"; }
            public String description() { return "Cancel an existing scheduled delegated task by its ID (e.g. 'task-123456' or 'cron-123456')."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "task_id", Map.of("type", "string", "description", "The task ID to cancel")
                        ),
                        "required", List.of("task_id")
                );
            }
            public ToolExecutionResult execute(Map<String, Object> args) throws Exception {
                String taskId = (String) args.get("task_id");
                if (taskId == null || taskId.isBlank()) {
                    return new ToolExecutionResult("Error: task_id is required.", true, false);
                }
                boolean cancelled = scheduler.cancelTask(taskId.trim());
                if (cancelled) {
                    return new ToolExecutionResult("Successfully cancelled scheduled task: " + taskId, false, false);
                } else {
                    return new ToolExecutionResult("Task not found or already cancelled: " + taskId, true, false);
                }
            }
        });
    }

    /**
     * Registers tools that let the agent read and write its persistent LLM Wiki (long-term knowledge base).
     * Without these the model has no way to persist knowledge and tends to hallucinate that a page was saved.
     */
    public void registerMemoryTools(io.photon.memory.MemorySubsystem memory) {
        if (memory == null) return;

        registerTool(new AgentTool() {
            public String name() { return "wiki_write"; }
            public String description() {
                return "Save knowledge to Photon's persistent LLM Wiki (long-term memory shown in the Wiki panel). "
                        + "Use this whenever the user asks to remember, note, save or add something to the wiki, and to record durable facts, "
                        + "preferences, decisions or learned procedures. mode='append' (default) adds to an existing page, mode='replace' overwrites it.";
            }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "topic", Map.of("type", "string", "description", "Short page title, e.g. 'User Preferences' or 'Project Photon'"),
                                "content", Map.of("type", "string", "description", "Markdown content to store on the page"),
                                "mode", Map.of("type", "string", "enum", List.of("append", "replace"), "description", "append (default) or replace")
                        ),
                        "required", List.of("topic", "content")
                );
            }
            public ToolExecutionResult execute(Map<String, Object> args) {
                String topic = args.get("topic") == null ? null : String.valueOf(args.get("topic"));
                String content = args.get("content") == null ? null : String.valueOf(args.get("content"));
                String mode = args.get("mode") == null ? "append" : String.valueOf(args.get("mode"));
                if (topic == null || topic.isBlank()) return new ToolExecutionResult("Error: 'topic' is required.", true, false);
                if (content == null || content.isBlank()) return new ToolExecutionResult("Error: 'content' is required.", true, false);
                try {
                    String slug = "replace".equalsIgnoreCase(mode)
                            ? memory.updateWikiPage(topic, content)
                            : memory.appendToWikiPage(topic, content);
                    return new ToolExecutionResult("Wiki page '" + slug + "' saved (" + ("replace".equalsIgnoreCase(mode) ? "replaced" : "appended") + ").", false, false);
                } catch (Exception e) {
                    return new ToolExecutionResult("Failed to write wiki page: " + e.getMessage(), true, false);
                }
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "wiki_read"; }
            public String description() { return "Read a page from Photon's persistent LLM Wiki by topic."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of("topic", Map.of("type", "string", "description", "Page topic or slug")),
                        "required", List.of("topic")
                );
            }
            public ToolExecutionResult execute(Map<String, Object> args) {
                String topic = args.get("topic") == null ? "" : String.valueOf(args.get("topic"));
                return memory.readWikiPage(topic)
                        .map(c -> new ToolExecutionResult(c, false, false))
                        .orElseGet(() -> new ToolExecutionResult("No wiki page found for topic: " + topic, true, false));
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "wiki_list"; }
            public String description() { return "List all pages in Photon's persistent LLM Wiki."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() { return Map.of("type", "object", "properties", Map.of()); }
            public ToolExecutionResult execute(Map<String, Object> args) {
                var topics = memory.listWikiTopics();
                return new ToolExecutionResult(topics.isEmpty() ? "The wiki is empty." : "Wiki pages: " + String.join(", ", topics), false, false);
            }
        });

        registerTool(new AgentTool() {
            public String name() { return "memory_search"; }
            public String description() { return "Semantic search over Photon's long-term memory (wiki pages and past episodes)."; }
            public boolean requiresPermission() { return false; }
            public Map<String, Object> parameterSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of("query", Map.of("type", "string", "description", "What to look for")),
                        "required", List.of("query")
                );
            }
            public ToolExecutionResult execute(Map<String, Object> args) {
                String query = args.get("query") == null ? "" : String.valueOf(args.get("query"));
                var hits = memory.searchLongTerm(query, 5);
                return new ToolExecutionResult(hits.isEmpty() ? "No matching memories." : String.join("\n", hits), false, false);
            }
        });
    }

}
