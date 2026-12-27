package dev.marregui.comando.claude;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.loop.Threads;

/** A statement sent to a cdb through its {@code /exec}: the one client of that call. Any thread. */
public final class CdbExec {

    private CdbExec() {
    }

    /**
     * Runs {@code sql} on the server at {@code base}, with {@code secret} as its bearer, none when it is empty; its
     * JSON. Waits at most {@code within} for the whole answer: the client's own timeout ends with the headers, so a
     * server that stalls in the body would hold the caller. An interrupt cancels the request.
     *
     * @throws IOException when no answer came in time, or one other than 200
     */
    public static JsonNode ask(
            final HttpClient http,
            final URI base,
            final String sql,
            final Duration within,
            final Optional<String> secret
    ) throws IOException, InterruptedException {
        final String query = URLEncoder.encode(sql, StandardCharsets.UTF_8).replace("+", "%20");
        final HttpRequest request = authorized(HttpRequest.newBuilder(base.resolve("/exec?query=" + query)), secret)
                .GET().build();
        // not sendAsync: the client completes its future on the common pool, so callers that hold every worker of that
        // pool would never see an answer that came
        final FutureTask<HttpResponse<String>> asked = new FutureTask<>(
                () -> http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)));
        Threads.fork("cdb-exec", asked);
        final HttpResponse<String> answer;
        try {
            answer = asked.get(within.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final TimeoutException _) {
            throw new HttpTimeoutException("cdb did not answer a query in time [within=" + within + ']');
        } catch (final ExecutionException e) {
            // as the client threw it: a caller tells a refused connection by its type
            if (e.getCause() instanceof IOException cause) {
                throw cause;
            }
            throw new IOException("cannot ask cdb", e.getCause());
        } finally {
            asked.cancel(true); // ends the request and its thread; no effect on an answer that came
        }
        if (answer.statusCode() != 200) {
            throw new IOException("cdb refused a query [status=" + answer.statusCode() + ", answer="
                    + shortened(answer.body()) + ']');
        }
        return Json.readTree(answer.body());
    }

    /** {@code request} with {@code secret} as {@code Authorization: Bearer}; unchanged when it is empty. */
    static HttpRequest.Builder authorized(final HttpRequest.Builder request, final Optional<String> secret) {
        secret.ifPresent(s -> request.header("Authorization", "Bearer " + s));
        return request;
    }

    /** What a server answered, on one line for the log: its first 300 characters, then "..." when it has more. */
    static String shortened(final String text) {
        final String flat = text.replace('\n', ' ').replace('\r', ' ');
        return flat.length() <= 300 ? flat : flat.substring(0, 300) + "...";
    }
}
