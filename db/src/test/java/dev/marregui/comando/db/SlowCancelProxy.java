package dev.marregui.comando.db;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A loopback proxy in front of a Postgres-wire server that passes every connection through as it is, but holds a
 * connection that opens with a cancel request before passing it on. Optionally discards the first cancel with an
 * orderly close. A test can distinguish delivery after a delay from a cancel that never reaches the server.
 */
final class SlowCancelProxy implements AutoCloseable {

    /** The code a Postgres cancel request carries after its length (the protocol's CancelRequest message). */
    private static final int CANCEL_REQUEST_CODE = 80_877_102;
    /** A startup packet's length and code, the bytes read before a connection is known to be a cancel. */
    private static final int HEAD_BYTES = 8;
    private static final int COPY_BYTES = 8_192;
    /** Bounds the wait for the proxy's own threads at close; they end as soon as their sockets close. */
    private static final long CLOSE_SECONDS = 10L;

    private final AtomicInteger cancels = new AtomicInteger();
    private final Duration hold;
    private final boolean dropFirst;
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final ServerSocket server;
    private final int target;
    private final ExecutorService threads =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("slow-cancel-proxy-", 0).factory());

    SlowCancelProxy(final int target, final Duration hold) throws IOException {
        this(target, hold, false);
    }

    SlowCancelProxy(final int target, final Duration hold, final boolean dropFirst) throws IOException {
        this.target = target;
        this.hold = hold;
        this.dropFirst = dropFirst;
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        threads.submit(this::accept);
    }

    /**
     * Stops accepting, closes every connection and waits for the proxy's threads to end; an interrupt ends the wait
     * and stays set.
     */
    @Override
    public void close() throws IOException {
        server.close();
        for (final Socket socket : open) {
            socket.close();
        }
        threads.shutdown();
        try {
            if (!threads.awaitTermination(CLOSE_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the proxy's threads did not end [seconds=" + CLOSE_SECONDS + ']');
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    int port() {
        return server.getLocalPort();
    }

    /** How many cancel requests the proxy has received, including one it may discard. */
    int cancels() {
        return cancels.get();
    }

    /** Copies until {@code from} ends, then ends the output of {@code to}'s socket. */
    private static void copy(final InputStream from, final OutputStream to, final Socket toSocket) {
        final byte[] buffer = new byte[COPY_BYTES];
        try {
            int n;
            while ((n = from.read(buffer)) >= 0) {
                to.write(buffer, 0, n);
                to.flush();
            }
            toSocket.shutdownOutput();
        } catch (final IOException _) {
            // either side closed the connection
        }
    }

    private void accept() {
        try {
            while (true) {
                final Socket client = server.accept();
                open.add(client);
                threads.submit(() -> relay(client));
            }
        } catch (final SocketException _) {
            // close() closed the listening socket
        } catch (final IOException e) {
            throw new IllegalStateException("cannot accept a connection [port=" + port() + ']', e);
        }
    }

    private void relay(final Socket client) {
        Socket upstream = null;
        try (client) {
            upstream = new Socket(InetAddress.getLoopbackAddress(), target);
            open.add(upstream);
            final DataInputStream in = new DataInputStream(client.getInputStream());
            final byte[] head = new byte[HEAD_BYTES];
            in.readFully(head);
            final ByteBuffer header = ByteBuffer.wrap(head);
            if (header.getInt(Integer.BYTES) == CANCEL_REQUEST_CODE) {
                if (cancels.incrementAndGet() == 1 && dropFirst) {
                    // Consume the remainder before closing to model a discarded cancel with an orderly EOF.
                    in.skipNBytes(header.getInt(0) - HEAD_BYTES);
                    return;
                }
                Thread.sleep(hold);
            }
            final OutputStream toServer = upstream.getOutputStream();
            toServer.write(head);
            final Socket serverSide = upstream;
            threads.submit(() -> copy(in, toServer, serverSide));
            copy(upstream.getInputStream(), client.getOutputStream(), client);
        } catch (final IOException _) {
            // either side closed the connection
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            open.remove(client);
            if (upstream != null) {
                open.remove(upstream);
                try {
                    upstream.close();
                } catch (final IOException _) {
                    // closing a socket that failed is all that is left to do
                }
            }
        }
    }
}
