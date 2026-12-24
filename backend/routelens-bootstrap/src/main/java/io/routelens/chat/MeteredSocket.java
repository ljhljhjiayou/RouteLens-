package io.routelens.chat;

import java.io.*;
import java.net.*;

/** HttpCore adapter over the already authenticated socket. The enclosing call owns the TCP socket. */
final class MeteredSocket extends Socket {
    private final Socket delegate;
    private final InputStream input;

    MeteredSocket(Socket delegate, ObservationSession meter) throws IOException {
        this.delegate = delegate;
        input = new FilterInputStream(delegate.getInputStream()) {
            @Override public int read(byte[] bytes, int off, int len) throws IOException {
                int n = super.read(bytes,off,len);
                if (n > 0) meter.readBatch();
                return n;
            }
            @Override public int read() throws IOException {
                int b = super.read();
                if (b >= 0) meter.readBatch();
                return b;
            }
        };
    }

    @Override public InputStream getInputStream() { return input; }
    @Override public OutputStream getOutputStream() throws IOException { return delegate.getOutputStream(); }
    @Override public void setSoTimeout(int timeout) throws SocketException { delegate.setSoTimeout(timeout); }
    @Override public int getSoTimeout() throws SocketException { return delegate.getSoTimeout(); }
    @Override public SocketAddress getRemoteSocketAddress() { return delegate.getRemoteSocketAddress(); }
    @Override public SocketAddress getLocalSocketAddress() { return delegate.getLocalSocketAddress(); }
    @Override public void close() throws IOException { delegate.close(); }
}
