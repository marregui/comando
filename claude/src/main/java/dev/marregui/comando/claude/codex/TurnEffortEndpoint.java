package dev.marregui.comando.claude.codex;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.comando.core.loop.Errands;

/** The adapter's loopback listener. A client writes its run token and receives a one-line result. */
final class TurnEffortEndpoint implements AutoCloseable {

    static final Duration TIMEOUT = Duration.ofSeconds(5); // keep the existing local RPC allowance

    private static final System.Logger LOG = System.getLogger(TurnEffortEndpoint.class.getName());
    private static final String LOOPBACK = "127.0.0.1";
    private static final int TOKEN_BYTES = 36; // the ASCII length of a UUID
    // Small unmeasured burst allowance across runs. Excess connections are closed on accept.
    private static final int MAX_CONNECTIONS = 8;

    private final SocketAcceptor acceptor;
    private final Semaphore connections = new Semaphore(MAX_CONNECTIONS);
    private final Errands errands = new Errands("turn-effort-adapter");
    private final Map<String, Registration> registrations = new ConcurrentHashMap<>();
    private final Duration timeout;
    private ServerSocket listener;
    private boolean closed;

    TurnEffortEndpoint(final Duration timeout) {
        this(timeout, ServerSocket::accept);
    }

    @TestOnly
    TurnEffortEndpoint(final Duration timeout, final SocketAcceptor acceptor) {
        this.acceptor = acceptor;
        this.timeout = timeout;
    }

    @Override
    public void close() {
        final ServerSocket stopping;
        final List<Registration> revoking;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            stopping = listener;
            listener = null;
            revoking = new ArrayList<>(registrations.values());
            registrations.clear();
        }
        try {
            revoking.forEach(Registration::close);
            if (stopping != null) {
                stopping.close();
            }
        } catch (final IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot close effort listener", e);
        } finally {
            errands.close();
        }
    }

    synchronized Registration register(
            final Consumer<Runnable> dispatch,
            final BiConsumer<Turn, CompletableFuture<Boolean>> promote
    ) throws IOException {
        if (closed) {
            throw new IOException("effort listener is closed");
        }
        if (listener == null) {
            final ServerSocket opened = new ServerSocket(0, MAX_CONNECTIONS, InetAddress.ofLiteral(LOOPBACK));
            try {
                errands.start("turn-effort-listener-adapter", () -> accept(opened));
                listener = opened;
            } catch (final RuntimeException | Error e) {
                try {
                    opened.close();
                } catch (final IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
                throw e;
            }
        }
        final String token = UUID.randomUUID().toString();
        final Registration registration = new Registration(token, listener.getLocalPort(), dispatch, promote);
        registrations.put(token, registration);
        return registration;
    }

    private void accept(final ServerSocket socket) {
        try {
            while (!socket.isClosed()) {
                final Socket client = acceptor.accept(socket);
                if (!connections.tryAcquire()) {
                    client.close();
                    continue;
                }
                boolean started = false;
                try {
                    started = errands.start("turn-effort-request-adapter", () -> handle(client)) != null;
                } finally {
                    if (!started) {
                        connections.release();
                        client.close();
                    }
                }
            }
        } catch (final IOException e) {
            final int port = socket.getLocalPort();
            final List<Registration> revoking;
            synchronized (this) {
                if (listener != socket) {
                    return;
                }
                // Commands embed this port, so detach its registrations before another listener can open.
                listener = null;
                revoking = new ArrayList<>(registrations.values());
                registrations.clear();
                try {
                    socket.close();
                } catch (final IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            revoking.forEach(Registration::close);
            LOG.log(System.Logger.Level.WARNING, "cannot accept effort requests [port=" + port + ']', e);
        }
    }

    private void handle(final Socket client) {
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        try (client) {
            final long deadlineNanos = System.nanoTime() + timeout.toNanos();
            final byte[] token = new byte[TOKEN_BYTES];
            final InputStream input = client.getInputStream();
            int read = 0;
            while (read < token.length) {
                final long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMillis <= 0) {
                    return;
                }
                client.setSoTimeout(Math.toIntExact(remainingMillis));
                final int count = input.read(token, read, token.length - read);
                if (count < 0) {
                    return;
                }
                read += count;
            }
            final Registration registration = registrations.get(new String(token, StandardCharsets.US_ASCII));
            if (registration != null) {
                registration.request(result);
            } else {
                result.complete(false);
            }
            boolean applied = false;
            try {
                applied = result.get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (final TimeoutException _) {
                result.complete(false);
            }
            client.getOutputStream().write((applied ? "applied\n" : "rejected\n").getBytes(StandardCharsets.US_ASCII));
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        } catch (final IOException | ExecutionException e) {
            LOG.log(System.Logger.Level.DEBUG, "cannot answer effort request", e);
        } finally {
            result.complete(false);
            connections.release();
        }
    }

    @FunctionalInterface
    interface SocketAcceptor {
        Socket accept(final ServerSocket socket) throws IOException;
    }

    record Turn(String threadId, String turnId) {
    }

    final class Registration implements AutoCloseable {

        private final String token;
        private final int port;
        private final Consumer<Runnable> dispatch;
        private final BiConsumer<Turn, CompletableFuture<Boolean>> promote;
        /** The session strand publishes the target, and the request worker snapshots it under this lock. */
        private Turn turn;
        private CompletableFuture<Boolean> pending;
        private boolean revoked;

        private Registration(
                final String token,
                final int port,
                final Consumer<Runnable> dispatch,
                final BiConsumer<Turn, CompletableFuture<Boolean>> promote
        ) {
            this.token = token;
            this.port = port;
            this.dispatch = dispatch;
            this.promote = promote;
        }

        @Override
        public void close() {
            final CompletableFuture<Boolean> stopping;
            synchronized (this) {
                revoked = true;
                turn = null;
                stopping = pending;
                pending = null;
            }
            registrations.remove(token, this);
            if (stopping != null) {
                stopping.complete(false);
            }
        }

        String command() {
            return "bash -c 'exec 3<>/dev/tcp/" + LOOPBACK + '/' + port + " && printf %s " + token
                    + " >&3 && read -r -t " + (timeout.toSeconds() + 1) + " reply <&3 && test \"$reply\" = applied'";
        }

        synchronized void publish(final Turn active) {
            if (!revoked) {
                turn = active;
            }
        }

        private void request(final CompletableFuture<Boolean> result) {
            final Turn target;
            synchronized (this) {
                target = pending == null ? turn : null;
                if (target != null) {
                    pending = result;
                }
            }
            if (target == null) {
                result.complete(false);
                return;
            }
            dispatch.accept(() -> {
                // Hold admission until the strand takes the task even if the client has already timed out.
                result.whenComplete((_, _) -> clear(result));
                if (!result.isDone() && isCurrent(target)) {
                    promote.accept(target, result);
                } else {
                    result.complete(false);
                }
            });
        }

        private synchronized boolean isCurrent(final Turn target) {
            return target.equals(turn);
        }

        private synchronized void clear(final CompletableFuture<Boolean> result) {
            if (pending == result) {
                pending = null;
            }
        }
    }
}
