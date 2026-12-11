package io.photon.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class VectorStoreTest {

    @TempDir
    Path tempDir;

    private VectorStore vectorStore;
    private Path storageFile;

    @BeforeEach
    void setUp() {
        storageFile = tempDir.resolve("vectors.json");
        vectorStore = new VectorStore(storageFile);
    }

    @Test
    void upsertAndSearch_findsNearestVector() {
        float[] v1 = new float[]{1.0f, 0.0f, 0.0f};
        float[] v2 = new float[]{0.0f, 1.0f, 0.0f};

        vectorStore.upsert("doc1", "Document about physics", v1, Map.of("category", "science"));
        vectorStore.upsert("doc2", "Document about music", v2, Map.of("category", "arts"));

        assertThat(vectorStore.size()).isEqualTo(2);

        float[] query = new float[]{0.9f, 0.1f, 0.0f};
        var results = vectorStore.search(query, 1, 0.5);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).id()).isEqualTo("doc1");
        assertThat(results.get(0).similarity()).isGreaterThan(0.9);
    }

    @Test
    void delete_removesVectorEntry() {
        float[] v1 = new float[]{1.0f, 0.0f};
        vectorStore.upsert("doc1", "Physics", v1, Map.of());
        assertThat(vectorStore.size()).isEqualTo(1);

        vectorStore.delete("doc1");
        assertThat(vectorStore.size()).isEqualTo(0);
        assertThat(vectorStore.search(v1, 5, 0.1)).isEmpty();
    }

    @Test
    void persistence_survivesReload() {
        float[] v1 = new float[]{0.6f, 0.8f};
        vectorStore.upsert("p1", "Persistent Data", v1, Map.of("type", "test"));

        VectorStore reloaded = new VectorStore(storageFile);
        assertThat(reloaded.size()).isEqualTo(1);

        var search = reloaded.search(v1, 1, 0.99);
        assertThat(search).hasSize(1);
        assertThat(search.get(0).content()).isEqualTo("Persistent Data");
    }

    @Test
    void cosineSimilarity_orthogonalVectors_zero() {
        float[] a = new float[]{1.0f, 0.0f};
        float[] b = new float[]{0.0f, 1.0f};
        assertThat(VectorStore.cosineSimilarity(a, b)).isZero();
    }

    @Test
    void cosineSimilarity_identicalVectors_one() {
        float[] a = new float[]{0.5f, 0.5f};
        assertThat(VectorStore.cosineSimilarity(a, a)).isCloseTo(1.0, within(0.001));
    }
}
