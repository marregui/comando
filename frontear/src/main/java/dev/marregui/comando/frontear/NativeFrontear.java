package dev.marregui.comando.frontear;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import dev.marregui.comando.core.json.Json;
import dev.marregui.comando.core.json.JsonNode;
import dev.marregui.comando.core.json.ObjectNode;
import dev.marregui.comando.core.loop.Errands;
import dev.marregui.comando.frontear.protocol.MqttClient;
import dev.marregui.comando.frontear.protocol.Packet;

/**
 * Owns an Odin frontear child. MQTT remains the data and signed control channel.
 * The child's standard input and output carry supervision and watch requests.
 */
public final class NativeFrontear implements AutoCloseable {

    /** The child restores its links before announcing readiness. */
    private static final Duration START_WITHIN = Duration.ofSeconds(8);
    /** Bounds a request to the child and its local MQTT control client. */
    private static final Duration CALL_WITHIN = Duration.ofSeconds(3);
    /** The standalone node documents a ten-second shutdown bound. */
    private static final Duration STOP_WITHIN = Duration.ofSeconds(10);
    /** Match the regular MQTT keep-alive of a frontear link. */
    private static final int CONTROL_KEEP_ALIVE_SECONDS = 30;
    /** The native administration reader's frame, including the newline. */
    private static final int MAX_REQUEST_BYTES = 8192;

    private final String node;
    private final Process process;
    private final BufferedWriter input;
    private final Errands output;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean outputEnded = new AtomicBoolean();
    private final AtomicBoolean controlEnded = new AtomicBoolean();
    private final CompletableFuture<Integer> ready = new CompletableFuture<>();
    private final AtomicReference<Pending> waiting = new AtomicReference<>();
    private final ReentrantLock requests = new ReentrantLock();
    // The host serialises control setup and close. Only its observation reader uses request independently.
    private MqttClient control;
    private long callId;
    private int port;

    private NativeFrontear(final String node, final Process process) {
        this.node = node;
        this.process = process;
        input = process.outputWriter(StandardCharsets.UTF_8);
        output = new Errands("frontear-native-" + node);
        output.start("frontear-native-output-" + node, this::readOutput);
    }

