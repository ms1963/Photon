package io.photon.engine;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.llm.LlmClient.Message;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Multi-session conversation store.
 * Supports fine-grained per-session locking for high-throughput concurrency
 * on Java 27 virtual threads without whole-store monitor contention.
 */
public class SessionConversationStore {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SessionMetadata(
            String id,
            String title,
            int messageCount,
            long createdAtMillis,
            long updatedAtMillis
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SessionRecord {
        public String id;
        public String title;
        public long createdAtMillis;
        public long updatedAtMillis;
        public List<Message> messages = new ArrayList<>();

        public SessionRecord() {}
        public SessionRecord(String id, String title, long createdAt, long updatedAt, List<Message> messages) {
            this.id = id;
            this.title = title;
            this.createdAtMillis = createdAt;
            this.updatedAtMillis = updatedAt;
            this.messages = messages != null ? messages : new ArrayList<>();
        }
    }

    private final Path storageDirectory;
    private final Map<String, SessionRecord> sessionCache = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> sessionLocks = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final int maxMessagesPerSession;

    public SessionConversationStore(Path storageDirectory, int maxMessagesPerSession) {
        this.storageDirectory = storageDirectory;
        this.maxMessagesPerSession = maxMessagesPerSession;
        if (storageDirectory != null) {
            try {
                Files.createDirectories(storageDirectory);
            } catch (IOException e) {
                System.err.println("Failed to create session dir: " + e.getMessage());
            }
        }
    }

    public SessionConversationStore(Path storageDirectory) {
        this(storageDirectory, 30);
    }

    private ReentrantLock getLockFor(String sessionId) {
        return sessionLocks.computeIfAbsent(sessionId, k -> new ReentrantLock());
    }

    public String createSession(String optionalTitle) {
        String id = "session-" + UUID.randomUUID().toString().substring(0, 8);
        String title = (optionalTitle != null && !optionalTitle.isBlank()) ? optionalTitle.trim() : "New Session";
        long now = System.currentTimeMillis();
        SessionRecord record = new SessionRecord(id, title, now, now, new ArrayList<>());
        sessionCache.put(id, record);
        persistSession(id, record);
        return id;
    }

    public List<SessionMetadata> listSessions() {
        // Load any un-cached sessions from disk
        if (storageDirectory != null && Files.exists(storageDirectory)) {
            try (var stream = Files.list(storageDirectory)) {
                stream.filter(p -> p.toString().endsWith(".json")).forEach(p -> {
                    String filename = p.getFileName().toString();
                    String sessId = filename.substring(0, filename.length() - 5);
                    if (!sessionCache.containsKey(sessId)) {
                        loadSessionFromDisk(sessId);
                    }
                });
            } catch (IOException ignored) {}
        }

        List<SessionMetadata> list = new ArrayList<>();
        for (var entry : sessionCache.entrySet()) {
            SessionRecord rec = entry.getValue();
            ReentrantLock lock = getLockFor(entry.getKey());
            lock.lock();
            try {
                list.add(new SessionMetadata(
                        rec.id != null ? rec.id : entry.getKey(),
                        rec.title != null ? rec.title : "Session " + entry.getKey(),
                        rec.messages != null ? rec.messages.size() : 0,
                        rec.createdAtMillis,
                        rec.updatedAtMillis
                ));
            } finally {
                lock.unlock();
            }
        }

        list.sort((a, b) -> Long.compare(b.updatedAtMillis(), a.updatedAtMillis()));
        return list;
    }

    public List<Message> getHistory(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        ReentrantLock lock = getLockFor(sessionId);
        lock.lock();
        try {
            SessionRecord record = getOrCreateRecord(sessionId);
            return new ArrayList<>(record.messages);
        } finally {
            lock.unlock();
        }
    }

    public void append(String sessionId, Message message) {
        if (sessionId == null || sessionId.isBlank() || message == null) return;
        ReentrantLock lock = getLockFor(sessionId);
        lock.lock();
        SessionRecord copyToPersist;
        try {
            SessionRecord record = getOrCreateRecord(sessionId);
            record.messages.add(message);
            record.updatedAtMillis = System.currentTimeMillis();

            // Auto-title session if it has default title and first message is user
            if (("New Session".equals(record.title) || record.title.startsWith("Session "))
                    && "user".equalsIgnoreCase(message.role())) {
                String text = message.textContent();
                if (text != null && !text.isBlank()) {
                    String candidate = text.trim().replaceAll("\\s+", " ");
                    if (candidate.length() > 32) {
                        candidate = candidate.substring(0, 32).trim() + "...";
                    }
                    record.title = candidate;
                }
            }

            // Enforce sliding window
            while (record.messages.size() > maxMessagesPerSession) {
                record.messages.remove(0);
            }

            copyToPersist = new SessionRecord(
                    record.id, record.title, record.createdAtMillis, record.updatedAtMillis,
                    new ArrayList<>(record.messages)
            );
        } finally {
            lock.unlock();
        }

        // Persist to disk outside critical section lock
        persistSession(sessionId, copyToPersist);
    }

    public void appendAll(String sessionId, List<Message> messages) {
        if (sessionId == null || sessionId.isBlank() || messages == null || messages.isEmpty()) return;
        ReentrantLock lock = getLockFor(sessionId);
        lock.lock();
        SessionRecord copyToPersist;
        try {
            SessionRecord record = getOrCreateRecord(sessionId);
            record.messages.addAll(messages);
            record.updatedAtMillis = System.currentTimeMillis();

            while (record.messages.size() > maxMessagesPerSession) {
                record.messages.remove(0);
            }

            copyToPersist = new SessionRecord(
                    record.id, record.title, record.createdAtMillis, record.updatedAtMillis,
                    new ArrayList<>(record.messages)
            );
        } finally {
            lock.unlock();
        }

        persistSession(sessionId, copyToPersist);
    }

    public boolean clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        ReentrantLock lock = getLockFor(sessionId);
        lock.lock();
        try {
            sessionCache.remove(sessionId);
            sessionLocks.remove(sessionId);
            if (storageDirectory != null) {
                Path file = storageDirectory.resolve(sanitizeSessionId(sessionId) + ".json");
                try {
                    return Files.deleteIfExists(file);
                } catch (IOException e) {
                    return false;
                }
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    public void renameSession(String sessionId, String newTitle) {
        if (sessionId == null || sessionId.isBlank() || newTitle == null || newTitle.isBlank()) return;
        ReentrantLock lock = getLockFor(sessionId);
        lock.lock();
        SessionRecord copyToPersist;
        try {
            SessionRecord record = getOrCreateRecord(sessionId);
            record.title = newTitle.trim();
            record.updatedAtMillis = System.currentTimeMillis();
            copyToPersist = new SessionRecord(
                    record.id, record.title, record.createdAtMillis, record.updatedAtMillis,
                    new ArrayList<>(record.messages)
            );
        } finally {
            lock.unlock();
        }

        persistSession(sessionId, copyToPersist);
    }

    private SessionRecord getOrCreateRecord(String sessionId) {
        SessionRecord record = sessionCache.get(sessionId);
        if (record == null) {
            record = loadSessionFromDisk(sessionId);
            if (record == null) {
                long now = System.currentTimeMillis();
                record = new SessionRecord(sessionId, "Session " + sessionId, now, now, new ArrayList<>());
            }
            sessionCache.put(sessionId, record);
        }
        return record;
    }

    private SessionRecord loadSessionFromDisk(String sessionId) {
        if (storageDirectory == null) return null;
        Path file = storageDirectory.resolve(sanitizeSessionId(sessionId) + ".json");
        if (!Files.exists(file)) return null;

        try {
            String json = Files.readString(file);
            SessionRecord record = mapper.readValue(json, SessionRecord.class);
            if (record != null) {
                sessionCache.put(sessionId, record);
                return record;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void persistSession(String sessionId, SessionRecord record) {
        if (storageDirectory == null || record == null) return;
        try {
            Path file = storageDirectory.resolve(sanitizeSessionId(sessionId) + ".json");
            Files.writeString(file, mapper.writeValueAsString(record));
        } catch (IOException e) {
            System.err.println("Failed to persist session " + sessionId + ": " + e.getMessage());
        }
    }

    public static String sanitizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "default";
        return sessionId.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
