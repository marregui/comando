package dev.marregui.comando.db;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.sql.SQLException;
import javax.net.SocketFactory;

import org.postgresql.PGConnection;

/**
 * Public because pgjdbc loads its socket factory by name. For a tracked cancel, exposes the peer's EOF that pgjdbc's
 * cancel call otherwise cannot distinguish from a swallowed I/O error. Other calls use the default socket factory.
 */
public final class CancelSockets extends SocketFactory {

    private static final SocketFactory DEFAULT = SocketFactory.getDefault();
    private static final ScopedValue<Receipt> RECEIPT = ScopedValue.newInstance();

    @Override
    public Socket createSocket() throws IOException {
        return RECEIPT.isBound() ? new CancelSocket(RECEIPT.get()) : DEFAULT.createSocket();
    }

    @Override
    public Socket createSocket(final String host, final int port) throws IOException {
        return DEFAULT.createSocket(host, port);
    }

    @Override
    public Socket createSocket(final InetAddress host, final int port) throws IOException {
        return DEFAULT.createSocket(host, port);
    }

    @Override
    public Socket createSocket(final String host, final int port, final InetAddress local, final int localPort)
            throws IOException {
        return DEFAULT.createSocket(host, port, local, localPort);
    }

    @Override
    public Socket createSocket(final InetAddress host, final int port, final InetAddress local, final int localPort)
            throws IOException {
        return DEFAULT.createSocket(host, port, local, localPort);
    }

    static boolean send(final PGConnection connection, final int readTimeoutMillis) throws SQLException {
        final Receipt receipt = new Receipt(readTimeoutMillis);
        ScopedValue.where(RECEIPT, receipt).call(() -> {
            connection.cancelQuery();
            return null;
        });
        return receipt.eof;
    }

    private static final class Receipt {

        private final int readTimeoutMillis;
        private boolean eof;

        Receipt(final int readTimeoutMillis) {
            this.readTimeoutMillis = readTimeoutMillis;
        }
    }

    private static final class CancelSocket extends Socket {

        private final Receipt receipt;

        CancelSocket(final Receipt receipt) {
            this.receipt = receipt;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return new FilterInputStream(super.getInputStream()) {
                @Override
                public int read() throws IOException {
                    return received(in.read());
                }

                @Override
                public int read(final byte[] bytes, final int offset, final int size) throws IOException {
                    return received(in.read(bytes, offset, size));
                }

                private int received(final int count) {
                    receipt.eof |= count == -1;
                    return count;
                }
            };
        }

        @Override
        public void setSoTimeout(final int timeoutMillis) throws SocketException {
            super.setSoTimeout(timeoutMillis == 0 ? 0 : receipt.readTimeoutMillis);
        }
    }
}
