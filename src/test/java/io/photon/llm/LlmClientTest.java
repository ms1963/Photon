package io.photon.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class LlmClientTest {

    @Test
    void factoryMethod_createsClient() {
        LlmClient client = LlmClient.create("openai", "https://api.openai.com/v1", "sk-test");
        assertThat(client).isNotNull();
    }

    @Test
    void messageRecords_helpers() {
        var userMsg = LlmClient.Message.user("Hello user");
        assertThat(userMsg.role()).isEqualTo("user");
        assertThat(userMsg.content()).isEqualTo("Hello user");

        var asstMsg = LlmClient.Message.assistant("Hello assistant");
        assertThat(asstMsg.role()).isEqualTo("assistant");

        var sysMsg = LlmClient.Message.system("System prompt");
        assertThat(sysMsg.role()).isEqualTo("system");

        var toolMsg = LlmClient.Message.tool("call_1", "Tool output");
        assertThat(toolMsg.role()).isEqualTo("tool");
        assertThat(toolMsg.tool_call_id()).isEqualTo("call_1");
    }

    @Test
    void toolDefinition_of_createsFunctionSpec() {
        var def = LlmClient.ToolDefinition.of("calculate", "Performs math", Map.of("type", "object"));
        assertThat(def.type()).isEqualTo("function");
        assertThat(def.function().name()).isEqualTo("calculate");
        assertThat(def.function().description()).isEqualTo("Performs math");
        assertThat(def.function().parameters()).containsKey("type");
    }
}
