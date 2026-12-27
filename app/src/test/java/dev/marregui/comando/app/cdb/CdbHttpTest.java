package dev.marregui.comando.app.cdb;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.comando.core.json.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/// [CdbHttp]'s statements against a fake `/exec` on a free loopback port.
/// - an answer that trickles in past the bound counts as unanswered, though no single read waits that long
/// - a port no server can have, as a damaged `server.json` may name, counts as unanswered
/// - a closed one asks nothing more, and closing it twice is harmless
/// - an interrupted thread gets no answer and stays interrupted
class CdbHttpTest {

    private static final byte[] ANSWER = "{\"dataset\":[[1]]}".getBytes(StandardCharsets.UTF_8);
    /// Longer than a loopback answer takes on a loaded machine.
    private static final Duration AMPLE = Duration.ofSeconds(20);

    @TempDir
    Path folder;

    /// A server that sends its answer a byte every 100 ms, 1.7 s in all, is unanswered within 1 s: the bound is the
    /// whole answer's, not each read's.
    @Test
    void anAnswerThatTricklesPastTheBoundIsNone() throws Exception {
        final CountDownLatch over = new CountDownLatch(1);
        final HttpServer server = server(out -> {
            for (final byte b : ANSWER) {
                out.write(b);
                out.flush();
                // the pace of the answer, cut short once the test is over
                if (over.await(100, TimeUnit.MILLISECONDS)) {
                    return;
                }
            }
        });
        try (final CdbHttp http = new CdbHttp(folder)) {
            assertThat(http.exec(server.getAddress().getPort(), "SELECT 1", Duration.ofSeconds(1))).isNull();
        } finally {
            over.countDown();
            server.stop(0);
        }
    }

    /// Ports below 1 and above 65535 are answered null, as a server that is not there, and throw nothing.
    @Test
    void aPortNoServerCanHaveIsUnanswered() {
        try (final CdbHttp http = new CdbHttp(folder)) {
            for (final int port : new int[] {Integer.MIN_VALUE, -1, 0, 65_536}) {
                assertThat(http.exec(port, "SELECT 1", AMPLE)).as("port %d", port).isNull();
            }
        }
    }

    /// The same server answers before the close and not after it; a second close does nothing.
    @Test
    void aClosedOneAsksNothing() throws IOException {
        final HttpServer server = server(out -> out.write(ANSWER));
        final int port = server.getAddress().getPort();
        final CdbHttp http = new CdbHttp(folder);
        try {
            final JsonNode before = http.exec(port, "SELECT 1", AMPLE);
            assertThat(before).isNotNull();
            assertThat(before.path("dataset").path(0).path(0).asInt(0)).isEqualTo(1);

            http.close();
            http.close();

            assertThat(http.exec(port, "SELECT 1", AMPLE)).isNull();
        } finally {
            http.close();
            server.stop(0);
        }
    }

    /// A statement on an interrupted thread is unanswered, and the thread is still interrupted after it, so the wait
    /// that follows it in a start ends at once.
    @Test
    void anInterruptedThreadGetsNoAnswerAndStaysInterrupted() throws IOException {
        final CountDownLatch over = new CountDownLatch(1);
        // no answer before the test is over, so none can come ahead of the wait the interrupt ends
        final HttpServer server = server(_ -> over.await(AMPLE.toSeconds(), TimeUnit.SECONDS));
        try (final CdbHttp http = new CdbHttp(folder)) {
            Thread.currentThread().interrupt();

            final JsonNode answer = http.exec(server.getAddress().getPort(), "SELECT 1", AMPLE);

            assertThat(Thread.interrupted()).as("still interrupted").isTrue();
            assertThat(answer).isNull();
        } finally {
            over.countDown();
            server.stop(0);
        }
    }

    /// A server on a free loopback port whose `/exec` answers 200 with what `body` writes.
    private static HttpServer server(final Body body) throws IOException {
        final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/exec", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (final OutputStream out = exchange.getResponseBody()) {
                body.write(out);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        return server;
    }

    /// What the fake server writes as its answer.
    @FunctionalInterface
    private interface Body {
        void write(OutputStream out) throws IOException, InterruptedException;
    }
}
