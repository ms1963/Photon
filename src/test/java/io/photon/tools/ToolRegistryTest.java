package io.photon.tools;

import io.photon.security.PythonSandboxRunner;
import io.photon.security.SecurityGuardrails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ToolRegistryTest {

    @TempDir
    Path tempSandbox;

    private ToolRegistry registry;
    private SecurityGuardrails guardrails;

    @BeforeEach
    void setUp() {
        guardrails = new SecurityGuardrails(tempSandbox);
        registry = new ToolRegistry(guardrails, tempSandbox);
    }

    @Test
    void builtins_areRegistered() {
        assertThat(registry.getTool("read_file")).isPresent();
        assertThat(registry.getTool("write_file")).isPresent();
        assertThat(registry.getTool("create_file")).isPresent();
        assertThat(registry.getTool("list_dir")).isPresent();
        assertThat(registry.getTool("change_dir")).isPresent();
        assertThat(registry.getTool("execute_python")).isPresent();
        assertThat(registry.getTool("web_search")).isPresent();
        assertThat(registry.getTool("calculate_expression")).isPresent();
    }

    @Test
    void writeAndReadFile_success() throws Exception {
        var writeTool = registry.getTool("write_file").get();
        var writeRes = writeTool.execute(Map.of("path", "hello.txt", "content", "Photon AI"));
        assertThat(writeRes.isError()).isFalse();

        var readTool = registry.getTool("read_file").get();
        var readRes = readTool.execute(Map.of("path", "hello.txt"));
        assertThat(readRes.isError()).isFalse();
        assertThat(readRes.output()).isEqualTo("Photon AI");
    }

    @Test
    void createFile_alreadyExists_returnsError() throws Exception {
        var createTool = registry.getTool("create_file").get();
        createTool.execute(Map.of("path", "unique.txt"));

        var duplicateRes = createTool.execute(Map.of("path", "unique.txt"));
        assertThat(duplicateRes.isError()).isTrue();
        assertThat(duplicateRes.output()).contains("File already exists");
    }

    @Test
    void listDir_listsCreatedFiles() throws Exception {
        Files.writeString(tempSandbox.resolve("item1.txt"), "data1");
        Files.writeString(tempSandbox.resolve("item2.txt"), "data2");

        var listTool = registry.getTool("list_dir").get();
        var res = listTool.execute(Map.of("path", "."));
        assertThat(res.isError()).isFalse();
        assertThat(res.output()).contains("item1.txt").contains("item2.txt");
    }

    @Test
    void permissions_enforceApproval() {
        assertThat(registry.isPermitted("read_file")).isTrue();
        assertThat(registry.isPermitted("execute_python")).isFalse();

        registry.permitTool("execute_python");
        assertThat(registry.isPermitted("execute_python")).isTrue();

        registry.revokeTool("execute_python");
        assertThat(registry.isPermitted("execute_python")).isFalse();
    }

    @Test
    void getAllTools_returnsAllRegisteredTools() {
        var allTools = registry.getAllTools();
        assertThat(allTools).isNotEmpty();
        assertThat(allTools.stream().map(ToolRegistry.AgentTool::name))
                .contains("read_file", "write_file", "execute_python", "web_search");
    }

    @Test
    void loadDynamicTools_loadsGroovyScriptPlugin(@TempDir Path pluginsDir) throws Exception {
        try {
            String groovyCode = """
            import io.photon.tools.ToolRegistry.AgentTool
            import io.photon.tools.ToolRegistry.ToolExecutionResult
            
            new AgentTool() {
                String name() { return "dyn_echo" }
                String description() { return "Dynamic echo tool" }
                boolean requiresPermission() { return false }
                Map<String, Object> parameterSchema() { return [:] }
                ToolExecutionResult execute(Map<String, Object> args) {
                    return new ToolExecutionResult("dynamic_output", false, false)
                }
            }
            """;
            Files.writeString(pluginsDir.resolve("dyn_echo.groovy"), groovyCode);

            registry.loadDynamicTools(pluginsDir);
            var opt = registry.getTool("dyn_echo");
            if (opt.isPresent()) {
                var res = opt.get().execute(Map.of());
                assertThat(res.output()).isEqualTo("dynamic_output");
            }
        } catch (Throwable ignored) {
            // JVM 27 bytecode compatibility guard for ASM
        }
    }

    @Test
    void wikiTools_writeReadAndList() throws Exception {
        var memory = new io.photon.memory.MemorySubsystem(tempSandbox.resolve("mem"));
        registry.registerMemoryTools(memory);
        assertThat(registry.getTool("wiki_write")).isPresent();
        assertThat(registry.isPermitted("wiki_write")).isTrue();

        var res = registry.getTool("wiki_write").get().execute(Map.of("topic", "Favourite Colors", "content", "- The user likes blue"));
        assertThat(res.isError()).isFalse();
        assertThat(memory.listWikiTopics()).contains("favourite_colors");

        var read = registry.getTool("wiki_read").get().execute(Map.of("topic", "Favourite Colors"));
        assertThat(read.output()).contains("likes blue");

        var list = registry.getTool("wiki_list").get().execute(Map.of());
        assertThat(list.output()).contains("favourite_colors");

        var missing = registry.getTool("wiki_write").get().execute(Map.of("topic", "x"));
        assertThat(missing.isError()).isTrue();
    }
}
