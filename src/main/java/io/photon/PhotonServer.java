package io.photon;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.photon.channels.DiscordChannel;
import io.photon.channels.EmailChannel;
import io.photon.channels.SlackChannel;
import io.photon.channels.TelegramChannel;
import io.photon.engine.ReActAgentEngine;
import io.photon.engine.SessionConversationStore;
import io.photon.learn.SelfEvolutionLearner;
import io.photon.llm.LlmClient;
import io.photon.memory.EmbeddingModel;
import io.photon.memory.MemorySubsystem;
import io.photon.multimodal.AttachmentManager;
import io.photon.schedule.DelegatedTaskScheduler;
import io.photon.security.AuthSecurityFilter;
import io.photon.security.PythonSandboxRunner;
import io.photon.security.SecurityGuardrails;
import io.photon.skills.SkillEngine;
import io.photon.tools.SearchService;
import io.photon.tools.ToolRegistry;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

public class PhotonServer {
    private static final int PORT = 8080;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public static void main(String[] args) throws Exception {
        System.out.println("Starting Photon Agent Platform (Java 21+ Virtual Threads enabled)...");

        Path photonHome = Path.of(System.getProperty("user.home"), ".photon");
        Files.createDirectories(photonHome);

        Path workspace = Path.of("./workspace").toAbsolutePath().normalize();
        Files.createDirectories(workspace);

        Map<String, String> envMap = new HashMap<>(System.getenv());
        Path envFile = Path.of("./.env");
        if (Files.exists(envFile)) {
            for (String line : Files.readAllLines(envFile)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) continue;
                int eq = line.indexOf('=');
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (v.length() >= 2 && v.charAt(0) == '"' && v.charAt(v.length() - 1) == '"') { v = v.substring(1, v.length() - 1); }
                envMap.putIfAbsent(k, v);
            }
        }

        String provider = envMap.getOrDefault("LLM_PROVIDER", "openai");
        String baseUrl = envMap.getOrDefault("LLM_BASE_URL", "https://api.openai.com");
        String apiKey = envMap.getOrDefault("LLM_API_KEY", "");
        String modelName = envMap.getOrDefault("LLM_MODEL", "gpt-4o");

        LlmClient llmClient = LlmClient.create(provider, baseUrl, apiKey);
        SecurityGuardrails guardrails = new SecurityGuardrails(workspace);
        PythonSandboxRunner sandboxRunner = new PythonSandboxRunner(workspace, guardrails);
        SearchService searchService = new SearchService();
        ToolRegistry toolRegistry = new ToolRegistry(guardrails, workspace, sandboxRunner, searchService);

        Path pluginsDir = Path.of("./plugins");
        if (Files.exists(pluginsDir)) {
            toolRegistry.loadDynamicTools(pluginsDir);
        }

        Path skillsDir = photonHome.resolve("skills");
        SkillEngine skillEngine = new SkillEngine(skillsDir);
        skillEngine.loadSkillsFromDisk(skillsDir);

        EmbeddingModel embeddingModel = EmbeddingModel.of(provider, baseUrl, apiKey, "text-embedding-3-small");
        MemorySubsystem memory = new MemorySubsystem(photonHome.resolve("memory"), embeddingModel);
        toolRegistry.registerMemoryTools(memory);
        SessionConversationStore sessionStore = new SessionConversationStore(photonHome.resolve("sessions"));
        AttachmentManager attachmentManager = new AttachmentManager(workspace.resolve("attachments"));

        ReActAgentEngine engine = new ReActAgentEngine(
                llmClient, modelName, toolRegistry, skillEngine, memory, guardrails, sessionStore
        );

        SelfEvolutionLearner learner = new SelfEvolutionLearner(llmClient, modelName, toolRegistry, skillEngine, skillsDir);
        learner.setMemory(memory);
        DelegatedTaskScheduler scheduler = new DelegatedTaskScheduler(engine, photonHome.resolve("tasks.json"));
        toolRegistry.registerSchedulerTools(scheduler);

