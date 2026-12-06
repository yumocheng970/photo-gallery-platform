package com.photogallery.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The real gateway against a stand-in upstream (JDK HttpServer recording every request it receives). Verifies what
 * the gateway itself is responsible for: routing, pass-through of auth headers/bodies, request ids, the login rate
 * limit, and failure behaviour when the upstream is slow or down.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayIT {

    record Seen(String method, String path, Map<String, List<String>> headers, String body) {}

    static HttpServer upstream;
    static final List<Seen> seen = new CopyOnWriteArrayList<>();
    static final Map<String, Integer> statusByPath = new ConcurrentHashMap<>();

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(new Seen(ex.getRequestMethod(), ex.getRequestURI().toString(), ex.getRequestHeaders(), body));
            if (ex.getRequestURI().getPath().equals("/api/slow")) {
                sleep(3_000);
            }
            byte[] out = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(statusByPath.getOrDefault(ex.getRequestURI().getPath(), 200), out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        upstream.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        upstream.start();
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("GALLERY_SERVICE_URL", () -> "http://127.0.0.1:" + upstream.getAddress().getPort());
        r.add("spring.cloud.gateway.server.webflux.httpclient.response-timeout", () -> "1s");
        r.add("app.login-rate-limit.capacity", () -> "3");
        r.add("app.login-rate-limit.refill-period", () -> "PT1M");
    }

    @LocalServerPort
    int port;

    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void routesApiCallsWithMethodPathQueryAuthAndBodyIntact_andAddsRequestId() throws Exception {
        seen.clear();
        HttpResponse<String> r = send("POST", "/api/albums/abc/photos/uploads?x=1", "{\"filename\":\"a.jpg\"}",
                "Authorization", "Bearer token-123", "Content-Type", "application/json");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("X-Request-Id")).isPresent();
        Seen s = seen.get(seen.size() - 1);
        assertThat(s.method()).isEqualTo("POST");
        assertThat(s.path()).isEqualTo("/api/albums/abc/photos/uploads?x=1");
        assertThat(s.body()).isEqualTo("{\"filename\":\"a.jpg\"}");
        assertThat(s.headers().get("Authorization")).containsExactly("Bearer token-123");
        assertThat(s.headers().get("X-request-id")).containsExactly(r.headers().firstValue("X-Request-Id").get());
    }

    @Test
    void keepsAWellFormedCallerRequestId_replacesAMalformedOne() throws Exception {
        seen.clear();
        HttpResponse<String> kept = send("GET", "/api/albums/1", null, "X-Request-Id", "abc-123");
        assertThat(kept.headers().firstValue("X-Request-Id")).hasValue("abc-123");
        HttpResponse<String> replaced = send("GET", "/api/albums/1", null, "X-Request-Id", "bad id with spaces");
        assertThat(replaced.headers().firstValue("X-Request-Id").get()).isNotEqualTo("bad id with spaces").hasSize(36);
    }

    @Test
    void upstreamStatusesPassThroughUnchanged() throws Exception {
        statusByPath.put("/api/albums/forbidden", 403);
        statusByPath.put("/api/albums/missing", 404);
        assertThat(send("GET", "/api/albums/forbidden", null).statusCode()).isEqualTo(403);
        assertThat(send("GET", "/api/albums/missing", null).statusCode()).isEqualTo(404);
    }

    @Test
    void onlyApiPathsAreRouted() throws Exception {
        seen.clear();
        assertThat(send("GET", "/internal/admin", null).statusCode()).isEqualTo(404);
        assertThat(seen).isEmpty();
    }

    @Test
    void loginIsRateLimitedPerClientIp_otherRoutesAreNot() throws Exception {
        int ok = 0;
        int limited = 0;
        for (int i = 0; i < 5; i++) {
            int status = send("POST", "/api/auth/login", "{}", "Content-Type", "application/json").statusCode();
            if (status == 200) {
                ok++;
            } else if (status == 429) {
                limited++;
            }
        }
        assertThat(ok).isEqualTo(3);
        assertThat(limited).isEqualTo(2);
        HttpResponse<String> r = send("POST", "/api/auth/login", "{}", "X-Forwarded-For", "10.9.9.9");
        assertThat(r.statusCode()).as("X-Forwarded-For must not bypass the limit").isEqualTo(429);
        assertThat(r.body()).contains("RATE_LIMITED");
        assertThat(send("GET", "/api/albums/1", null).statusCode()).isEqualTo(200);
    }

    @Test
    void slowUpstreamTimesOutWith504() throws Exception {
        assertThat(send("GET", "/api/slow", null).statusCode()).isEqualTo(504);
    }

    @Test
    void healthEndpointsAreServedByTheGatewayItself() throws Exception {
        assertThat(send("GET", "/actuator/health/readiness", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/actuator/health/liveness", null).statusCode()).isEqualTo(200);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
