package io.photon.channels;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.engine.ReActAgentEngine;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

public class SlackChannel {
    private final ReActAgentEngine engine;
    private final String botToken;
    private final String channelId;
    private final String webhookUrl;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final ScheduledExecutorService scheduler;

    public SlackChannel(ReActAgentEngine engine) {
        this(engine,
                System.getenv().getOrDefault("SLACK_BOT_TOKEN", ""),
                System.getenv().getOrDefault("SLACK_CHANNEL_ID", ""),
                System.getenv().getOrDefault("SLACK_WEBHOOK_URL", "")
        );
    }

    public SlackChannel(String botToken, String appToken, ReActAgentEngine engine) {
        this(engine,
                botToken != null && !botToken.isBlank() ? botToken : System.getenv().getOrDefault("SLACK_BOT_TOKEN", ""),
                System.getenv().getOrDefault("SLACK_CHANNEL_ID", ""),
                System.getenv().getOrDefault("SLACK_WEBHOOK_URL", "")
        );
    }

    public SlackChannel(ReActAgentEngine engine, String botToken, String channelId, String webhookUrl) {
        this.engine = engine;
        this.botToken = botToken != null ? botToken.trim() : "";
        this.channelId = channelId != null ? channelId.trim() : "";
        this.webhookUrl = webhookUrl != null ? webhookUrl.trim() : "";
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.mapper = new ObjectMapper();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    }

    public boolean isEnabled() {
        return !botToken.isEmpty() || !webhookUrl.isEmpty();
    }

    public void startListening() {
        if (!isEnabled()) {
            System.out.println("Slack channel standby (SLACK_BOT_TOKEN or SLACK_WEBHOOK_URL not configured).");
            return;
        }
        System.out.println("Slack channel initialized.");
    }

    public String handleIncomingMessage(String channel, String messageText) {
        if (messageText == null || messageText.isBlank()) return "";
        String sessionId = "slack-" + (channel != null ? channel : "general");
        var result = engine.run(sessionId, messageText, step -> {});
        return result.finalAnswer();
    }

    public boolean postMessage(String text) {
        if (!isEnabled()) return false;
        try {
            if (!webhookUrl.isEmpty()) {
                String payload = mapper.writeValueAsString(Map.of("text", text));
                var req = HttpRequest.newBuilder()
                        .uri(URI.create(webhookUrl))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                return resp.statusCode() >= 200 && resp.statusCode() < 300;
            } else if (!botToken.isEmpty() && !channelId.isEmpty()) {
                String url = "https://slack.com/api/chat.postMessage";
                String payload = mapper.writeValueAsString(Map.of("channel", channelId, "text", text));
                var req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Content-Type", "application/json; charset=utf-8")
                        .header("Authorization", "Bearer " + botToken)
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                return resp.statusCode() >= 200 && resp.statusCode() < 300;
            }
        } catch (Exception e) {
            System.err.println("Slack post failed: " + e.getMessage());
        }
        return false;
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