        // Initialize Channels
        TelegramChannel telegramChannel = new TelegramChannel(envMap.getOrDefault("TELEGRAM_BOT_TOKEN", ""), engine);
        EmailChannel emailChannel = new EmailChannel(
                envMap.getOrDefault("EMAIL_HOST", ""),
                envMap.getOrDefault("EMAIL_USER", ""),
                envMap.getOrDefault("EMAIL_PASS", ""),
                engine
        );
        DiscordChannel discordChannel = new DiscordChannel(envMap.getOrDefault("DISCORD_BOT_TOKEN", ""), engine);
        SlackChannel slackChannel = new SlackChannel(
                envMap.getOrDefault("SLACK_BOT_TOKEN", ""),
                envMap.getOrDefault("SLACK_APP_TOKEN", ""),
                engine
        );

        telegramChannel.startPolling();
        emailChannel.startPolling();
        discordChannel.startListening();
        slackChannel.startListening();

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        // Java 27 lightweight virtual threads for high concurrency across sessions
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        AuthSecurityFilter authFilter = new AuthSecurityFilter();

        // 1. Root UI Handler
        server.createContext("/", exchange -> {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/") || path.equals("/index.html")) {
                    try (InputStream is = PhotonServer.class.getResourceAsStream("/web/index.html")) {
                        if (is != null) {
                            byte[] html = is.readAllBytes();
                            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
                            exchange.sendResponseHeaders(200, html.length);
                            try (OutputStream os = exchange.getResponseBody()) { os.write(html); }
                            return;
                        }
                    }
                }
            }
            sendJson(exchange, 404, Map.of("error", "Not Found"));
        });

        // 2. Auth status endpoint
        var authStatusContext = server.createContext("/api/auth/status", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            sendJson(exchange, 200, Map.of(
                    "authRequired", authFilter.isAuthEnabled()
            ));
        });

        // 3. Multi-Session Management Endpoints
        var sessionsContext = server.createContext("/api/sessions", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 200, sessionStore.listSessions());
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                Map<String, Object> req = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() {});
                String title = (String) req.getOrDefault("title", "New Session");
                String newId = sessionStore.createSession(title);
                sendJson(exchange, 200, Map.of("sessionId", newId, "title", title));
            } else {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            }
        });
        sessionsContext.getFilters().add(authFilter);

        var sessionDetailContext = server.createContext("/api/sessions/", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String id = path.substring(path.lastIndexOf('/') + 1);
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                var history = sessionStore.getHistory(id);
                sendJson(exchange, 200, Map.of("sessionId", id, "history", history));
            } else if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                boolean deleted = sessionStore.clearSession(id);
                attachmentManager.deleteSessionAttachments(id);
                sendJson(exchange, 200, Map.of("sessionId", id, "deleted", deleted));
            } else {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            }
        });
        sessionDetailContext.getFilters().add(authFilter);

        // 4. Multimodal Upload Endpoint
        var uploadContext = server.createContext("/api/upload", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }
            try {
                Map<String, Object> req = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() {});
                String sessionId = (String) req.getOrDefault("sessionId", "default");
                String filename = (String) req.getOrDefault("filename", "upload.bin");
                String mimeType = (String) req.getOrDefault("mimeType", "application/octet-stream");
                String base64Data = (String) req.getOrDefault("dataBase64", "");

                // Enforce 25 MB max upload limit (base64 length ~35MB)
                if (base64Data != null && base64Data.length() > 35_000_000) {
                    sendJson(exchange, 413, Map.of("error", "Payload Too Large: Maximum upload size is 25 MB"));
                    return;
                }

                byte[] rawData = (base64Data != null && !base64Data.isBlank())
                        ? Base64.getDecoder().decode(base64Data)
                        : new byte[0];

                if (rawData.length > 25 * 1024 * 1024) {
                    sendJson(exchange, 413, Map.of("error", "Payload Too Large: Maximum upload size is 25 MB"));
                    return;
                }

                var att = attachmentManager.storeAttachment(sessionId, filename, rawData, mimeType);
                sendJson(exchange, 200, att.toMap());
            } catch (SecurityException se) {
                sendJson(exchange, 400, Map.of("error", "Security error: " + se.getMessage()));
            } catch (Exception e) {
                sendJson(exchange, 400, Map.of("error", "Upload failed: " + e.getMessage()));
            }
        });
        uploadContext.getFilters().add(authFilter);

        // 5. Attachment File Fetch Endpoint
        server.createContext("/api/attachments/", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String id = path.substring(path.lastIndexOf('/') + 1);
            var opt = attachmentManager.getAttachment(id);
            if (opt.isPresent()) {
                var att = opt.get();
                if (Files.exists(att.storagePath())) {
                    byte[] bytes = Files.readAllBytes(att.storagePath());
                    exchange.getResponseHeaders().set("Content-Type", att.contentType());
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
                    return;
                }
            }
            sendJson(exchange, 404, Map.of("error", "Attachment not found"));
        });

        // 6. SSE Stream Endpoint with Multi-Session & Multi-Modal Support
        var streamContext = server.createContext("/api/agent/stream", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, Object> payload = MAPPER.readValue(body, new TypeReference<>() {});
            String prompt = (String) payload.getOrDefault("prompt", "");
            String sessionId = (String) payload.getOrDefault("sessionId", UUID.randomUUID().toString());
            
            List<String> attachmentIds = new ArrayList<>();
            Object rawAttIds = payload.get("attachmentIds");
            if (rawAttIds instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null) attachmentIds.add(item.toString());
                }
            }

            List<AttachmentManager.Attachment> attachments = new ArrayList<>();
            for (String aid : attachmentIds) {
                attachmentManager.getAttachment(aid).ifPresent(attachments::add);
            }

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.getResponseHeaders().set("Connection", "keep-alive");
            exchange.sendResponseHeaders(200, 0);

            OutputStream os = exchange.getResponseBody();
            PrintWriter writer = new PrintWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8), true);

            try {
                var runResult = engine.run(sessionId, prompt, attachments, step -> {
                    try {
                        String eventData = MAPPER.writeValueAsString(step);
                        writer.print("data: " + eventData + "\n\n");
                        writer.flush();
                    } catch (Exception ignored) {}
                });

                learner.reflectAndSynthesize(prompt, runResult.finalAnswer(), runResult.trace().toString());
                writer.print("data: [DONE]\n\n");
                writer.flush();
            } catch (Exception e) {
                try {
                    String errData = MAPPER.writeValueAsString(Map.of("type", "ERROR", "error", e.getMessage()));
                    writer.print("data: " + errData + "\n\n");
                    writer.flush();
                } catch (Exception ignored) {}
            } finally {
                exchange.close();
            }
        });
        streamContext.getFilters().add(authFilter);

        // 7. HITL Approval Endpoint
        var approvalContext = server.createContext("/api/approval", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                return;
            }
            Map<String, Object> payload = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() {});
            String approvalId = (String) payload.get("approvalId");
            Boolean approved = (Boolean) payload.get("approved");

            boolean success = engine.submitApproval(approvalId, Boolean.TRUE.equals(approved)).join();
            sendJson(exchange, 200, Map.of("success", success));
        });
        approvalContext.getFilters().add(authFilter);

        // 8. Tools & Permissions Endpoint
        var toolsContext = server.createContext("/api/tools", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                List<Map<String, Object>> toolsInfo = new ArrayList<>();
                for (var tool : toolRegistry.getAllTools()) {
                    toolsInfo.add(Map.of(
                            "name", tool.name(),
                            "description", tool.description(),
                            "requiresPermission", tool.requiresPermission(),
                            "permitted", toolRegistry.isPermitted(tool.name())
                    ));
                }
                sendJson(exchange, 200, toolsInfo);
            } else if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                Map<String, Object> req = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() {});
                String toolName = (String) req.get("tool");
                Boolean permitted = (Boolean) req.get("permitted");
                if (Boolean.TRUE.equals(permitted)) {
                    toolRegistry.permitTool(toolName);
                } else {
                    toolRegistry.revokeTool(toolName);
                }
                sendJson(exchange, 200, Map.of("tool", toolName, "permitted", toolRegistry.isPermitted(toolName)));
            } else {
                sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
            }
        });
        toolsContext.getFilters().add(authFilter);

        // 9. Wiki & Memory Explorer Endpoint
        var wikiContext = server.createContext("/api/wiki", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            try {
                String method = exchange.getRequestMethod().toUpperCase();
                String topicParam = queryParam(exchange.getRequestURI().getRawQuery(), "topic");
                if ("GET".equals(method)) {
                    if (topicParam != null && !topicParam.isBlank()) {
                        var contentOpt = memory.readWikiPage(topicParam);
                        if (contentOpt.isPresent()) {
                            sendJson(exchange, 200, Map.of("topic", topicParam, "content", contentOpt.get()));
                        } else {
                            sendJson(exchange, 404, Map.of("error", "Topic not found"));
                        }
                    } else {
                        sendJson(exchange, 200, Map.of(
                                "topics", memory.listWikiTopics(),
                                "recentEpisodes", memory.recallRecentEpisodes(5),
                                "workingMemory", memory.snapshotWorking()
                        ));
                    }
                } else if ("POST".equals(method) || "PUT".equals(method)) {
                    var json = MAPPER.readTree(exchange.getRequestBody());
                    String topic = json.path("topic").asText("");
                    String content = json.path("content").asText("");
                    String mode = json.path("mode").asText("PUT".equals(method) ? "replace" : "append");
                    if (topic.isBlank() || content.isBlank()) {
                        sendJson(exchange, 400, Map.of("error", "topic and content are required"));
                        return;
                    }
                    String slug = "replace".equalsIgnoreCase(mode)
                            ? memory.updateWikiPage(topic, content)
                            : memory.appendToWikiPage(topic, content);
                    sendJson(exchange, 200, Map.of("status", "ok", "topic", slug));
                } else if ("DELETE".equals(method)) {
                    if (topicParam == null || topicParam.isBlank()) {
                        sendJson(exchange, 400, Map.of("error", "topic parameter is required"));
                        return;
                    }
                    sendJson(exchange, 200, Map.of("topic", topicParam, "deleted", memory.deleteWikiPage(topicParam)));
                } else {
                    sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                }
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, Map.of("error", String.valueOf(e.getMessage())));
            } catch (Exception e) {
                System.err.println("Error in /api/wiki: " + e.getMessage());
                sendJson(exchange, 500, Map.of("error", e.getMessage() != null ? e.getMessage() : "Internal server error"));
            }
        });
        wikiContext.getFilters().add(authFilter);

        // 10. Channel Status Monitor Endpoint
        var channelStatusContext = server.createContext("/api/channels/status", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            sendJson(exchange, 200, Map.of(
                    "channels", List.of(
                            Map.of("id", "web", "name", "Web UI / SSE", "status", "ONLINE", "type", "DIRECT_HTTP"),
                            Map.of("id", "telegram", "name", "Telegram Bot", "status", telegramChannel.isEnabled() ? "ONLINE" : "STANDBY", "type", "POLLING"),
                            Map.of("id", "email", "name", "Email Agent", "status", emailChannel.isEnabled() ? "ONLINE" : "STANDBY", "type", "IMAP_SMTP"),
                            Map.of("id", "discord", "name", "Discord Gateway", "status", discordChannel.isEnabled() ? "ONLINE" : "STANDBY", "type", "GATEWAY"),
                            Map.of("id", "slack", "name", "Slack Events", "status", slackChannel.isEnabled() ? "ONLINE" : "STANDBY", "type", "EVENTS_API")
                    )
            ));
        });
        channelStatusContext.getFilters().add(authFilter);

        
        // 11. Scheduled Tasks API Endpoint
        var tasksContext = server.createContext("/api/tasks", exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }

            try {
                String method = exchange.getRequestMethod().toUpperCase();
                if ("GET".equals(method)) {
                    sendJson(exchange, 200, Map.of("tasks", scheduler.listTasks()));
                } else if ("POST".equals(method)) {
                    String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    var jsonNode = MAPPER.readTree(reqBody);

                    // Check if triggering an existing task
                    String action = jsonNode.path("action").asText("");
                    if ("trigger".equalsIgnoreCase(action)) {
                        String taskId = jsonNode.path("id").asText("");
                        if (taskId.isBlank()) {
                            sendJson(exchange, 400, Map.of("error", "Task id is required to trigger"));
                            return;
                        }
                        boolean triggered = scheduler.triggerNow(taskId);
                        if (triggered) {
                            sendJson(exchange, 200, Map.of("status", "ok", "message", "Task triggered", "id", taskId));
                        } else {
                            sendJson(exchange, 404, Map.of("error", "Task not found with id: " + taskId));
                        }
                        return;
                    }

                    String prompt = jsonNode.path("prompt").asText("");
                    String type = jsonNode.path("type").asText("one_off");
                    String desc = jsonNode.path("description").asText("");

                    if (prompt.isBlank()) {
                        sendJson(exchange, 400, Map.of("error", "Prompt is required"));
                        return;
                    }

                    if ("one_off".equalsIgnoreCase(type)) {
                        String dtStr = jsonNode.path("datetime").asText("");
                        if (dtStr.isBlank()) {
                            sendJson(exchange, 400, Map.of("error", "datetime is required for one_off task"));
                            return;
                        }
                        var runAt = io.photon.schedule.DelegatedTaskScheduler.parseDatetime(dtStr);
                        String taskId = scheduler.scheduleOneOff(prompt, runAt, desc.isBlank() ? dtStr : desc);
                        sendJson(exchange, 200, Map.of("status", "ok", "id", taskId, "runAt", runAt.toString()));
                    } else if ("recurring".equalsIgnoreCase(type)) {
                        String recStr = jsonNode.path("recurrence").asText("");
                        if (recStr.isBlank()) {
                            sendJson(exchange, 400, Map.of("error", "recurrence is required for recurring task"));
                            return;
                        }
                        String cronExpr = io.photon.schedule.DelegatedTaskScheduler.parseCronOrRecurrence(recStr);
                        String cronId = scheduler.schedulePeriodic(prompt, cronExpr, desc.isBlank() ? recStr : desc);
                        sendJson(exchange, 200, Map.of("status", "ok", "id", cronId, "cron", cronExpr));
                    } else {
                        sendJson(exchange, 400, Map.of("error", "type must be 'one_off' or 'recurring'"));
                    }
                } else if ("DELETE".equals(method)) {
                    String query = exchange.getRequestURI().getQuery();
                    String taskId = null;
                    if (query != null && query.contains("id=")) {
                        taskId = query.substring(query.indexOf("id=") + 3);
                        int amp = taskId.indexOf('&');
                        if (amp >= 0) taskId = taskId.substring(0, amp);
                    }
                    if (taskId == null || taskId.isBlank()) {
                        try {
                            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                            var jsonNode = MAPPER.readTree(reqBody);
                            taskId = jsonNode.path("id").asText("");
                        } catch (Exception ignored) {}
                    }
                    if (taskId != null && !taskId.isBlank()) {
                        boolean cancelled = scheduler.cancelTask(taskId.trim());
                        sendJson(exchange, 200, Map.of("status", "ok", "cancelled", cancelled, "id", taskId));
                    } else {
                        sendJson(exchange, 400, Map.of("error", "id parameter is required"));
                    }
                } else {
                    sendJson(exchange, 405, Map.of("error", "Method Not Allowed"));
                }
            } catch (Exception e) {
                System.err.println("Error in /api/tasks: " + e.getMessage());
                try {
                    sendJson(exchange, 500, Map.of("error", e.getMessage() != null ? e.getMessage() : "Internal server error"));
                } catch (Exception ignored) {}
            }
        });
        tasksContext.getFilters().add(authFilter);

        // Register Graceful JVM Shutdown Hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Initiating graceful shutdown of Photon Agent Platform...");
            try {
                scheduler.shutdown();
                telegramChannel.stop();
                emailChannel.stop();
                server.stop(1);
                System.out.println("Photon Agent Platform shut down cleanly.");
            } catch (Exception e) {
                System.err.println("Shutdown error: " + e.getMessage());
            }
        }, "photon-shutdown-hook"));

        server.start();
        System.out.println("Photon Agent Platform online -> http://localhost:" + PORT);
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key");
    }

    /** Returns the URL-decoded value of a query parameter, or null if absent. */
    static String queryParam(String rawQuery, String name) {
        if (rawQuery == null || rawQuery.isEmpty()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            if (key.equals(name)) {
                String value = eq >= 0 ? pair.substring(eq + 1) : "";
                return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void sendJson(HttpExchange exchange, int status, Object data) throws IOException {
        addCorsHeaders(exchange);
        byte[] bytes = MAPPER.writeValueAsBytes(data);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
    }
}
