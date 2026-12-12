package io.photon.memory;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class MemorySubsystem {
    private final Path memoryRoot;
    private final Path wikiRoot;
    private final Path episodicRoot;
    private final Map<String, String> workingMemory = new ConcurrentHashMap<>();
    private final EmbeddingModel embeddingModel;
    private final VectorStore vectorStore;

    public MemorySubsystem(Path baseDir, EmbeddingModel embeddingModel) {
        this.memoryRoot = baseDir.resolve("memory");
        this.wikiRoot = memoryRoot.resolve("wiki");
        this.episodicRoot = memoryRoot.resolve("episodic");
        this.embeddingModel = embeddingModel != null ? embeddingModel : new LocalSemanticEmbeddingModel();
        this.vectorStore = new VectorStore(memoryRoot.resolve("vectors.json"));
        try {
            Files.createDirectories(wikiRoot);
            Files.createDirectories(episodicRoot);
            reindexExistingKnowledge();
        } catch (IOException e) {
            throw new RuntimeException("Unable to initialize memory directories", e);
        }
    }

    public MemorySubsystem(Path baseDir) {
        this(baseDir, new LocalSemanticEmbeddingModel());
    }

    public void setWorkingNote(String key, String value) { workingMemory.put(key, value); }
    public String getWorkingNote(String key) { return workingMemory.get(key); }
    public void clearWorkingMemory() { workingMemory.clear(); }
    public Map<String, String> snapshotWorking() { return Map.copyOf(workingMemory); }

    public synchronized void recordEpisode(String sessionId, String role, String summary) {
        String dateStr = DateTimeFormatter.ofPattern("yyyy-MM-dd")
                .withZone(ZoneId.systemDefault()).format(Instant.now());
        Path file = episodicRoot.resolve(dateStr + "_" + sessionId + ".log");
        // Include the session id so recalled episodes (which merge several log files) stay attributable
        String entry = String.format("[%s] [session:%s] [%s]: %s%n", Instant.now(), sessionId, role.toUpperCase(), summary);
        try {
            Files.writeString(file, entry, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            String docId = "ep_" + UUID.randomUUID().toString().substring(0, 8);
            float[] emb = embeddingModel.embed(summary);
            vectorStore.upsert(docId, "[" + role + "] " + summary, emb, Map.of("type", "episodic", "session", sessionId));
        } catch (IOException e) {
            System.err.println("Failed to write episodic memory: " + e.getMessage());
        }
    }

    public List<String> recallRecentEpisodes(int maxLines) {
        try (var stream = Files.list(episodicRoot)) {
            return stream.sorted(Comparator.reverseOrder())
                    .limit(5)
                    .flatMap(path -> {
                        try { return Files.readAllLines(path).stream(); } catch (Exception e) { return java.util.stream.Stream.empty(); }
                    })
                    .limit(maxLines)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    public List<String> searchLongTerm(String query, int topK) {
        if (query == null || query.isBlank()) return List.of();

        // 1. Vector Dense Cosine Search
        float[] qEmb = embeddingModel.embed(query);
        var vectorHits = vectorStore.search(qEmb, topK, 0.25);

        if (!vectorHits.isEmpty()) {
            return vectorHits.stream()
                    .map(hit -> String.format("(Score: %.2f) %s", hit.similarity(), hit.content()))
                    .toList();
        }

        // 2. Lexical keyword fallback
        String[] keywords = query.toLowerCase().split("\\s+");
        try (var stream = Files.walk(memoryRoot)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().equals("vectors.json"))
                    .map(path -> {
                        try {
                            String content = Files.readString(path);
                            int score = 0;
                            for (String kw : keywords) {
                                if (content.toLowerCase().contains(kw)) score++;
                            }
                            return Map.entry(path.getFileName().toString() + ": " + content.substring(0, Math.min(200, content.length())), score);
                        } catch (Exception e) {
                            return Map.entry("", 0);
                        }
                    })
                    .filter(entry -> entry.getValue() > 0)
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(topK)
                    .map(Map.Entry::getKey)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    public synchronized void updateWikiPage(String topic, String markdownContent) {
        String cleanSlug = topic.toLowerCase().replaceAll("[^a-z0-9_-]", "_") + ".md";
        Path target = wikiRoot.resolve(cleanSlug);
        try {
            String fullDoc = "# Topic: " + topic + "\nLast Updated: " + Instant.now() + "\n\n" + markdownContent;
            Files.writeString(target, fullDoc);
            float[] emb = embeddingModel.embed(topic + " " + markdownContent);
            vectorStore.upsert("wiki_" + cleanSlug, "Wiki [" + topic + "]: " + markdownContent, emb, Map.of("type", "wiki", "topic", topic));
        } catch (IOException e) {
            System.err.println("Wiki write error: " + e.getMessage());
        }
    }

    public Optional<String> readWikiPage(String topic) {
        String cleanSlug = topic.toLowerCase().replaceAll("[^a-z0-9_-]", "_") + ".md";
        Path target = wikiRoot.resolve(cleanSlug);
        if (Files.exists(target)) {
            try { return Optional.of(Files.readString(target)); } catch (IOException ignored) {}
        }
        return Optional.empty();
    }

    public List<String> listWikiTopics() {
        try (var stream = Files.list(wikiRoot)) {
            return stream.map(p -> p.getFileName().toString().replace(".md", "")).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private void reindexExistingKnowledge() {
        if (!Files.exists(wikiRoot)) return;
        try (var stream = Files.list(wikiRoot)) {
            stream.filter(p -> p.toString().endsWith(".md")).forEach(p -> {
                try {
                    String content = Files.readString(p);
                    String topic = p.getFileName().toString().replace(".md", "");
                    float[] emb = embeddingModel.embed(topic + " " + content);
                    vectorStore.upsert("wiki_" + p.getFileName(), "Wiki [" + topic + "]: " + content, emb, Map.of("type", "wiki", "topic", topic));
                } catch (Exception ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
