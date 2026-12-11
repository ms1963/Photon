package io.photon.memory;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class EmbeddingModelTest {

    @Test
    void localSemanticEmbedding_producesUnitNormalizedVector() {
        LocalSemanticEmbeddingModel model = new LocalSemanticEmbeddingModel();
        float[] vec = model.embed("Agentic AI and autonomous systems");

        assertThat(vec).isNotNull().hasSize(128);

        double normSq = 0.0;
        for (float v : vec) normSq += v * v;
        assertThat(Math.sqrt(normSq)).isCloseTo(1.0, within(0.01));
    }

    @Test
    void localSemanticEmbedding_similarTextsHaveHigherCosineSimilarity() {
        LocalSemanticEmbeddingModel model = new LocalSemanticEmbeddingModel();
        float[] v1 = model.embed("Java programming language and compiler");
        float[] v2 = model.embed("Java software development and coding");
        float[] v3 = model.embed("Delicious chocolate dessert baking recipes");

        double sim12 = VectorStore.cosineSimilarity(v1, v2);
        double sim13 = VectorStore.cosineSimilarity(v1, v3);

        assertThat(sim12).isGreaterThan(sim13);
    }

    @Test
    void localSemanticEmbedding_emptyOrBlank_returnsZeroVector() {
        LocalSemanticEmbeddingModel model = new LocalSemanticEmbeddingModel();
        float[] empty = model.embed("");
        float[] blank = model.embed("   ");

        for (float v : empty) assertThat(v).isZero();
        for (float v : blank) assertThat(v).isZero();
    }

    @Test
    void factory_fallbackToLocalWhenBlankKey() {
        EmbeddingModel model = EmbeddingModel.of("openai", "https://api.openai.com", "", "text-embedding-3-small");
        float[] vec = model.embed("Test query");
        assertThat(vec).hasSize(128);
    }
}
