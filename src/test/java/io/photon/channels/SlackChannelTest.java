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

class SlackChannelTest {

    private ReActAgentEngine mockEngine;
    private SlackChannel channel;

    @BeforeEach
    void setUp() {
        mockEngine = Mockito.mock(ReActAgentEngine.class);
        channel = new SlackChannel(mockEngine, "xoxb-token-123", "C12345", "https://hooks.slack.com/services/test");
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
        SlackChannel disabled = new SlackChannel(mockEngine, "", "", "");
        assertThat(disabled.isEnabled()).isFalse();
        disabled.shutdown();
    }

    @Test
    void handleIncomingMessage_dispatchesToEngineAndReturnsAnswer() {
        when(mockEngine.run(eq("slack-C12345"), eq("Status update"), any())).thenReturn(
                new ReActAgentEngine.RunResult("All systems nominal.", List.of())
        );

        String reply = channel.handleIncomingMessage("C12345", "Status update");
        assertThat(reply).isEqualTo("All systems nominal.");
    }

    @Test
    void handleIncomingMessage_blank_returnsEmpty() {
        String reply = channel.handleIncomingMessage("C12345", "");
        assertThat(reply).isEmpty();
    }
}
