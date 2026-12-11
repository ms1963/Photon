package io.photon.multimodal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages multi-modal attachments: Text documents, Audio, Images, and Video.
 * Hardened against path traversal, unbound disk retention, and malformed files.
 */
public class AttachmentManager {

    public enum MediaType {
        TEXT,
        IMAGE,
        AUDIO,
        VIDEO,
        DOCUMENT,
        OTHER
    }

    public record Attachment(
            String id,
            String sessionId,
            String filename,
            String contentType,
            MediaType mediaType,
            long sizeBytes,
            Path storagePath,
            String base64Data,
            String textContent
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", id);
            map.put("sessionId", sessionId);
            map.put("filename", filename);
            map.put("contentType", contentType);
            map.put("mediaType", mediaType.name());
            map.put("sizeBytes", sizeBytes);
            map.put("storagePath", storagePath.toAbsolutePath().toString());
            map.put("hasTextContent", textContent != null && !textContent.isBlank());
            map.put("hasImageVision", base64Data != null && !base64Data.isBlank());
            return map;
        }
    }

    private final Path rootDir;
    private final Map<String, Attachment> attachmentRegistry = new ConcurrentHashMap<>();

    public AttachmentManager(Path rootDir) {
        this.rootDir = rootDir;
        try {
            Files.createDirectories(rootDir);
        } catch (IOException e) {
            System.err.println("Failed to initialize attachment directory: " + e.getMessage());
        }
    }

    public Attachment storeAttachment(String rawSessionId, String rawFilename, byte[] data, String explicitContentType) throws IOException {
        String id = "att_" + UUID.randomUUID().toString().substring(0, 8);
        String safeSession = sanitizeIdentifier(rawSessionId, "default");
        String safeName = sanitizeFilename(rawFilename);
        MediaType mediaType = detectMediaType(safeName, explicitContentType);
        String contentType = detectContentType(safeName, explicitContentType, mediaType);

        Path sessionDir = rootDir.resolve(safeSession).normalize();
        if (!sessionDir.startsWith(rootDir.toAbsolutePath().normalize()) && !sessionDir.startsWith(rootDir.normalize())) {
            throw new SecurityException("Potential path traversal detected in sessionId");
        }
        Files.createDirectories(sessionDir);

        Path targetFile = sessionDir.resolve(id + "_" + safeName);
        Files.write(targetFile, data != null ? data : new byte[0], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

        String base64 = null;
        String textContent = null;

        if (data != null && data.length > 0) {
            if (mediaType == MediaType.IMAGE) {
                base64 = "data:" + contentType + ";base64," + Base64.getEncoder().encodeToString(data);
            } else if (mediaType == MediaType.TEXT || mediaType == MediaType.DOCUMENT) {
                // For text and documents, extract text up to 100KB preview
                try {
                    int previewLen = Math.min(data.length, 100_000);
                    textContent = new String(data, 0, previewLen, StandardCharsets.UTF_8);
                } catch (Exception ignored) {}
            }
        }

        Attachment attachment = new Attachment(
                id,
                safeSession,
                safeName,
                contentType,
                mediaType,
                data != null ? data.length : 0,
                targetFile,
                base64,
                textContent
        );

        attachmentRegistry.put(id, attachment);
        return attachment;
    }

    public Optional<Attachment> getAttachment(String id) {
        if (id == null) return Optional.empty();
        return Optional.ofNullable(attachmentRegistry.get(id));
    }

    public List<Attachment> listBySession(String rawSessionId) {
        if (rawSessionId == null) return List.of();
        String safeSession = sanitizeIdentifier(rawSessionId, "default");
        return attachmentRegistry.values().stream()
                .filter(a -> safeSession.equals(a.sessionId()))
                .toList();
    }

    public boolean deleteSessionAttachments(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) return false;
        String safeSession = sanitizeIdentifier(rawSessionId, "default");

        // Remove from memory registry
        attachmentRegistry.entrySet().removeIf(entry -> safeSession.equals(entry.getValue().sessionId()));

        // Delete from filesystem
        Path sessionDir = rootDir.resolve(safeSession).normalize();
        if (Files.exists(sessionDir) && (sessionDir.startsWith(rootDir.toAbsolutePath().normalize()) || sessionDir.startsWith(rootDir.normalize()))) {
            try {
                Files.walkFileTree(sessionDir, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                        Files.deleteIfExists(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
                return true;
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    public static String sanitizeIdentifier(String raw, String defaultVal) {
        if (raw == null || raw.isBlank()) return defaultVal;
        String sanitized = raw.replaceAll("[^a-zA-Z0-9_-]", "_");
        return sanitized.isBlank() ? defaultVal : sanitized;
    }

    public static String sanitizeFilename(String filename) {
        if (filename == null || filename.isBlank()) return "attachment.bin";
        String clean = Path.of(filename).getFileName().toString();
        clean = clean.replaceAll("[\\/:*?\"<>|]", "_");
        clean = clean.replace("..", "_");
        return clean.isBlank() ? "attachment.bin" : clean;
    }

    public static MediaType detectMediaType(String filename, String contentType) {
        String lowerName = filename != null ? filename.toLowerCase(Locale.ROOT) : "";
        String lowerType = contentType != null ? contentType.toLowerCase(Locale.ROOT) : "";

        if (lowerType.startsWith("image/") || lowerName.matches(".*\\.(png|jpg|jpeg|gif|webp|bmp|svg)$")) {
            return MediaType.IMAGE;
        }
        if (lowerType.startsWith("audio/") || lowerName.matches(".*\\.(mp3|wav|ogg|m4a|flac|aac|wma)$")) {
            return MediaType.AUDIO;
        }
        if (lowerType.startsWith("video/") || lowerName.matches(".*\\.(mp4|webm|mov|avi|mkv|flv|wmv)$")) {
            return MediaType.VIDEO;
        }
        if (lowerType.startsWith("text/") || lowerName.matches(".*\\.(txt|md|markdown|json|csv|xml|yaml|yml|log|java|py|js|ts|html|css|sql|sh)$")) {
            return MediaType.TEXT;
        }
        if (lowerName.matches(".*\\.(pdf|docx|doc|pptx|xlsx|epub)$")) {
            return MediaType.DOCUMENT;
        }
        return MediaType.OTHER;
    }

    public static String detectContentType(String filename, String explicitContentType, MediaType mediaType) {
        if (explicitContentType != null && !explicitContentType.isBlank() && !explicitContentType.equals("application/octet-stream")) {
            return explicitContentType;
        }
        String lowerName = filename != null ? filename.toLowerCase(Locale.ROOT) : "";
        if (lowerName.endsWith(".png")) return "image/png";
        if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) return "image/jpeg";
        if (lowerName.endsWith(".webp")) return "image/webp";
        if (lowerName.endsWith(".gif")) return "image/gif";
        if (lowerName.endsWith(".mp3")) return "audio/mpeg";
        if (lowerName.endsWith(".wav")) return "audio/wav";
        if (lowerName.endsWith(".ogg")) return "audio/ogg";
        if (lowerName.endsWith(".mp4")) return "video/mp4";
        if (lowerName.endsWith(".webm")) return "video/webm";
        if (lowerName.endsWith(".pdf")) return "application/pdf";
        if (lowerName.endsWith(".json")) return "application/json";
        if (lowerName.endsWith(".csv")) return "text/csv";
        if (lowerName.endsWith(".md")) return "text/markdown";
        if (lowerName.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
}
