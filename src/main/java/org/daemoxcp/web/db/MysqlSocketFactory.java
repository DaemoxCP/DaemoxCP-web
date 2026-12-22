package org.daemoxcp.web.db;

import com.mysql.cj.conf.PropertySet;
import com.mysql.cj.protocol.ServerSession;
import com.mysql.cj.protocol.SocketConnection;
import com.mysql.cj.protocol.SocketFactory;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Connector/J's way to the local MySQL (MysqlLocal): its Unix socket, once the listener is known to be MySQL's user.
 * Connector/J has no Unix sockets of its own; it asks a SocketFactory for a java.net.Socket, and this one is a Socket over
 * a Unix SocketChannel (ChannelSocket) with only what Connector/J uses: the two streams, the read timeout, the closing.
 */
public final class MysqlSocketFactory implements SocketFactory {

    private ChannelSocket socket;

    public MysqlSocketFactory() {}

    @Override
    @SuppressWarnings("unchecked")
    public <T extends Closeable> T connect(String host, int port, PropertySet props, int loginTimeout) throws IOException {
        socket = new ChannelSocket(MysqlLocal.open());
        return (T) socket;
    }

    /** Never asked with sslMode=DISABLED; if it were, no TLS is made here: the socket is MySQL's already. */
    @Override
    public <T extends Closeable> T performTlsHandshake(SocketConnection connection, ServerSession session) throws IOException {
        throw new IOException("no TLS on MySQL's socket: the listener is checked instead");
    }

    /**
     * A Socket over a Unix SocketChannel. A read waits at most the timeout Connector/J sets (socketTimeout): then the
     * connection is closed and the read ends with SocketTimeoutException, as Connector/J expects of a socket.
     */
    static final class ChannelSocket extends Socket {
        private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mysql-socket-timeout");
            t.setDaemon(true);
            return t;
        });

        private final SocketChannel channel;
        private final InputStream in;
        private final OutputStream out;
        private volatile int timeout;
        private volatile boolean timedOut, closed, inputShut, outputShut;

        ChannelSocket(SocketChannel channel) {
            this.channel = channel;
            InputStream raw = Channels.newInputStream(channel);
            OutputStream rawOut = Channels.newOutputStream(channel);
            this.in = new InputStream() {
                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    int n = read(one, 0, 1);
                    return n < 0 ? -1 : one[0] & 0xff;
                }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    int t = timeout;
                    if (t <= 0) return raw.read(b, off, len);
                    ScheduledFuture<?> deadline = TIMER.schedule(() -> { timedOut = true; quietlyClose(); }, t, TimeUnit.MILLISECONDS);
                    try {
                        return raw.read(b, off, len);
                    } catch (IOException e) {
                        if (timedOut) throw new SocketTimeoutException("MySQL did not answer within " + t + " ms");
                        throw e;
                    } finally {
                        deadline.cancel(false);
                    }
                }

                @Override public int available() throws IOException { return raw.available(); }
                @Override public void close() throws IOException { ChannelSocket.this.close(); }
            };
            this.out = new OutputStream() {
                @Override public void write(int b) throws IOException { rawOut.write(new byte[]{(byte) b}); }
                @Override public void write(byte[] b, int off, int len) throws IOException { rawOut.write(b, off, len); }
                @Override public void close() throws IOException { ChannelSocket.this.close(); }
            };
        }

        private void quietlyClose() {
            try { close(); } catch (IOException ignored) { }
        }

        @Override public InputStream getInputStream() throws IOException {
            if (closed) throw new SocketException("Socket is closed");
            return in;
        }

        @Override public OutputStream getOutputStream() throws IOException {
            if (closed) throw new SocketException("Socket is closed");
            return out;
        }

        @Override public void setSoTimeout(int ms) { timeout = Math.max(0, ms); }
        @Override public int getSoTimeout() { return timeout; }

        @Override public synchronized void close() throws IOException {
            closed = true;
            channel.close();
        }

        @Override public boolean isClosed() { return closed || !channel.isOpen(); }
        @Override public boolean isConnected() { return channel.isConnected(); }
        @Override public boolean isBound() { return true; }

        @Override public void shutdownInput() throws IOException {
            inputShut = true;
            if (channel.isOpen()) channel.shutdownInput();
        }

        @Override public void shutdownOutput() throws IOException {
            outputShut = true;
            if (channel.isOpen()) channel.shutdownOutput();
        }

        @Override public boolean isInputShutdown() { return inputShut; }
        @Override public boolean isOutputShutdown() { return outputShut; }

        @Override public SocketAddress getRemoteSocketAddress() {
            try {
                return channel.getRemoteAddress();
            } catch (IOException e) {
                return null;
            }
        }

        @Override public InetAddress getInetAddress() { return InetAddress.getLoopbackAddress(); }
        @Override public InetAddress getLocalAddress() { return InetAddress.getLoopbackAddress(); }
        @Override public int getPort() { return 0; }
        @Override public int getLocalPort() { return -1; }

        // TCP's options mean nothing on a Unix socket.
        @Override public void setTcpNoDelay(boolean on) { }
        @Override public void setKeepAlive(boolean on) { }
        @Override public void setSendBufferSize(int size) { }
        @Override public void setReceiveBufferSize(int size) { }
        @Override public void setTrafficClass(int tc) { }
        @Override public void setSoLinger(boolean on, int linger) { }

        @Override public String toString() { return "MySQL's socket " + getRemoteSocketAddress(); }
    }
}