    /** Starts a child on a loopback port and waits for its readiness record. */
    public static NativeFrontear start(
            final Path executable,
            final String node,
            final int port,
            final Path data,
            final Path publicKey
    ) throws IOException, InterruptedException {
        final Process process = new ProcessBuilder(executable.toAbsolutePath().toString(), node,
                Integer.toString(port), data.toAbsolutePath().toString(), publicKey.toAbsolutePath().toString(),
                "--named-links", "--hold-links", "--managed").redirectError(ProcessBuilder.Redirect.INHERIT).start();
        NativeFrontear nativeNode = null;
        try {
            nativeNode = new NativeFrontear(node, process);
            nativeNode.port = await(nativeNode.ready, START_WITHIN);
            if (nativeNode.port <= 0 || nativeNode.port > 65_535 || (port != 0 && nativeNode.port != port)) {
                throw new IOException("invalid native frontear port [node=" + node + ", port=" + nativeNode.port + ']');
            }
            return nativeNode;
        } catch (final IOException | InterruptedException | RuntimeException | Error failure) {
            try {
                if (nativeNode != null) {
                    nativeNode.close();
                } else {
                    process.toHandle().destroyForcibly();
                }
            } catch (final RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Installs the reply subscription before the host sends its first signed control request. */
    public void control(final String replyTopic, final Consumer<Packet.Publish> replies)
            throws IOException, InterruptedException {
        final MqttClient mqtt = new MqttClient(new MqttClient.Options("127.0.0.1", port, "control-" + node,
                CONTROL_KEEP_ALIVE_SECONDS, Packet.PROTOCOL_MAXIMUM_PACKET_SIZE, null), new MqttClient.Handler() {
                    @Override
                    public void connected() {
                    }

                    @Override
                    public void message(final Packet.Publish message) {
                        replies.accept(message);
                    }

                    @Override
                    public Duration disconnected(final int attempts, final Throwable cause) {
                        // The host's existing generation lifecycle restores the signed reply subscription.
                        controlEnded.set(true);
                        return null;
                    }
                }, Runnable::run);
        boolean attached = false;
        try {
            await(mqtt.connect(), CALL_WITHIN);
            await(mqtt.subscribe(replyTopic, 1), CALL_WITHIN);
            control = mqtt;
            attached = true;
        } finally {
            if (!attached) {
                mqtt.close();
            }
        }
    }

    public int port() {
        return port;
    }

    public boolean running() {
        return !outputEnded.get() && !controlEnded.get() && process.isAlive();
    }

    public CompletableFuture<Integer> publish(final Packet.Publish message) {
        return control.publishAcknowledged(message);
    }

    /** Serialises requests while the output reader delivers their independently correlated replies. */
    public JsonNode request(final ObjectNode command) throws IOException, InterruptedException {
        final long deadlineNanos = System.nanoTime() + CALL_WITHIN.toNanos();
        if (!requests.tryLock(CALL_WITHIN.toNanos(), TimeUnit.NANOSECONDS)) {
            throw new IOException("native frontear request queue timed out [node=" + node + ']');
        }
        try {
            if (closed.get() || !running()) {
                throw new IOException("native frontear is down [node=" + node + ']');
            }
            final long id = ++callId;
            final String line = Json.write(command.put("id", id));
            if (line.getBytes(StandardCharsets.UTF_8).length >= MAX_REQUEST_BYTES) {
                throw new IOException("native frontear command too large [node=" + node + ", maxBytes="
                        + MAX_REQUEST_BYTES + ']');
            }
            final CompletableFuture<JsonNode> reply = new CompletableFuture<>();
            final Pending pending = new Pending(id, reply);
            waiting.set(pending);
            try {
                if (output.start("frontear-native-send-" + node, () -> write(line, reply)) == null) {
                    throw new IOException("native frontear administration closed [node=" + node + ']');
                }
                final JsonNode row = reply.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (!row.path("ok").asBoolean(false)) {
                    throw new IOException("native frontear refused command [node=" + node + ", cause="
                            + row.path("reason").asString("") + ']');
                }
                return row.path("result");
            } catch (final ExecutionException e) {
                throw new IOException("native frontear command failed [node=" + node + ']', e.getCause());
            } catch (final TimeoutException | InterruptedException e) {
                outputEnded.set(true);
                // ProcessHandle signals without closing the Process streams or taking the writer's lock.
                process.toHandle().destroyForcibly();
                if (e instanceof final InterruptedException interrupted) {
                    throw interrupted;
                }
                throw new IOException("native frontear command timed out [node=" + node + ']', e);
            } finally {
                waiting.compareAndSet(pending, null);
            }
        } finally {
            requests.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        RuntimeException failure = null;
        try {
            if (control != null) {
                control.close();
            }
        } catch (final RuntimeException error) {
            failure = error;
        }
        try {
            stopProcess();
        } catch (final RuntimeException error) {
            if (failure == null) {
                failure = error;
            } else {
                failure.addSuppressed(error);
            }
        } finally {
            output.close();
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static <T> T await(final CompletableFuture<T> result, final Duration within)
            throws IOException, InterruptedException {
        try {
            return result.get(within.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final ExecutionException e) {
            throw new IOException("native frontear response failed", e.getCause());
        } catch (final TimeoutException e) {
            throw new IOException("native frontear response timed out [limitMs=" + within.toMillis() + ']', e);
        }
    }

    private void readOutput() {
        IOException failure = new IOException("native frontear output closed [node=" + node + ']');
        try (final BufferedReader lines = process.inputReader(StandardCharsets.UTF_8)) {
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                if (!line.startsWith("{")) {
                    continue;
                }
                final JsonNode row = Json.readTree(line);
                if (row.path("ready").asBoolean(false)) {
                    ready.complete(row.path("port").asInt());
                } else {
                    final Pending pending = waiting.get();
                    if (pending != null && pending.id() == row.path("id").asLong()) {
                        pending.reply().complete(row);
                    }
                }
            }
        } catch (final IOException | RuntimeException error) {
            failure = new IOException("native frontear output failed [node=" + node + ']', error);
        } finally {
            outputEnded.set(true);
            ready.completeExceptionally(failure);
            final Pending pending = waiting.get();
            if (pending != null) {
                pending.reply().completeExceptionally(failure);
            }
        }
    }

    private void stopProcess() {
        final CompletableFuture<Void> inputClosed = new CompletableFuture<>();
        output.start("frontear-native-stdin-close-" + node, () -> closeInput(inputClosed));
        boolean forced = false;
        try {
            if (!process.waitFor(STOP_WITHIN.toMillis(), TimeUnit.MILLISECONDS)) {
                forced = true;
                process.toHandle().destroyForcibly();
                if (!process.waitFor(CALL_WITHIN.toMillis(), TimeUnit.MILLISECONDS)) {
                    throw new IllegalStateException("native frontear did not exit [node=" + node + ']');
                }
            }
            final int exit = process.exitValue();
            if (exit != 0 || forced) {
                throw new IllegalStateException("native frontear did not stop cleanly [node=" + node + ", exit="
                        + exit + ", forced=" + forced + ']');
            }
            await(inputClosed, CALL_WITHIN);
        } catch (final InterruptedException error) {
            process.toHandle().destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("native frontear stop interrupted [node=" + node + ']', error);
        } catch (final IOException error) {
            throw new IllegalStateException("native frontear input did not close [node=" + node + ']', error);
        }
    }

    private void closeInput(final CompletableFuture<Void> closedInput) {
        try {
            input.close();
            closedInput.complete(null);
        } catch (final IOException error) {
            closedInput.completeExceptionally(error);
        }
    }

    private void write(final String line, final CompletableFuture<JsonNode> reply) {
        try {
            input.write(line);
            input.write('\n');
            input.flush();
        } catch (final IOException error) {
            outputEnded.set(true);
            reply.completeExceptionally(error);
        }
    }

    private record Pending(long id, CompletableFuture<JsonNode> reply) {
    }
}
