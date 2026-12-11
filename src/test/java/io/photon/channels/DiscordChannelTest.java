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

class DiscordChannelTest {

    private ReActAgentEngine mockEngine;
    private DiscordChannel channel;

    @BeforeEach
    void setUp() {
        mockEngine = Mockito.mock(ReActAgentEngine.class);
        channel = new DiscordChannel(mockEngine, "bot-token-123", "chan-456", "https://discord.com/api/webhooks/test");
    }

    @AfterEach
    void tearDown() {
        channel.shutdown();
    }

    @Test
    void isEnabled_withCredentials_returnsTrue() {
        assertThat(channel.isEnabled()).isTrue();
    }

    @Test
    void isEnabled_withoutCredentials_returnsFalse() {
        DiscordChannel disabled = new DiscordChannel(mockEngine, "", "", "");
        assertThat(disabled.isEnabled()).isFalse();
        disabled.shutdown();
    }

    @Test
    void handleIncomingMessage_dispatchesToEngineAndReturnsAnswer() {
        when(mockEngine.run(eq("discord-user1"), eq("Hello agent"), any())).thenReturn(
                new ReActAgentEngine.RunResult("Hello from Photon Agent", List.of())
        );

        String reply = channel.handleIncomingMessage("user1", "Hello agent");
        assertThat(reply).isEqualTo("Hello from Photon Agent");
    }

    @Test
    void handleIncomingMessage_blankMessage_returnsEmpty() {
        String reply = channel.handleIncomingMessage("user1", "   ");
        assertThat(reply).isEmpty();
    }
}
