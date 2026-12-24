package com.projectultron.assistant;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.util.Collections;

/**
 * Pure-Java RFC 6455 TLS WebSocket client (zero external dependencies).
 * Used exclusively by GeminiLiveClient for bidirectional WSS streaming with
 * Google's BidiGenerateContent endpoint.
 */
public final class TinyWebSocket {
    public interface Listener {
        void onOpen();
        void onMessage(String text);
        void onClosed(int code, String reason);
        void onError(Throwable error);
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private final URI uri;
    private final Listener listener;
    private final SecureRandom rng = new SecureRandom();
    private final Object writeLock = new Object();

    private volatile boolean open = false;
    private volatile boolean closedByClient = false;
    private Socket socket;
    private OutputStream out;
    private Thread readThread;

    public TinyWebSocket(URI uri, Listener listener) {
        this.uri = uri;
        this.listener = listener;
    }

    public boolean isOpen() {
        return open;
    }

    public void connectAsync() {
        Thread t = new Thread(this::runConnectAndRead, "ultron-ws-reader");
        t.setDaemon(true);
        readThread = t;
        t.start();
    }

    private void runConnectAndRead() {
        try {
            String scheme = uri.getScheme();
            boolean wss = "wss".equalsIgnoreCase(scheme);
            String host = uri.getHost();
            int port = uri.getPort();
            if (port == -1) port = wss ? 443 : 80;
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            String query = uri.getRawQuery();
            String target = (query != null && !query.isEmpty()) ? (path + "?" + query) : path;

            if (wss) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(host, port);
                SSLParameters params = ssl.getSSLParameters();
                if (android.os.Build.VERSION.SDK_INT >= 24 && host != null) {
                    params.setServerNames(Collections.singletonList(new SNIHostName(host)));
                }
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(0); // Streaming socket — rely on server/client close
                ssl.startHandshake();
                socket = ssl;
            } else {
                socket = new Socket(host, port);
                socket.setSoTimeout(0);
            }

            InputStream in = new BufferedInputStream(socket.getInputStream(), 32768);
            out = socket.getOutputStream();

            // RFC 6455 HTTP Upgrade Handshake
            byte[] keyBytes = new byte[16];
            rng.nextBytes(keyBytes);
            String secKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String hostHeader = (port == (wss ? 443 : 80)) ? host : (host + ":" + port);

            String req = "GET " + target + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + secKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Origin: https://" + host + "\r\n"
                + "\r\n";

            synchronized (writeLock) {
                out.write(req.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }

            // Read HTTP response headers
            String statusLine = readAsciiLine(in);
            if (statusLine == null || !statusLine.contains(" 101")) {
                throw new IOException("WebSocket upgrade failed: " + SafetyGate.redactSecrets(statusLine));
            }
            String acceptHeader = null;
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    String h = line.substring(0, idx).trim();
                    if ("sec-websocket-accept".equalsIgnoreCase(h)) {
                        acceptHeader = line.substring(idx + 1).trim();
                    }
                }
            }
            String expected = computeAcceptKey(secKey);
            if (acceptHeader == null || !expected.equals(acceptHeader)) {
                throw new IOException("Invalid Sec-WebSocket-Accept from server.");
            }

            open = true;
            if (listener != null) listener.onOpen();

            // Read frame loop with fragmentation support
            ByteArrayOutputStream fragBuf = null;
            int fragOpcode = -1;
            int closeCode = 1006;
            String closeReason = "Connection closed";

            while (open && !closedByClient) {
                int b0 = in.read();
                if (b0 == -1) break;
                int b1 = in.read();
                if (b1 == -1) break;

                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    int hi = readExactByte(in);
                    int lo = readExactByte(in);
                    len = ((hi & 0xFFL) << 8) | (lo & 0xFFL);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | (readExactByte(in) & 0xFFL);
                    }
                }
                if (len < 0 || len > 16 * 1024 * 1024L) {
                    throw new IOException("Frame too large: " + len);
                }
                byte[] mask = null;
                if (masked) {
                    mask = new byte[4];
                    readFully(in, mask);
                }
                byte[] payload = new byte[(int) len];
                if (len > 0) readFully(in, payload);
                if (masked && mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }

