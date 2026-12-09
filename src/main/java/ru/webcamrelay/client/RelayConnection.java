package ru.webcamrelay.client;

import ru.webcamrelay.transport.Wire;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

final class RelayConnection {
    private final RelayConfig config;
    private final UUID playerId;
    private final ArrayBlockingQueue<Outgoing> outgoing = new ArrayBlockingQueue<>(8);
    final ArrayBlockingQueue<Incoming> incoming = new ArrayBlockingQueue<>(48);
    private volatile SSLSocket socket;
    volatile boolean ready;
    private volatile boolean closed;

    RelayConnection(RelayConfig config, UUID playerId) {
        this.config = config;
        this.playerId = playerId;
    }

    void open(Runnable onConnected, Consumer<String> onClosed) {
        Thread.startVirtualThread(() -> run(onConnected, onClosed));
    }

    private void run(Runnable onConnected, Consumer<String> onClosed) {
        Thread writer = null;
        String reason = "Relay disconnected";
        try {
            var trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null);
            try (var cert = config.certificateStream()) {
                trustStore.setCertificateEntry("relay", CertificateFactory.getInstance("X.509").generateCertificate(cert));
            }
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trustStore);
            var context = SSLContext.getInstance("TLSv1.3");
            context.init(null, trust.getTrustManagers(), null);
            if (closed) {
                return;
            }
            try (var transport = new Socket(); var connection = connect(context, transport)) {
                socket = connection;
                if (closed) {
                    return;
                }
                connection.setEnabledProtocols(new String[]{"TLSv1.3"});
                var parameters = connection.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                connection.setSSLParameters(parameters);
                connection.setSoTimeout(5000);
                connection.startHandshake();

                var in = new DataInputStream(new BufferedInputStream(connection.getInputStream()));
                var out = new DataOutputStream(new BufferedOutputStream(connection.getOutputStream()));
                boolean scoped = !config.serverScope().isEmpty();
                out.writeInt(scoped ? Wire.SCOPED_MAGIC : Wire.MAGIC);
                out.writeUTF(config.room());
                Wire.writeUuid(out, playerId);
                out.writeUTF(config.token());
                if (scoped) {
                    out.writeUTF(config.serverScope());
                }
                out.flush();
                if (!in.readBoolean()) {
                    reason = "Relay rejected the room key, the room is full, or this player is already connected";
                    return;
                }
                connection.setSoTimeout(Wire.TIMEOUT_MS);
                writer = Thread.startVirtualThread(() -> writeTo(out));
                ready = true;
                onConnected.run();

                while (!closed) {
                    int type = in.readUnsignedByte();
                    if (type == Wire.PING) {
                        continue;
                    }
                    if (type != Wire.FRAME && type != Wire.STOP) {
                        throw new IOException("Unknown relay packet");
                    }
                    UUID source = Wire.readUuid(in);
                    byte[] frame = type == Wire.FRAME ? Wire.readFrame(in) : null;
                    if (!incoming.offer(new Incoming(source, frame))) {
                        throw new IOException("Video queue overloaded");
                    }
                }
            }
        } catch (Exception e) {
            reason = "Relay connection ended (" + e.getClass().getSimpleName() + "): " + e.getMessage();
        } finally {
            ready = false;
            if (writer != null) {
                writer.interrupt();
            }
            onClosed.accept(reason);
        }
    }

    private SSLSocket connect(SSLContext context, Socket transport) throws IOException {
        transport.setTcpNoDelay(true);
        transport.connect(new InetSocketAddress(config.host(), config.port()), 5000);
        return (SSLSocket) context.getSocketFactory().createSocket(
                transport, config.certificateHost(), config.port(), true);
    }

    private void writeTo(DataOutputStream out) {
        try {
            while (!closed) {
                Outgoing message = outgoing.take();
                out.writeByte(message.type());
                if (message.frame() != null) {
                    Wire.writeFrame(out, message.frame());
                }
                out.flush();
            }
        } catch (IOException e) {
            close();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    void ping() {
        outgoing.offer(new Outgoing(Wire.PING, null));
    }

    void send(byte[] frame) {
        if (outgoing.offer(new Outgoing(Wire.FRAME, frame)) && RelayMod.WEBCAM_DEFAULTS.displaySelfWebcam()) {
            incoming.offer(new Incoming(playerId, frame));
        }
    }

    void stopVideo() {
        outgoing.clear();
        outgoing.offer(new Outgoing(Wire.STOP, null));
    }

    void close() {
        closed = true;
        ready = false;
        SSLSocket connection = socket;
        if (connection != null) {
            Thread.startVirtualThread(() -> {
                try {
                    connection.close();
                } catch (IOException ignored) {
                }
            });
        }
    }

    record Incoming(UUID source, byte[] frame) {}
    private record Outgoing(int type, byte[] frame) {}
}
