package io.photon.security;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class AuthSecurityFilter extends Filter {
    private final String expectedApiKey;

    public AuthSecurityFilter() {
        this(resolveDefaultApiKey());
    }

    public AuthSecurityFilter(String expectedApiKey) {
        this.expectedApiKey = expectedApiKey != null ? expectedApiKey.trim() : "";
    }

    private static String resolveDefaultApiKey() {
        String env = System.getenv("PHOTON_API_KEY");
        if (env != null && !env.isBlank()) return env.trim();
        return System.getProperty("photon.api.key", "");
    }

    public boolean isAuthEnabled() {
        return !expectedApiKey.isEmpty();
    }

    public boolean validateToken(String token) {
        if (!isAuthEnabled()) return true;
        if (token == null) return false;
        return expectedApiKey.equals(token.trim());
    }

    @Override
    public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
        // Preflight OPTIONS requests must bypass auth and carry CORS headers
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key");
            exchange.sendResponseHeaders(204, -1);
            return;
        }

        if (!isAuthEnabled()) {
            chain.doFilter(exchange);
            return;
        }

        String path = exchange.getRequestURI().getPath();
        // Allow root web UI and static assets without auth, protect API endpoints
        if (path.equals("/") || path.equals("/index.html") || path.startsWith("/static/")) {
            chain.doFilter(exchange);
            return;
        }

        // Check Authorization header: Bearer <key>
        String authHeader = exchange.getRequestHeaders().getFirst("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authHeader.substring(7).trim();
            if (expectedApiKey.equals(token)) {
                chain.doFilter(exchange);
                return;
            }
        }

        // Check X-API-Key header
        String xApiKey = exchange.getRequestHeaders().getFirst("X-API-Key");
        if (xApiKey != null && expectedApiKey.equals(xApiKey.trim())) {
            chain.doFilter(exchange);
            return;
        }

        // Check query param (?token=xxx or ?api_key=xxx)
        String query = exchange.getRequestURI().getQuery();
        if (query != null) {
            for (String param : query.split("&")) {
                int eq = param.indexOf('=');
                if (eq > 0) {
                    String k = param.substring(0, eq).trim();
                    String v = param.substring(eq + 1).trim();
                    if (("token".equalsIgnoreCase(k) || "api_key".equalsIgnoreCase(k)) && expectedApiKey.equals(v)) {
                        chain.doFilter(exchange);
                        return;
                    }
                }
            }
        }

        // Unauthorized: return 401 with CORS headers so browsers don't report generic "Failed to fetch"
        byte[] err = "{\"error\": \"Unauthorized. Valid API key required via Authorization Bearer header, X-API-Key, or ?token= query parameter.\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-API-Key");
        exchange.sendResponseHeaders(401, err.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(err);
        }
    }

    @Override
    public String description() {
        return "Photon API Key and Bearer Authentication Security Filter";
    }
}
