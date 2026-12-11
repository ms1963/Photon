package io.photon.llm;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public interface LlmClient {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record Message(
            @com.fasterxml.jackson.annotation.JsonProperty("role") String role,
            @com.fasterxml.jackson.annotation.JsonProperty("content") Object content,
            @com.fasterxml.jackson.annotation.JsonProperty("tool_calls") List<ToolCall> tool_calls,
            @com.fasterxml.jackson.annotation.JsonProperty("tool_call_id") String tool_call_id
    ) {
        public Message {
            if ("tool".equalsIgnoreCase(role) && (tool_call_id == null || tool_call_id.isBlank())) {
                tool_call_id = "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            }
        }

        public static Message user(String content) { return new Message("user", content, null, null); }
        public static Message user(List<Map<String, Object>> parts) { return new Message("user", parts, null, null); }
        public static Message assistant(String content) { return new Message("assistant", content, null, null); }
        public static Message assistant(String content, List<ToolCall> toolCalls) { return new Message("assistant", content, toolCalls, null); }
        public static Message system(String content) { return new Message("system", content, null, null); }
        public static Message tool(String toolCallId, String content) { return new Message("tool", content, null, (toolCallId != null && !toolCallId.isBlank()) ? toolCallId : "call_default"); }

        public String textContent() {
            if (content == null) return "";
            if (content instanceof String s) return s;
            if (content instanceof List<?> list) {
                StringBuilder sb = new StringBuilder();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> map) {
                        Object text = map.get("text");
                        if (text != null) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(text);
                        }
                    }
                }
                return sb.toString();
            }
            return content.toString();
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record ToolCall(
            @com.fasterxml.jackson.annotation.JsonProperty("id") String id,
            @com.fasterxml.jackson.annotation.JsonProperty("type") String type,
            @com.fasterxml.jackson.annotation.JsonProperty("function") FunctionCall function
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record FunctionCall(
            @com.fasterxml.jackson.annotation.JsonProperty("name") String name,
            @com.fasterxml.jackson.annotation.JsonProperty("arguments") String arguments
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ToolDefinition(String type, FunctionSpec function) {
        public static ToolDefinition of(String name, String description, Map<String, Object> parameters) {
            return new ToolDefinition("function", new FunctionSpec(name, description, parameters));
        }
    }
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record FunctionSpec(String name, String description, Map<String, Object> parameters) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ChatRequest(
            String model,
            List<Message> messages,
            List<ToolDefinition> tools,
            Double temperature,
            Boolean stream
    ) {}

    record ChatResponse(String content, List<ToolCall> toolCalls, int promptTokens, int completionTokens) {}

    ChatResponse complete(ChatRequest request);
    void stream(ChatRequest request, Consumer<String> deltaConsumer, Consumer<List<ToolCall>> toolConsumer);

    static LlmClient create(String provider, String baseUrl, String apiKey) {
        return new OpenAiCompatibleClient(provider, baseUrl, apiKey);
    }
}

class OpenAiCompatibleClient implements LlmClient {
    private final String provider;
    private final String baseUrl;
    private final String apiKey;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;

    public OpenAiCompatibleClient(String provider, String baseUrl, String apiKey) {
        this.provider = provider.toLowerCase();
        String b = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if ("openrouter".equals(this.provider) && !b.contains("/v1")) {
            b = b + "/v1";
        }
        this.baseUrl = b;
        this.apiKey = apiKey != null ? apiKey : "";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        this.mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Override
    public ChatResponse complete(ChatRequest request) {
        try {
            String url = baseUrl.contains("/v1") ? baseUrl + "/chat/completions" : baseUrl + "/api/chat";
            if ("ollama".equals(provider) && !baseUrl.contains("/v1")) {
                url = baseUrl + "/v1/chat/completions";
            }

            String body = mapper.writeValueAsString(request);
            var reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(3))
                    .POST(HttpRequest.BodyPublishers.ofString(body));

            if (!apiKey.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
            }
            if ("openrouter".equals(provider)) {
                reqBuilder.header("HTTP-Referer", "https://photon.local");
                reqBuilder.header("X-Title", "Photon Agentic AI");
            }

            var resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 400) {
                throw new RuntimeException("LLM call failed [" + resp.statusCode() + "]: " + resp.body());
            }

            var root = mapper.readTree(resp.body());
            var messageNode = root.path("choices").get(0).path("message");
            String content = messageNode.path("content").asText("");

            List<ToolCall> toolCalls = new ArrayList<>();
            if (messageNode.has("tool_calls")) {
                for (var tcNode : messageNode.get("tool_calls")) {
                    toolCalls.add(new ToolCall(
                            tcNode.path("id").asText(),
                            tcNode.path("type").asText("function"),
                            new FunctionCall(
                                    tcNode.path("function").path("name").asText(),
                                    tcNode.path("function").path("arguments").asText()
                            )
                    ));
                }
            }
            return new ChatResponse(content, toolCalls,
                    root.path("usage").path("prompt_tokens").asInt(0),
                    root.path("usage").path("completion_tokens").asInt(0));
        } catch (Exception e) {
            throw new RuntimeException("Inference error: " + e.getMessage(), e);
        }
    }

    @Override
    public void stream(ChatRequest request, Consumer<String> deltaConsumer, Consumer<List<ToolCall>> toolConsumer) {
        try {
            String url = baseUrl.contains("/v1") ? baseUrl + "/chat/completions" : baseUrl + "/v1/chat/completions";
            ChatRequest streamReq = new ChatRequest(request.model(), request.messages(), request.tools(), request.temperature(), true);
            String body = mapper.writeValueAsString(streamReq);

            var reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(body));

            if (!apiKey.isBlank()) reqBuilder.header("Authorization", "Bearer " + apiKey);
            if ("openrouter".equals(provider)) {
                reqBuilder.header("HTTP-Referer", "https://photon.local");
                reqBuilder.header("X-Title", "Photon Agentic AI");
            }

            Map<Integer, String> toolCallIds = new ConcurrentHashMap<>();
            Map<Integer, String> toolCallNames = new ConcurrentHashMap<>();
            Map<Integer, StringBuilder> toolCallArgs = new ConcurrentHashMap<>();

            var resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofLines());
            if (resp.statusCode() >= 400) {
                String errBody = resp.body().collect(java.util.stream.Collectors.joining("\n"));
                throw new RuntimeException("LLM stream call failed [" + resp.statusCode() + "]: " + errBody);
            }
            resp.body().forEach(line -> {
                String trimmed = line.trim();
                if (trimmed.startsWith("data:") && !trimmed.contains("[DONE]")) {
                    String jsonPayload = trimmed.substring(5).trim();
                    if (!jsonPayload.isEmpty()) {
                        try {
                            JsonNode node = mapper.readTree(jsonPayload);
                            JsonNode choices = node.path("choices");
                            if (choices.isArray() && choices.size() > 0) {
                                JsonNode delta = choices.get(0).path("delta");
                                if (delta.has("content") && !delta.get("content").isNull()) {
                                    String c = delta.get("content").asText("");
                                    if (!c.isEmpty()) {
                                        deltaConsumer.accept(c);
                                    }
                                }
                                if (delta.has("tool_calls")) {
                                    for (JsonNode tc : delta.get("tool_calls")) {
                                        int idx = tc.path("index").asInt(0);
                                        if (tc.has("id")) toolCallIds.put(idx, tc.get("id").asText());
                                        if (tc.has("function")) {
                                            JsonNode fn = tc.get("function");
                                            if (fn.has("name")) toolCallNames.put(idx, fn.get("name").asText());
                                            if (fn.has("arguments")) {
                                                toolCallArgs.computeIfAbsent(idx, k -> new StringBuilder()).append(fn.get("arguments").asText());
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
            });

            if (!toolCallNames.isEmpty()) {
                List<ToolCall> accumulated = new ArrayList<>();
                for (var entry : toolCallNames.entrySet()) {
                    int idx = entry.getKey();
                    String id = toolCallIds.getOrDefault(idx, "call_" + idx);
                    String name = entry.getValue();
                    String args = toolCallArgs.containsKey(idx) ? toolCallArgs.get(idx).toString() : "{}";
                    accumulated.add(new ToolCall(id, "function", new FunctionCall(name, args)));
                }
                toolConsumer.accept(accumulated);
            } else {
                toolConsumer.accept(List.of());
            }
        } catch (Exception e) {
            throw new RuntimeException("Stream error: " + e.getMessage(), e);
        }
    }
}
