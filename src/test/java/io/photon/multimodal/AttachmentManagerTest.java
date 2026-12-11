package io.photon.multimodal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;

class AttachmentManagerTest {

    @TempDir
    Path tempDir;

    private AttachmentManager attachmentManager;

    @BeforeEach
    void setUp() {
        attachmentManager = new AttachmentManager(tempDir);
    }

    @Test
    void storeAndGetImageAttachment_generatesBase64() throws IOException {
        byte[] imageData = new byte[] { (byte)0x89, 'P', 'N', 'G' };
        var att = attachmentManager.storeAttachment("sess-1", "diagram.png", imageData, "image/png");

        assertThat(att.id()).startsWith("att_");
        assertThat(att.mediaType()).isEqualTo(AttachmentManager.MediaType.IMAGE);
        assertThat(att.contentType()).isEqualTo("image/png");
        assertThat(att.base64Data()).startsWith("data:image/png;base64,");

        Optional<AttachmentManager.Attachment> retrieved = attachmentManager.getAttachment(att.id());
        assertThat(retrieved).isPresent();
        assertThat(retrieved.get().filename()).isEqualTo("diagram.png");
    }

    @Test
    void storeTextDocument_extractsTextPreview() throws IOException {
        String content = "Photon autonomous agent execution trace log.";
        byte[] docData = content.getBytes(StandardCharsets.UTF_8);

        var att = attachmentManager.storeAttachment("sess-1", "notes.md", docData, "text/markdown");

        assertThat(att.mediaType()).isEqualTo(AttachmentManager.MediaType.TEXT);
        assertThat(att.textContent()).isEqualTo(content);
        assertThat(att.base64Data()).isNull();
    }

    @Test
    void storeAudioAndVideoAttachments_identifiesMediaType() throws IOException {
        byte[] audioBytes = new byte[] { 1, 2, 3, 4 };
        var audioAtt = attachmentManager.storeAttachment("sess-audio", "speech.mp3", audioBytes, "audio/mpeg");
        assertThat(audioAtt.mediaType()).isEqualTo(AttachmentManager.MediaType.AUDIO);

        byte[] videoBytes = new byte[] { 5, 6, 7, 8 };
        var videoAtt = attachmentManager.storeAttachment("sess-video", "demo.mp4", videoBytes, "video/mp4");
        assertThat(videoAtt.mediaType()).isEqualTo(AttachmentManager.MediaType.VIDEO);
    }

    @Test
    void listBySession_returnsOnlyMatchingAttachments() throws IOException {
        attachmentManager.storeAttachment("sess-A", "docA.txt", "A".getBytes(StandardCharsets.UTF_8), "text/plain");
        attachmentManager.storeAttachment("sess-A", "docB.txt", "B".getBytes(StandardCharsets.UTF_8), "text/plain");
        attachmentManager.storeAttachment("sess-B", "docC.txt", "C".getBytes(StandardCharsets.UTF_8), "text/plain");

        List<AttachmentManager.Attachment> sessAList = attachmentManager.listBySession("sess-A");
        assertThat(sessAList).hasSize(2);

        List<AttachmentManager.Attachment> sessBList = attachmentManager.listBySession("sess-B");
        assertThat(sessBList).hasSize(1);
    }

    @Test
    void deleteSessionAttachments_removesFilesAndRegistry() throws IOException {
        var att = attachmentManager.storeAttachment("sess-delete", "data.csv", "1,2,3".getBytes(StandardCharsets.UTF_8), "text/csv");
        assertThat(Files.exists(att.storagePath())).isTrue();
        assertThat(attachmentManager.getAttachment(att.id())).isPresent();

        boolean deleted = attachmentManager.deleteSessionAttachments("sess-delete");
        assertThat(deleted).isTrue();
        assertThat(Files.exists(att.storagePath())).isFalse();
        assertThat(attachmentManager.getAttachment(att.id())).isEmpty();
    }

    @Test
    void pathTraversalInSessionId_isSanitizedSafely() throws IOException {
        var att = attachmentManager.storeAttachment("../../etc", "safe.txt", "hello".getBytes(StandardCharsets.UTF_8), "text/plain");
        assertThat(att.sessionId()).doesNotContain("..");
        assertThat(att.storagePath().startsWith(tempDir)).isTrue();
    }

    @Test
    void detectMediaType_variousExtensions() {
        assertThat(AttachmentManager.detectMediaType("test.jpg", null)).isEqualTo(AttachmentManager.MediaType.IMAGE);
        assertThat(AttachmentManager.detectMediaType("track.wav", null)).isEqualTo(AttachmentManager.MediaType.AUDIO);
        assertThat(AttachmentManager.detectMediaType("movie.webm", null)).isEqualTo(AttachmentManager.MediaType.VIDEO);
        assertThat(AttachmentManager.detectMediaType("spec.pdf", null)).isEqualTo(AttachmentManager.MediaType.DOCUMENT);
        assertThat(AttachmentManager.detectMediaType("data.json", null)).isEqualTo(AttachmentManager.MediaType.TEXT);
        assertThat(AttachmentManager.detectMediaType("archive.tar.gz", null)).isEqualTo(AttachmentManager.MediaType.OTHER);
    }
}
