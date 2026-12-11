package io.photon.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class VectorStore {
    public record VectorEntry(String id, String content, float[] embedding, Map<String, String> metadata) {}
    public record SearchResult(String id, String content, double similarity, Map<String, String> metadata) {}

    private final Map<String, VectorEntry> entries = new ConcurrentHashMap<>();
    private final Path storageFile;
    private final ObjectMapper mapper = new ObjectMapper();

    public VectorStore(Path storageFile) {
        this.storageFile = storageFile;
        load();
    }

    public synchronized void upsert(String id, String content, float[] embedding, Map<String, String> metadata) {
        entries.put(id, new VectorEntry(id, content, embedding, metadata != null ? metadata : Map.of()));
        save();
    }

    public synchronized void delete(String id) {
        if (entries.remove(id) != null) {
            save();
        }
    }

    public List<SearchResult> search(float[] queryEmbedding, int topK, double minSimilarity) {
        if (queryEmbedding == null || entries.isEmpty()) return List.of();

        List<SearchResult> results = new ArrayList<>();
        for (VectorEntry entry : entries.values()) {
            double sim = cosineSimilarity(queryEmbedding, entry.embedding());
            if (sim >= minSimilarity) {
                results.add(new SearchResult(entry.id(), entry.content(), sim, entry.metadata()));
            }
        }

        results.sort((a, b) -> Double.compare(b.similarity(), a.similarity()));
        return results.stream().limit(topK).toList();
    }

    public int size() {
        return entries.size();
    }

    public static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) return 0.0;
        int len = Math.min(a.length, b.length);
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < len; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA <= 0.0 || normB <= 0.0) return 0.0;
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private synchronized void save() {
        if (storageFile == null) return;
        try {
            if (storageFile.getParent() != null) {
                Files.createDirectories(storageFile.getParent());
            }
            List<Map<String, Object>> serialized = new ArrayList<>();
            for (VectorEntry entry : entries.values()) {
                List<Double> embList = new ArrayList<>(entry.embedding().length);
                for (float v : entry.embedding()) embList.add((double) v);
                serialized.add(Map.of(
                        "id", entry.id(),
                        "content", entry.content(),
                        "embedding", embList,
                        "metadata", entry.metadata()
                ));
            }
            Files.writeString(storageFile, mapper.writeValueAsString(serialized));
        } catch (IOException e) {
            System.err.println("Failed to persist vector store: " + e.getMessage());
        }
    }

    private synchronized void load() {
        if (storageFile == null || !Files.exists(storageFile)) return;
        try {
            String json = Files.readString(storageFile);
            if (json.isBlank()) return;
            List<Map<String, Object>> list = mapper.readValue(json, new TypeReference<>() {});
            for (Map<String, Object> item : list) {
                String id = (String) item.get("id");
                String content = (String) item.get("content");
                @SuppressWarnings("unchecked")
                List<Number> embList = (List<Number>) item.get("embedding");
                float[] emb = new float[embList.size()];
                for (int i = 0; i < embList.size(); i++) {
                    emb[i] = embList.get(i).floatValue();
                }
                @SuppressWarnings("unchecked")
                Map<String, String> meta = (Map<String, String>) item.getOrDefault("metadata", Map.of());
                entries.put(id, new VectorEntry(id, content, emb, meta));
            }
        } catch (Exception e) {
            System.err.println("Failed to read vector store: " + e.getMessage());
        }
    }
}
