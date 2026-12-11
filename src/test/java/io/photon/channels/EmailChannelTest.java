package io.photon.channels;

import io.photon.engine.ReActAgentEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class EmailChannelTest {

    private ReActAgentEngine mockEngine;
    private EmailChannel channel;

    @BeforeEach
    void setUp() {
        mockEngine = Mockito.mock(ReActAgentEngine.class);
        channel = new EmailChannel("imap.test.com", "agent@test.com", "pass123", mockEngine);
    }

    @AfterEach
    void tearDown() {
        channel.stop();
    }

    @Test
    void isEnabled_configured_returnsTrue() {
        assertThat(channel.isEnabled()).isTrue();
    }

    @Test
    void isEnabled_missingCredentials_returnsFalse() {
        EmailChannel disabled = new EmailChannel("", "", "", mockEngine);
        assertThat(disabled.isEnabled()).isFalse();
        disabled.stop();
    }

    @Test
    void handleIncomingMessage_dispatchesToEngineAndReturnsResult() {
        when(mockEngine.run(eq("mail-user@corp.com"), any(), any())).thenReturn(
                new ReActAgentEngine.RunResult("Email processed successfully.", List.of())
        );

        String answer = channel.handleIncomingMessage("user@corp.com", "Invoice Inquiry", "Please check invoice #1024");
        assertThat(answer).isEqualTo("Email processed successfully.");
    }

    @Test
    void handleIncomingMessage_blankBody_returnsEmpty() {
        String answer = channel.handleIncomingMessage("user@corp.com", "Empty", "   ");
        assertThat(answer).isEmpty();
    }

    @Test
    void sendReply_whenDisabled_returnsFalse() {
        EmailChannel disabled = new EmailChannel("", "", "", mockEngine);
        boolean sent = disabled.sendReply("dest@test.com", "Subject", "Body");
        assertThat(sent).isFalse();
        disabled.stop();
    }
}
