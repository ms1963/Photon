package io.photon.security;

import com.sun.net.httpserver.Filter.Chain;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthSecurityFilterTest {

    @Test
    void doFilter_authDisabled_passesThrough() throws IOException {
        AuthSecurityFilter filter = new AuthSecurityFilter("");
        assertThat(filter.isAuthEnabled()).isFalse();

        HttpExchange exchange = mock(HttpExchange.class);
        Chain chain = mock(Chain.class);

        filter.doFilter(exchange, chain);
        verify(chain, times(1)).doFilter(exchange);
    }

    @Test
    void doFilter_staticPublicRoute_passesThroughEvenWhenAuthEnabled() throws IOException {
        AuthSecurityFilter filter = new AuthSecurityFilter("secret123");
        assertThat(filter.isAuthEnabled()).isTrue();

        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost:8080/index.html"));
        Chain chain = mock(Chain.class);

        filter.doFilter(exchange, chain);
        verify(chain, times(1)).doFilter(exchange);
    }

    @Test
    void doFilter_validBearerHeader_passesThrough() throws IOException {
        AuthSecurityFilter filter = new AuthSecurityFilter("my-secret-key");

        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost:8080/api/agent/stream"));
        Headers headers = new Headers();
        headers.set("Authorization", "Bearer my-secret-key");
        when(exchange.getRequestHeaders()).thenReturn(headers);
        Chain chain = mock(Chain.class);

        filter.doFilter(exchange, chain);
        verify(chain, times(1)).doFilter(exchange);
    }

    @Test
    void doFilter_validXApiKeyHeader_passesThrough() throws IOException {
        AuthSecurityFilter filter = new AuthSecurityFilter("my-secret-key");

        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost:8080/api/tools"));
        Headers headers = new Headers();
        headers.set("X-API-Key", "my-secret-key");
        when(exchange.getRequestHeaders()).thenReturn(headers);
        Chain chain = mock(Chain.class);

        filter.doFilter(exchange, chain);
        verify(chain, times(1)).doFilter(exchange);
    }

    @Test
    void doFilter_validQueryToken_passesThrough() throws IOException {
        AuthSecurityFilter filter = new AuthSecurityFilter("my-secret-key");

        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost:8080/api/wiki?token=my-secret-key"));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        Chain chain = mock(Chain.class);

        filter.doFilter(exchange, chain);
        verify(chain, times(1)).doFilter(exchange);
    }

    @Test
    void doFilter_unauthorized_returns401() throws IOException {
        AuthSecurityFilter filter = new AuthSecurityFilter("my-secret-key");

        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestURI()).thenReturn(URI.create("http://localhost:8080/api/tools"));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(bos);
        Chain chain = mock(Chain.class);

        filter.doFilter(exchange, chain);
        verify(chain, never()).doFilter(exchange);
        verify(exchange, times(1)).sendResponseHeaders(eq(401), anyLong());
        assertThat(bos.toString()).contains("Unauthorized");
    }

    @Test
    void validateToken_methodCheck() {
        AuthSecurityFilter filter = new AuthSecurityFilter("abc-123");
        assertThat(filter.validateToken("abc-123")).isTrue();
        assertThat(filter.validateToken("wrong")).isFalse();
        assertThat(filter.validateToken(null)).isFalse();
    }
}
