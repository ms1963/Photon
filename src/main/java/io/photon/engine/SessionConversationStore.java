package io.photon.engine;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.photon.llm.LlmClient.Message;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
    /** Deletion timestamps (by sanitized id) used to stop in-flight agent runs from resurrecting deleted sessions. */
    private final Map<String, Long> deletedAt = new ConcurrentHashMap<>();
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
        String key = keyOf(id);
        ReentrantLock lock = getLockFor(key);
        lock.lock();
        try {
            deletedAt.remove(key);
            sessionCache.put(key, record);
            persistSession(key, record);
        } finally {
            lock.unlock();
        }
        return id;
    }

    public List<SessionMetadata> listSessions() {
        // Load any un-cached sessions from disk (cache keys are the sanitized ids == file names)
        if (storageDirectory != null && Files.exists(storageDirectory)) {
            try (var stream = Files.list(storageDirectory)) {
                stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                    String filename = p.getFileName().toString();
                    String key = filename.substring(0, filename.length() - 5);
                    if (!sessionCache.containsKey(key)) {
                        loadSessionFromDisk(key);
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

    /** Returns true if the session exists in memory or on disk. */
    public boolean exists(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        String key = keyOf(sessionId);
        return sessionCache.containsKey(key)
                || (storageDirectory != null && Files.exists(storageDirectory.resolve(key + ".json")));
    }

    /**
     * Returns the history of a session. Reading never creates a session, so viewing a deleted
     * (or unknown) session id does not make it re-appear in the session list.
     */
    public List<Message> getHistory(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return List.of();
        String key = keyOf(sessionId);
        ReentrantLock lock = getLockFor(key);
        lock.lock();
        try {
            SessionRecord record = sessionCache.get(key);
            if (record == null) record = loadSessionFromDisk(key);
            return record == null ? new ArrayList<>() : new ArrayList<>(record.messages);
        } finally {
            lock.unlock();
        }
    }

    public void append(String sessionId, Message message) {
        if (message == null) return;
        appendAll(sessionId, List.of(message), Long.MAX_VALUE);
    }

    public void appendAll(String sessionId, List<Message> messages) {
        appendAll(sessionId, messages, Long.MAX_VALUE);
    }

    /**
     * Appends messages to a session.
     *
     * @param writerStartedAtMillis when the writer (e.g. an agent run) started. If the session was deleted
     *                              after that point, the write is dropped so an in-flight run cannot resurrect
     *                              a session the user just deleted. Use {@link Long#MAX_VALUE} to always write.
     * @return true if the messages were stored
     */
    public boolean appendAll(String sessionId, List<Message> messages, long writerStartedAtMillis) {
        if (sessionId == null || sessionId.isBlank() || messages == null || messages.isEmpty()) return false;
        String key = keyOf(sessionId);
        ReentrantLock lock = getLockFor(key);
        lock.lock();
        try {
            Long deletedTime = deletedAt.get(key);
            if (deletedTime != null && deletedTime >= writerStartedAtMillis) {
                return false; // session was deleted while this writer was running
            }
            deletedAt.remove(key);

            SessionRecord record = getOrCreateRecord(key, sessionId);
            for (Message message : messages) {
                if (message == null) continue;
                record.messages.add(message);
                autoTitle(record, message);
            }
            record.updatedAtMillis = System.currentTimeMillis();

            // Enforce sliding window
            while (record.messages.size() > maxMessagesPerSession) {
                record.messages.remove(0);
            }
            // Persist while holding the lock so a concurrent delete cannot be overwritten by a stale write
            persistSession(key, record);
            return true;
        } finally {
            lock.unlock();
        }
    }

    private static void autoTitle(SessionRecord record, Message message) {
        // Auto-title session if it has a default title and the message is from the user
        if ((record.title == null || "New Session".equals(record.title) || record.title.startsWith("Session "))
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
    }

    /**
     * Deletes a session from memory and disk.
     *
     * @return true if the session existed and is now gone
     */
    public boolean clearSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        String key = keyOf(sessionId);
        ReentrantLock lock = getLockFor(key);
        lock.lock();
        try {
            boolean existed = sessionCache.remove(key) != null;
            deletedAt.put(key, System.currentTimeMillis());
            if (storageDirectory != null) {
                Path file = storageDirectory.resolve(key + ".json");
                try {
                    existed |= Files.deleteIfExists(file);
                } catch (IOException e) {
                    System.err.println("Failed to delete session file " + file + ": " + e.getMessage());
                    return false;
                }
            }
            return existed;
        } finally {
            lock.unlock();
        }
    }

    public void renameSession(String sessionId, String newTitle) {
        if (sessionId == null || sessionId.isBlank() || newTitle == null || newTitle.isBlank()) return;
        String key = keyOf(sessionId);
        ReentrantLock lock = getLockFor(key);
        lock.lock();
        try {
            SessionRecord record = getOrCreateRecord(key, sessionId);
            record.title = newTitle.trim();
            record.updatedAtMillis = System.currentTimeMillis();
            deletedAt.remove(key);
            persistSession(key, record);
        } finally {
            lock.unlock();
        }
    }

    private SessionRecord getOrCreateRecord(String key, String sessionId) {
        SessionRecord record = sessionCache.get(key);
        if (record == null) {
            record = loadSessionFromDisk(key);
            if (record == null) {
                long now = System.currentTimeMillis();
                record = new SessionRecord(sessionId, "Session " + sessionId, now, now, new ArrayList<>());
            }
            sessionCache.put(key, record);
        }
        return record;
    }

    private SessionRecord loadSessionFromDisk(String key) {
        if (storageDirectory == null) return null;
        Path file = storageDirectory.resolve(key + ".json");
        if (!Files.exists(file)) return null;

        try {
            String json = Files.readString(file);
            SessionRecord record = mapper.readValue(json, SessionRecord.class);
            if (record != null) {
                if (record.id == null) record.id = key;
                if (record.messages == null) record.messages = new ArrayList<>();
                sessionCache.put(key, record);
                return record;
            }
        } catch (Exception e) {
            System.err.println("Failed to load session file " + file + ": " + e.getMessage());
        }
        return null;
    }

    private void persistSession(String key, SessionRecord record) {
        if (storageDirectory == null || record == null) return;
        try {
            Path file = storageDirectory.resolve(key + ".json");
            Path tmp = storageDirectory.resolve(key + ".json.tmp");
            Files.writeString(tmp, mapper.writeValueAsString(record));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("Failed to persist session " + key + ": " + e.getMessage());
        }
    }

    private static String keyOf(String sessionId) {
        return sanitizeSessionId(sessionId);
    }

    public static String sanitizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "default";
        return sessionId.replaceAll("[^a-zA-Z0-9_-]", "_");
    }
}
