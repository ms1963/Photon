package io.photon.memory;

import java.io.IOException;
import java.io.UncheckedIOException;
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

    /** Normalizes a topic name to the file slug used on disk (without the .md extension). */
    public static String wikiSlug(String topic) {
        String slug = topic == null ? "" : topic.trim().toLowerCase().replaceAll("[^a-z0-9_-]", "_");
        slug = slug.replaceAll("_+", "_").replaceAll("^_|_$", "");
        if (slug.isEmpty()) throw new IllegalArgumentException("Wiki topic must contain letters or digits.");
        return slug;
    }

    /** Creates or replaces a wiki page. Returns the slug of the written page. */
    public synchronized String updateWikiPage(String topic, String markdownContent) {
        String slug = wikiSlug(topic);
        writeWikiPage(slug, topic.trim(), markdownContent == null ? "" : markdownContent.strip());
        return slug;
    }

    /**
     * Appends content to a wiki page (creating it if needed), so existing knowledge is never lost.
     * Returns the slug of the written page.
     */
    public synchronized String appendToWikiPage(String topic, String markdownContent) {
        String slug = wikiSlug(topic);
        String addition = markdownContent == null ? "" : markdownContent.strip();
        String existing = readWikiBody(slug);
        if (existing != null && existing.contains(addition)) {
            return slug; // already recorded, avoid duplicates
        }
        String body = (existing == null || existing.isBlank()) ? addition : existing.strip() + "\n\n" + addition;
        writeWikiPage(slug, displayTitleOf(slug).orElse(topic.trim()), body);
        return slug;
    }

    public synchronized boolean deleteWikiPage(String topic) {
        String slug = wikiSlug(topic);
        try {
            vectorStore.delete("wiki_" + slug + ".md");
            return Files.deleteIfExists(wikiRoot.resolve(slug + ".md"));
        } catch (IOException e) {
            return false;
        }
    }

    public Optional<String> readWikiPage(String topic) {
        String slug;
        try { slug = wikiSlug(topic); } catch (IllegalArgumentException e) { return Optional.empty(); }
        Path target = wikiRoot.resolve(slug + ".md");
        if (Files.exists(target)) {
            try { return Optional.of(Files.readString(target)); } catch (IOException ignored) {}
        }
        return Optional.empty();
    }

    /** Returns the slugs of all wiki pages, sorted alphabetically. */
    public List<String> listWikiTopics() {
        try (var stream = Files.list(wikiRoot)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .map(p -> p.getFileName().toString().replaceFirst("\\.md$", ""))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static final String TITLE_PREFIX = "# Topic: ";
    private static final String UPDATED_PREFIX = "Last Updated: ";

    private void writeWikiPage(String slug, String title, String body) {
        Path target = wikiRoot.resolve(slug + ".md");
        try {
            String fullDoc = TITLE_PREFIX + title + "\n" + UPDATED_PREFIX + Instant.now() + "\n\n" + body + "\n";
            Path tmp = wikiRoot.resolve(slug + ".md.tmp");
            Files.writeString(tmp, fullDoc);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            float[] emb = embeddingModel.embed(title + " " + body);
            vectorStore.upsert("wiki_" + slug + ".md", "Wiki [" + title + "]: " + body, emb, Map.of("type", "wiki", "topic", title));
        } catch (IOException e) {
            throw new UncheckedIOException("Wiki write error: " + e.getMessage(), e);
        }
    }

    /** Page content without the generated title/timestamp header, or null if the page does not exist. */
    private String readWikiBody(String slug) {
        Path target = wikiRoot.resolve(slug + ".md");
        if (!Files.exists(target)) return null;
        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(target));
            if (!lines.isEmpty() && lines.get(0).startsWith(TITLE_PREFIX)) lines.remove(0);
            if (!lines.isEmpty() && lines.get(0).startsWith(UPDATED_PREFIX)) lines.remove(0);
            return String.join("\n", lines).strip();
        } catch (IOException e) {
            return null;
        }
    }

    private Optional<String> displayTitleOf(String slug) {
        Path target = wikiRoot.resolve(slug + ".md");
        if (!Files.exists(target)) return Optional.empty();
        try (var lines = Files.lines(target)) {
            return lines.findFirst().filter(l -> l.startsWith(TITLE_PREFIX)).map(l -> l.substring(TITLE_PREFIX.length()).trim());
        } catch (IOException e) {
            return Optional.empty();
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
