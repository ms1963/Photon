package io.photon.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class MemorySubsystemTest {

    @TempDir
    Path tempDir;

    private MemorySubsystem memory;

    @BeforeEach
    void setUp() {
        memory = new MemorySubsystem(tempDir, new LocalSemanticEmbeddingModel());
    }

    @Test
    void workingMemory_setGetClear() {
        memory.setWorkingNote("goal", "Refactor ReAct loop");
        assertThat(memory.getWorkingNote("goal")).isEqualTo("Refactor ReAct loop");

        var snapshot = memory.snapshotWorking();
        assertThat(snapshot).containsEntry("goal", "Refactor ReAct loop");

        memory.clearWorkingMemory();
        assertThat(memory.getWorkingNote("goal")).isNull();
        assertThat(memory.snapshotWorking()).isEmpty();
    }

    @Test
    void episodicMemory_recordAndRecall() {
        memory.recordEpisode("sess1", "user", "How do I deploy on DGX Spark?");
        memory.recordEpisode("sess1", "assistant", "Use slurm sbatch scripts.");

        List<String> episodes = memory.recallRecentEpisodes(10);
        assertThat(episodes).isNotEmpty();
        assertThat(episodes.get(0)).contains("sess1");
    }

    @Test
    void wikiPages_createReadAndList() {
        memory.updateWikiPage("Photon_Architecture", "Photon is built on JDK 27 and Virtual Threads.");

        var contentOpt = memory.readWikiPage("Photon_Architecture");
        assertThat(contentOpt).isPresent();
        assertThat(contentOpt.get()).contains("Photon is built on JDK 27");

        List<String> topics = memory.listWikiTopics();
        assertThat(topics).contains("photon_architecture");
    }

    @Test
    void searchLongTerm_vectorSearchFindsRelevantEntries() {
        memory.updateWikiPage("Quantum_Computing", "Quantum entanglement and qubits principles.");
        memory.updateWikiPage("Baking_Guide", "Flour, sourdough starter, and temperature.");

        List<String> results = memory.searchLongTerm("qubits and quantum", 2);
        assertThat(results).isNotEmpty();
        assertThat(results.get(0)).contains("Quantum");
    }
}
