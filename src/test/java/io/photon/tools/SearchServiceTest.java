package io.photon.tools;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class SearchServiceTest {

    @Test
    void search_duckDuckGoFallbackOrGracefulResponse() {
        SearchService service = new SearchService();
        String result = service.search("Siemens AG technology", 3);
        assertThat(result).isNotNull();
    }

    @Test
    void search_providerAvailable_fallbackWorks() {
        SearchService service = new SearchService();
        assertThatCode(() -> service.search("test query", 2)).doesNotThrowAnyException();
    }
}
