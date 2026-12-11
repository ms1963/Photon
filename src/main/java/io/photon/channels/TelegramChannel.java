package io.photon.channels;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.engine.ReActAgentEngine;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;

public class TelegramChannel implements Runnable {
    private final String botToken;
    private final ReActAgentEngine engine;
    private final HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private long lastUpdateId = 0;
    private volatile boolean running = false;
    private Thread pollerThread;

    public TelegramChannel(ReActAgentEngine engine) {
        this(System.getenv().getOrDefault("TELEGRAM_BOT_TOKEN", ""), engine);
    }

    public TelegramChannel(String botToken, ReActAgentEngine engine) {
        this.botToken = botToken != null ? botToken.trim() : "";
        this.engine = engine;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    }

    public boolean isEnabled() {
        return !botToken.isEmpty();
    }

    public synchronized void startPolling() {
        if (!isEnabled()) {
            System.out.println("Telegram Channel standby (TELEGRAM_BOT_TOKEN not configured).");
            return;
        }
        if (running) return;
        running = true;
        pollerThread = Thread.ofVirtual().name("telegram-poller").start(this);
        System.out.println("Telegram Channel active (Long-polling enabled).");
    }

    public synchronized void stop() {
        running = false;
        if (pollerThread != null) {
            pollerThread.interrupt();
        }
    }

    public String handleIncomingMessage(long chatId, String text) {
        if (text == null || text.isBlank()) return "";
        var result = engine.run("tg-" + chatId, text, step -> {});
        return result.finalAnswer();
    }

    @Override
    public void run() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                String url = "https://api.telegram.org/bot" + botToken + "/getUpdates?offset=" + (lastUpdateId + 1) + "&timeout=25";
                var req = HttpRequest.newBuilder().uri(URI.create(url)).GET().timeout(Duration.ofSeconds(35)).build();
                var resp = client.send(req, HttpResponse.BodyHandlers.ofString());

                if (resp.statusCode() == 200) {
                    JsonNode root = mapper.readTree(resp.body());
                    if (root.path("ok").asBoolean(false)) {
                        for (JsonNode update : root.path("result")) {
                            lastUpdateId = update.path("update_id").asLong();
                            if (update.has("message") && update.get("message").has("text")) {
                                long chatId = update.get("message").get("chat").get("id").asLong();
                                String text = update.get("message").get("text").asText();

                                Thread.ofVirtual().start(() -> {
                                    String answer = handleIncomingMessage(chatId, text);
                                    sendReply(chatId, answer);
                                });
                            }
                        }
                    }
                }
            } catch (InterruptedException ie) {
                break;
            } catch (Exception e) {
                try { Thread.sleep(3000); } catch (InterruptedException ignored) { break; }
            }
        }
    }

    public boolean sendReply(long chatId, String message) {
        if (!isEnabled()) return false;
        try {
            String url = "https://api.telegram.org/bot" + botToken + "/sendMessage";
            String body = mapper.writeValueAsString(java.util.Map.of("chat_id", chatId, "text", message));
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var resp = client.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() >= 200 && resp.statusCode() < 300;
        } catch (Exception e) {
            return false;
        }
    }
}
