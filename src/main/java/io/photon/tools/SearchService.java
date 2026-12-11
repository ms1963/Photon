package io.photon.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

public class SearchService {
    public interface SearchProvider {
        String name();
        boolean isAvailable();
        String search(String query, int maxResults) throws Exception;
    }

    private final List<SearchProvider> providers = new ArrayList<>();
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();

    public SearchService() {
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        registerProviders();
    }

    public SearchService(HttpClient httpClient) {
        this.httpClient = httpClient;
        registerProviders();
    }

    private void registerProviders() {
        // 1. Brave Search Provider
        providers.add(new SearchProvider() {
            private final String apiKey = System.getenv().getOrDefault("BRAVE_SEARCH_API_KEY", "");

            public String name() { return "Brave Search API"; }
            public boolean isAvailable() { return !apiKey.isBlank(); }
            public String search(String query, int maxResults) throws Exception {
                String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
                var req = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.search.brave.com/res/v1/web/search?q=" + encoded + "&count=" + maxResults))
                        .header("Accept", "application/json")
                        .header("X-Subscription-Token", apiKey)
                        .GET().build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode root = mapper.readTree(resp.body());
                    StringBuilder sb = new StringBuilder("Brave Search Results for '").append(query).append("':\n");
                    for (JsonNode item : root.path("web").path("results")) {
                        sb.append("- ").append(item.path("title").asText()).append(": ")
                          .append(item.path("description").asText()).append(" (")
                          .append(item.path("url").asText()).append(")\n");
                    }
                    return sb.toString();
                }
                throw new RuntimeException("Brave API failed with code: " + resp.statusCode());
            }
        });

        // 2. Tavily Search Provider
        providers.add(new SearchProvider() {
            private final String apiKey = System.getenv().getOrDefault("TAVILY_API_KEY", "");

            public String name() { return "Tavily Search API"; }
            public boolean isAvailable() { return !apiKey.isBlank(); }
            public String search(String query, int maxResults) throws Exception {
                Map<String, Object> body = Map.of("api_key", apiKey, "query", query, "max_results", maxResults);
                var req = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.tavily.com/search"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode root = mapper.readTree(resp.body());
                    StringBuilder sb = new StringBuilder("Tavily Search Results for '").append(query).append("':\n");
                    for (JsonNode res : root.path("results")) {
                        sb.append("- ").append(res.path("title").asText()).append(": ")
                          .append(res.path("content").asText()).append(" (")
                          .append(res.path("url").asText()).append(")\n");
                    }
                    return sb.toString();
                }
                throw new RuntimeException("Tavily API failed with code: " + resp.statusCode());
            }
        });

        // 3. Resilient DuckDuckGo HTML Fallback
        providers.add(new SearchProvider() {
            public String name() { return "DuckDuckGo HTML Fallback"; }
            public boolean isAvailable() { return true; }
            public String search(String query, int maxResults) throws Exception {
                String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
                var req = HttpRequest.newBuilder()
                        .uri(URI.create("https://html.duckduckgo.com/html/?q=" + encoded))
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
                        .GET().build();
                var resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                String cleaned = resp.body().replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                return "DuckDuckGo Web Search Results for '" + query + "':\n" + cleaned.substring(0, Math.min(2500, cleaned.length()));
            }
        });
    }

    public String search(String query, int maxResults) {
        for (SearchProvider p : providers) {
            if (p.isAvailable()) {
                try {
                    return p.search(query, maxResults);
                } catch (Exception e) {
                    System.err.println("Provider " + p.name() + " failed: " + e.getMessage() + ", trying next...");
                }
            }
        }
        return "Search failed: No providers available.";
    }
}
