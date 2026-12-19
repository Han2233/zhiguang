package com.tongji.llm.rag;

import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.net.ssl.SSLHandshakeException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** One extra attempt at most, only at the initial read-only model boundary. */
final class ModelStream {
    private ModelStream() {}

    static Flux<String> start(Supplier<Flux<String>> send, Runnable verify) {
        return Flux.defer(() -> {
            long started = System.nanoTime();
            return Flux.defer(send).switchOnFirst((first, stream) -> {
                // Even an incomplete JSON prefix counts. Never splice responses together.
                if (!first.isOnError() || !transientFailure(first.getThrowable())
                        || System.nanoTime() - started > Duration.ofSeconds(6).toNanos()) return stream;
                return Mono.delay(Duration.ofMillis(ThreadLocalRandom.current().nextInt(200, 601)))
                        .then(Mono.fromRunnable(verify).subscribeOn(Schedulers.boundedElastic()))
                        .thenMany(Flux.defer(send));
            });
        });
    }

    private static boolean transientFailure(Throwable cause) {
        for (int i = 0; cause != null && i < 6; i++, cause = cause.getCause()) {
            if (cause instanceof WebClientResponseException response) {
                int status = response.getStatusCode().value();
                return (status == 502 || status == 503)
                        && !response.getHeaders().containsKey("Retry-After");
            }
            // JDK HttpClient reports a peer closing the socket before TLS completes.
            // Never retry a certificate, hostname, protocol or trust validation error.
            if (cause instanceof SSLHandshakeException handshake) {
                return handshake.getCause() == null
                        && "Remote host terminated the handshake".equals(handshake.getMessage());
            }
            if (cause instanceof ConnectException) return true;
        }
        return false;
    }
}
