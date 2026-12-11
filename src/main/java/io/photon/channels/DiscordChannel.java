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

public class DiscordChannel {
    private final ReActAgentEngine engine;
    private final String botToken;
    private final String channelId;
    private final String webhookUrl;
    private final HttpClient httpClient;
    private final ObjectMapper mapper;
    private final ScheduledExecutorService scheduler;

    public DiscordChannel(ReActAgentEngine engine) {
        this(engine,
                System.getenv().getOrDefault("DISCORD_BOT_TOKEN", ""),
                System.getenv().getOrDefault("DISCORD_CHANNEL_ID", ""),
                System.getenv().getOrDefault("DISCORD_WEBHOOK_URL", "")
        );
    }

    public DiscordChannel(String botToken, ReActAgentEngine engine) {
        this(engine,
                botToken != null && !botToken.isBlank() ? botToken : System.getenv().getOrDefault("DISCORD_BOT_TOKEN", ""),
                System.getenv().getOrDefault("DISCORD_CHANNEL_ID", ""),
                System.getenv().getOrDefault("DISCORD_WEBHOOK_URL", "")
        );
    }

    public DiscordChannel(ReActAgentEngine engine, String botToken, String channelId, String webhookUrl) {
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
            System.out.println("Discord channel standby (DISCORD_BOT_TOKEN or DISCORD_WEBHOOK_URL not configured).");
            return;
        }
        System.out.println("Discord channel initialized.");
    }

    public String handleIncomingMessage(String senderId, String messageText) {
        if (messageText == null || messageText.isBlank()) return "";
        String sessionId = "discord-" + (senderId != null ? senderId : "channel");
        var result = engine.run(sessionId, messageText, step -> {});
        return result.finalAnswer();
    }

    public boolean postMessage(String content) {
        if (!isEnabled()) return false;
        try {
            if (!webhookUrl.isEmpty()) {
                String payload = mapper.writeValueAsString(Map.of("content", content));
                var req = HttpRequest.newBuilder()
                        .uri(URI.create(webhookUrl))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                return resp.statusCode() >= 200 && resp.statusCode() < 300;
            } else if (!botToken.isEmpty() && !channelId.isEmpty()) {
                String url = "https://discord.com/api/v10/channels/" + channelId + "/messages";
                String payload = mapper.writeValueAsString(Map.of("content", content));
                var req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bot " + botToken)
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                return resp.statusCode() >= 200 && resp.statusCode() < 300;
            }
        } catch (Exception e) {
            System.err.println("Discord post failed: " + e.getMessage());
        }
        return false;
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
