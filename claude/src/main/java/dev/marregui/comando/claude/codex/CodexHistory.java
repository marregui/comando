package dev.marregui.comando.claude.codex;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import dev.marregui.comando.core.json.ArrayNode;
import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;

/** A stored Codex thread: its turns read from a server, page by page, and replayed as the live turns showed them. */
final class CodexHistory {

    private static final String HISTORY_METHOD = "thread/turns/list";
    /** The documented app-server history page size. */
    private static final int HISTORY_PAGE_SIZE = 50;
    /** JSON-RPC method not found, and invalid request, which 0.172.0 sends for an unknown method. */
    private static final Set<Integer> LEGACY_REQUEST_CODES = Set.of(-32601, -32600);

    private CodexHistory() {
    }

    /**
     * Reads complete turns oldest first, all within {@code waitMillis}; older servers only offer the one-shot history
     * method.
     */
    static CompletableFuture<JsonNode> readTurns(final CodexRpc rpc, final String threadId, final long waitMillis) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        final Set<String> seen = new LinkedHashSet<>();
        return readPage(rpc, threadId, "", Json.array(), seen, deadlineNanos)
                .exceptionallyCompose(error -> {
                    if (seen.isEmpty() && legacyRequestError(error)) {
                        final ObjectNode params = Json.object().put("threadId", threadId).put("includeTurns", true);
                        return rpc.request("thread/read", params)
                                .orTimeout(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS)
                                .thenApply(result -> {
                                    if (result.path("thread").path("turns") instanceof ArrayNode legacyTurns) {
                                        return legacyTurns;
                                    }
                                    throw new IllegalStateException("missing Codex history [thread=" + threadId + ']');
                                });
                    }
                    return CompletableFuture.failedFuture(error);
                });
    }

    /** Whether {@code error} is the answer of a server too old to know the method it was asked. */
    static boolean legacyRequestError(final Throwable error) {
        final Throwable cause = error instanceof CompletionException ? error.getCause() : error;
        return cause instanceof CodexRpc.Failure failure && LEGACY_REQUEST_CODES.contains(failure.code());
    }

    /** Each stored turn's items, as the live turn showed them ({@code seen} sees each first), then a turn end. */
    static void replay(
            final CodexEvents events,
            final JsonNode turns,
            final String origin,
            final String threadId,
            final Consumer<JsonNode> seen
    ) {
        for (final JsonNode turn : turns) {
            for (final JsonNode item : turn.path("items")) {
                if ("userMessage".equals(item.path("type").asString(""))) {
                    events.prompt(userText(item), origin, false);
                } else {
                    seen.accept(item);
                    events.notification("item/completed", Json.object().set("item", item));
                }
            }
            events.notification(CodexMapper.HISTORY_TURN_ENDED,
                    Json.object().put("threadId", threadId).set("turn", turn));
        }
    }

    /** The text parts of a stored {@code userMessage} item, one per line. */
    private static String userText(final JsonNode item) {
        final StringBuilder sb = new StringBuilder();
        for (final JsonNode part : item.path("content")) {
            if ("text".equals(part.path("type").asString(""))) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(part.path("text").asString(""));
            }
        }
        return sb.toString();
    }

    private static CompletableFuture<JsonNode> readPage(
            final CodexRpc rpc,
            final String threadId,
            final String cursor,
            final ArrayNode turns,
            final Set<String> seen,
            final long deadlineNanos
    ) {
        final long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) {
            return CompletableFuture.failedFuture(new TimeoutException(
                    "Codex history read timed out [thread=" + threadId + ']'));
        }
        final ObjectNode params = Json.object().put("threadId", threadId).put("sortDirection", "asc")
                .put("itemsView", "full").put("limit", HISTORY_PAGE_SIZE);
        if (!cursor.isEmpty()) {
            params.put("cursor", cursor);
        }
        final CompletableFuture<ObjectNode> pendingPage = rpc.request(HISTORY_METHOD, params)
                .orTimeout(remainingNanos, TimeUnit.NANOSECONDS);
        return pendingPage.thenCompose(result -> {
            if (!(result.path("data") instanceof ArrayNode page)) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "missing Codex history page [thread=" + threadId + ']'));
            }
            final JsonNode nextCursor = result.path("nextCursor");
            if (!nextCursor.isMissingNode() && !nextCursor.isNull() && !nextCursor.isString()) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "invalid Codex history cursor [thread=" + threadId + ']'));
            }
            turns.addAll(page);
            final String next = nextCursor.asString("");
            if (next.isEmpty()) {
                return CompletableFuture.completedFuture(turns);
            }
            if (!seen.add(next)) {
                return CompletableFuture.failedFuture(new IllegalStateException(
                        "repeated Codex history cursor [thread=" + threadId + ']'));
            }
            return readPage(rpc, threadId, next, turns, seen, deadlineNanos);
        });
    }
}
