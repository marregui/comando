package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import dev.marregui.comando.core.loop.Threads;

import static org.assertj.core.api.Assertions.assertThat;

/// The promotion listener fences stale turns and shares its lifetime across run registrations.
class TurnEffortEndpointTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String LISTENER = "turn-effort-listener-adapter";
    private static final String REQUEST = "turn-effort-request-adapter";

    /// The command arrives during the first turn. Its strand task runs after the next turn starts.
    @Test
    void rejectsARequestQueuedBehindATurnChange() throws Exception {
        final ArrayBlockingQueue<Runnable> strand = new ArrayBlockingQueue<>(1);
        final List<TurnEffortEndpoint.Turn> promoted = new ArrayList<>();
        final TurnEffortEndpoint.Turn first = new TurnEffortEndpoint.Turn("thread", "first");
        final TurnEffortEndpoint.Turn next = new TurnEffortEndpoint.Turn("thread", "next");
        try (final TurnEffortEndpoint endpoint = new TurnEffortEndpoint(TurnEffortEndpoint.TIMEOUT);
                final TurnEffortEndpoint.Registration run = endpoint.register(strand::add, (turn, result) -> {
                    promoted.add(turn);
                    result.complete(true);
                })) {
            run.publish(first);
            invokeOnStrand(run, strand, () -> run.publish(next), 1);
            assertThat(promoted).isEmpty();

            invokeOnStrand(run, strand, () -> { }, 0);
            assertThat(promoted).containsExactly(next);
        }
    }

    /// Both runs share one listener. Revoking either token leaves the other working, and close joins its threads.
    @Test
    void sharesOneLazyListenerAndRevokesEachRun() throws Exception {
        final List<Thread> listeners = Threads.alive(LISTENER);
        try (final TurnEffortEndpoint endpoint = new TurnEffortEndpoint(TurnEffortEndpoint.TIMEOUT)) {
            assertThat(Threads.alive(LISTENER)).containsExactlyElementsOf(listeners);
            try (final TurnEffortEndpoint.Registration second =
                    endpoint.register(Runnable::run, (_, result) -> result.complete(true))) {
                second.publish(new TurnEffortEndpoint.Turn("thread-b", "two"));
                final String revokedCommand;
                try (final TurnEffortEndpoint.Registration first =
                        endpoint.register(Runnable::run, (_, result) -> result.complete(true))) {
                    revokedCommand = first.command();
                    first.publish(new TurnEffortEndpoint.Turn("thread-a", "one"));
                    assertThat(Threads.alive(LISTENER)).hasSize(listeners.size() + 1);
                    assertThat(runCommand(revokedCommand)).isZero();
                    assertThat(runCommand(second.command())).isZero();
                }
                assertThat(runCommand(revokedCommand)).isEqualTo(1);
                assertThat(runCommand(second.command())).isZero();
            }
        }
        assertThat(Threads.alive(LISTENER)).containsExactlyElementsOf(listeners);
        assertThat(Threads.alive(REQUEST)).isEmpty();
    }

    /// An accept failure retires the old command, and the next registration gets a working listener.
    @Test
    void replacesListenerAfterAcceptFails() throws Exception {
        final AtomicBoolean failFirstAccept = new AtomicBoolean(true);
        final CompletableFuture<Thread> failedListener = new CompletableFuture<>();
        try (final TurnEffortEndpoint endpoint = new TurnEffortEndpoint(TurnEffortEndpoint.TIMEOUT, socket -> {
            if (failFirstAccept.getAndSet(false)) {
                failedListener.complete(Thread.currentThread());
                throw new IOException("injected accept failure");
            }
            return socket.accept();
        });
                final TurnEffortEndpoint.Registration oldRun =
                        endpoint.register(Runnable::run, (_, result) -> result.complete(true))) {
            oldRun.publish(new TurnEffortEndpoint.Turn("thread", "old"));
            final Thread worker = failedListener.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(worker.join(WAIT)).isTrue();

            try (final TurnEffortEndpoint.Registration newRun =
                    endpoint.register(Runnable::run, (_, result) -> result.complete(true))) {
                newRun.publish(new TurnEffortEndpoint.Turn("thread", "new"));
                assertThat(runCommand(newRun.command())).isZero();
                assertThat(runCommand(oldRun.command())).isEqualTo(1);
            }
        }
    }

    static int runCommand(final String command) throws IOException, InterruptedException {
        final Process client = new ProcessBuilder("/bin/sh", "-c", command).start();
        try {
            assertThat(client.waitFor(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            return client.exitValue();
        } finally {
            if (client.isAlive()) {
                client.destroyForcibly();
            }
        }
    }

    private static void invokeOnStrand(
            final TurnEffortEndpoint.Registration run,
            final ArrayBlockingQueue<Runnable> strand,
            final Runnable beforeDispatch,
            final int expectedExit
    ) throws IOException, InterruptedException {
        final Process client = new ProcessBuilder("/bin/sh", "-c", run.command()).start();
        try {
            final Runnable request = strand.poll(WAIT.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(request).isNotNull();
            beforeDispatch.run();
            request.run();
            assertThat(client.waitFor(WAIT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            assertThat(client.exitValue()).isEqualTo(expectedExit);
        } finally {
            if (client.isAlive()) {
                client.destroyForcibly();
            }
        }
    }
}
