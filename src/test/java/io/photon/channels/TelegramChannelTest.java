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

class TelegramChannelTest {

    private ReActAgentEngine mockEngine;
    private TelegramChannel channel;

    @BeforeEach
    void setUp() {
        mockEngine = Mockito.mock(ReActAgentEngine.class);
        channel = new TelegramChannel("mock-bot-token-xyz", mockEngine);
    }

    @AfterEach
    void tearDown() {
        channel.stop();
    }

    @Test
    void isEnabled_withToken_returnsTrue() {
        assertThat(channel.isEnabled()).isTrue();
    }

    @Test
    void isEnabled_emptyToken_returnsFalse() {
        TelegramChannel disabled = new TelegramChannel("", mockEngine);
        assertThat(disabled.isEnabled()).isFalse();
        disabled.stop();
    }

    @Test
    void handleIncomingMessage_dispatchesToEngineAndReturnsAnswer() {
        when(mockEngine.run(eq("tg-98765"), eq("/status"), any())).thenReturn(
                new ReActAgentEngine.RunResult("Photon status: OK", List.of())
        );

        String reply = channel.handleIncomingMessage(98765, "/status");
        assertThat(reply).isEqualTo("Photon status: OK");
    }

    @Test
    void handleIncomingMessage_blankMessage_returnsEmpty() {
        String reply = channel.handleIncomingMessage(98765, "  ");
        assertThat(reply).isEmpty();
    }

    @Test
    void sendReply_whenDisabled_returnsFalse() {
        TelegramChannel disabled = new TelegramChannel("", mockEngine);
        boolean sent = disabled.sendReply(12345, "Hello");
        assertThat(sent).isFalse();
        disabled.stop();
    }
}
