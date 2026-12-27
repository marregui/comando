package dev.marregui.comando.claude;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.Threads;

import static org.assertj.core.api.Assertions.assertThat;

/// [CdbExec] bounds the whole answer of a cdb, not its headers alone. What it sends and how it reads an answer or a
/// refusal is covered by [MetricsSinkTest], whose sink asks through it.
class CdbExecTest {

    /// A server that sends its headers and part of the body, then nothing, holds the caller no longer than it allows,
    /// and the request's thread ends with the call.
    @Test
    void aStalledBodyEndsAtTheBound() throws Exception {
        final CountDownLatch over = new CountDownLatch(1);
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/exec", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("{\"dataset\":".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try {
                if (!over.await(30, TimeUnit.SECONDS)) {
                    throw new IOException("the test did not end");
                }
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        final HttpClient http = HttpClient.newHttpClient();
        try {
            final URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            final CompletableFuture<Object> asked = CompletableFuture.supplyAsync(() -> {
                try {
                    return CdbExec.ask(http, base, "SELECT 1", Duration.ofMillis(300), Optional.empty());
                } catch (final IOException e) {
                    return e;
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return "interrupted";
                }
            });

            assertThat(asked.get(10, TimeUnit.SECONDS)).isInstanceOf(HttpTimeoutException.class);
            Awaitility.await("the request's thread ended").atMost(Duration.ofSeconds(10))
                    .until(() -> Threads.alive("cdb-exec").isEmpty());
        } finally {
            over.countDown();
            http.shutdownNow();
            server.stop(0);
        }
    }

    /// An answer reaches its caller while every worker of the common pool is blocked, as two starts that wait for one
    /// lock block both workers of a machine with three processors.
    @Test
    void anAnswerNeedsNoWorkerOfTheCommonPool() throws Exception {
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/exec", exchange -> {
            final byte[] answer = "{\"dataset\":[[1]]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        final HttpClient http = HttpClient.newHttpClient();
        final int workers = ForkJoinPool.commonPool().getParallelism();
        final CountDownLatch blocked = new CountDownLatch(workers);
        final CountDownLatch over = new CountDownLatch(1);
        try {
            for (int w = 0; w < workers; w++) {
                ForkJoinPool.commonPool().execute(() -> {
                    blocked.countDown();
                    try {
                        over.await(30, TimeUnit.SECONDS);
                    } catch (final InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertThat(blocked.await(10, TimeUnit.SECONDS)).as("every worker is blocked").isTrue();

            final URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            final JsonNode answer = CdbExec.ask(http, base, "SELECT 1", Duration.ofSeconds(5), Optional.empty());

            assertThat(answer.path("dataset").path(0).path(0).asInt()).isEqualTo(1);
        } finally {
            over.countDown();
            http.shutdownNow();
            server.stop(0);
        }
    }
}
