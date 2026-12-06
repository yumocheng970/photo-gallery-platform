package com.photogallery.gateway;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;

/**
 * Coarse brute-force brake on {@code /api/auth/login}: an in-memory token bucket per client IP. Deliberately simple
 * (no Redis, no extra service): it is per gateway instance and resets on restart, which is acceptable for a demo
 * and documented. The client IP is the TCP peer address; X-Forwarded-For is NOT trusted, because any caller can
 * set it.
 */
@Component
public class LoginRateLimitGatewayFilterFactory extends AbstractGatewayFilterFactory<Object> {

    private final LoginRateLimitProperties props;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public LoginRateLimitGatewayFilterFactory(LoginRateLimitProperties props) {
        super(Object.class);
        this.props = props;
    }

    @Override
    public GatewayFilter apply(Object config) {
        return (exchange, chain) -> {
            InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
            String key = remote == null ? "unknown" : remote.getAddress().getHostAddress();
            Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(props.capacity()));
            if (bucket.tryTake(props.capacity(), props.refillPeriod().toNanos(), System.nanoTime())) {
                return chain.filter(exchange);
            }
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
            response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
            response.getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(props.refillPeriod().toSeconds()));
            byte[] body = ("{\"type\":\"about:blank\",\"title\":\"Too Many Requests\",\"status\":429,"
                    + "\"code\":\"RATE_LIMITED\",\"detail\":\"Too many login attempts; retry later\"}")
                    .getBytes(StandardCharsets.UTF_8);
            DataBuffer buffer = response.bufferFactory().wrap(body);
            return response.writeWith(reactor.core.publisher.Mono.just(buffer));
        };
    }

    /** Refills completely once {@code refillNanos} have passed since the window started. Thread-safe. */
    static final class Bucket {
        private int tokens;
        private long windowStart = System.nanoTime();

        Bucket(int capacity) {
            this.tokens = capacity;
        }

        synchronized boolean tryTake(int capacity, long refillNanos, long now) {
            if (now - windowStart >= refillNanos) {
                tokens = capacity;
                windowStart = now;
            }
            if (tokens > 0) {
                tokens--;
                return true;
            }
            return false;
        }
    }
}