                if (opcode == 0x8) { // Close
                    closeCode = 1000;
                    closeReason = "";
                    if (payload.length >= 2) {
                        closeCode = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                        if (payload.length > 2) {
                            closeReason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                        }
                    }
                    if (!closedByClient) {
                        try { sendFrame(0x8, new byte[]{(byte) 0x03, (byte) 0xE8}); } catch (Exception ignored) {}
                    }
                    break;
                } else if (opcode == 0x9) { // Ping -> Pong
                    try { sendFrame(0xA, payload); } catch (Exception ignored) {}
                } else if (opcode == 0xA) { // Pong
                    // ignore
                } else if (opcode == 0x1 || opcode == 0x2) { // Text or Binary
                    if (fin) {
                        if (listener != null) listener.onMessage(new String(payload, StandardCharsets.UTF_8));
                    } else {
                        fragOpcode = opcode;
                        fragBuf = new ByteArrayOutputStream(Math.max(1024, payload.length));
                        fragBuf.write(payload);
                    }
                } else if (opcode == 0x0 && fragBuf != null) { // Continuation
                    fragBuf.write(payload);
                    if (fin) {
                        String msg = new String(fragBuf.toByteArray(), StandardCharsets.UTF_8);
                        fragBuf = null;
                        fragOpcode = -1;
                        if (listener != null && (msg.length() > 0)) listener.onMessage(msg);
                    }
                }
            }

            open = false;
            safeCloseSocket();
            if (listener != null) listener.onClosed(closedByClient ? 1000 : closeCode, closeReason);
        } catch (Throwable t) {
            boolean wasClientClose = closedByClient;
            open = false;
            safeCloseSocket();
            if (!wasClientClose && listener != null) {
                listener.onError(t);
                listener.onClosed(1006, t.getMessage() == null ? "Socket error" : t.getMessage());
            } else if (listener != null) {
                listener.onClosed(1000, "Closed");
            }
        }
    }

    public void sendText(String text) throws IOException {
        if (!open || closedByClient) return;
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        sendFrame(0x1, data);
    }

    public void close(int code, String reason) {
        closedByClient = true;
        if (open) {
            try {
                byte[] rBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
                byte[] payload = new byte[2 + rBytes.length];
                payload[0] = (byte) ((code >> 8) & 0xFF);
                payload[1] = (byte) (code & 0xFF);
                System.arraycopy(rBytes, 0, payload, 2, rBytes.length);
                sendFrame(0x8, payload);
            } catch (Exception ignored) {}
        }
        open = false;
        safeCloseSocket();
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        int len = payload.length;
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        ByteArrayOutputStream frame = new ByteArrayOutputStream(len + 14);
        frame.write(0x80 | (opcode & 0x0F)); // FIN=1
        if (len < 126) {
            frame.write(0x80 | len); // MASK=1
        } else if (len <= 65535) {
            frame.write(0x80 | 126);
            frame.write((len >> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            frame.write(0x80 | 127);
            long l = len;
            for (int i = 7; i >= 0; i--) {
                frame.write((int) ((l >> (8 * i)) & 0xFF));
            }
        }
        frame.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) {
            masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        frame.write(masked);
        synchronized (writeLock) {
            if (out == null) throw new IOException("WebSocket output closed");
            out.write(frame.toByteArray());
            out.flush();
        }
    }

    private void safeCloseSocket() {
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        socket = null;
        out = null;
    }

    public static String computeAcceptKey(String secWebSocketKey) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] digest = md.digest((secWebSocketKey + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.encodeToString(digest, Base64.NO_WRAP);
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1, cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') {
                byte[] b = baos.toByteArray();
                int end = (b.length > 0 && b[b.length - 1] == '\r') ? b.length - 1 : b.length;
                return new String(b, 0, end, StandardCharsets.US_ASCII);
            }
            baos.write(cur);
            prev = cur;
        }
        return baos.size() == 0 && prev == -1 ? null : new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static int readExactByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new EOFException("Unexpected EOF in WebSocket frame");
        return b;
    }

    private static void readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) throw new EOFException("Unexpected EOF reading WebSocket payload");
            off += n;
        }
    }
}
