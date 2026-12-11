package io.photon.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

public interface EmbeddingModel {
    float[] embed(String text);

    static EmbeddingModel of(String provider, String baseUrl, String apiKey, String modelName) {
        if ("remote".equalsIgnoreCase(provider) || "openai".equalsIgnoreCase(provider) || "openrouter".equalsIgnoreCase(provider)) {
            return new RemoteEmbeddingModel(baseUrl, apiKey, modelName != null ? modelName : "text-embedding-3-small");
        }
        return new LocalSemanticEmbeddingModel();
    }
}

class RemoteEmbeddingModel implements EmbeddingModel {
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final HttpClient client;
    private final ObjectMapper mapper;
    private final LocalSemanticEmbeddingModel fallback = new LocalSemanticEmbeddingModel();

    public RemoteEmbeddingModel(String baseUrl, String apiKey, String model) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey != null ? apiKey : "";
        this.model = model;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.mapper = new ObjectMapper();
    }

    @Override
    public float[] embed(String text) {
        if (apiKey.isBlank()) {
            return fallback.embed(text);
        }
        try {
            String url = baseUrl.contains("/v1") ? baseUrl + "/embeddings" : baseUrl + "/v1/embeddings";
            Map<String, Object> req = Map.of("model", model, "input", text);
            String body = mapper.writeValueAsString(req);

            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = client.send(httpReq, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode root = mapper.readTree(resp.body());
                JsonNode data = root.path("data").get(0).path("embedding");
                if (data.isArray()) {
                    float[] vec = new float[data.size()];
                    for (int i = 0; i < data.size(); i++) {
                        vec[i] = (float) data.get(i).asDouble();
                    }
                    return normalize(vec);
                }
            }
        } catch (Exception ignored) {}
        return fallback.embed(text);
    }

    private float[] normalize(float[] v) {
        double norm = 0.0;
        for (float val : v) norm += val * val;
        norm = Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < v.length; i++) v[i] = (float) (v[i] / norm);
        }
        return v;
    }
}

class LocalSemanticEmbeddingModel implements EmbeddingModel {
    private static final int DIMENSIONS = 128;

    @Override
    public float[] embed(String text) {
        float[] vector = new float[DIMENSIONS];
        if (text == null || text.isBlank()) return vector;

        String cleaned = text.toLowerCase().replaceAll("[^a-z0-9\\s]", " ");
        String[] tokens = cleaned.split("\\s+");

        for (String token : tokens) {
            if (token.isEmpty()) continue;
            // Character n-gram hashing for subword semantics
            for (int n = 2; n <= Math.min(4, token.length()); n++) {
                for (int i = 0; i <= token.length() - n; i++) {
                    String gram = token.substring(i, i + n);
                    int hash = Math.abs(gram.hashCode()) % DIMENSIONS;
                    vector[hash] += 1.0f;
                }
            }
            int wordHash = Math.abs(token.hashCode()) % DIMENSIONS;
            vector[wordHash] += 2.0f;
        }

        // L2 Unit Normalization
        double sumSq = 0.0;
        for (float f : vector) sumSq += f * f;
        double norm = Math.sqrt(sumSq);
        if (norm > 0) {
            for (int i = 0; i < DIMENSIONS; i++) {
                vector[i] = (float) (vector[i] / norm);
            }
        }
        return vector;
    }
}
