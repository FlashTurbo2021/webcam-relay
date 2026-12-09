package ru.webcamrelay.client;

import net.minecraft.client.multiplayer.resolver.ServerAddress;
import ru.webcamrelay.transport.Wire;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

record RelayConfig(String host, int port, String room, String token, Path certificate, String serverScope) {
    private static final String DEFAULT_CERTIFICATE = "/assets/webcam_relay/default-relay.crt";

    static RelayConfig load(String currentServer) throws IOException {
        var profile = RelayProfiles.load().active();
        boolean allServers = profile.minecraftServer().equals("*");
        if (!allServers && !profile.minecraftServer().equalsIgnoreCase(currentServer)) {
            throw new IOException("Set the Minecraft server to " + currentServer + " in /camrelay menu");
        }
        if (!Wire.validRoom(profile.room()) || !Wire.validToken(profile.token())) {
            throw new IOException("Set the room key in Webcam Relay settings");
        }
        if (!validHost(profile.host()) || profile.port() < 1 || profile.port() > 65_535) {
            throw new IOException("Invalid relay address");
        }
        Path certificate = null;
        if (!profile.certificate().isEmpty()) {
            if (!validCertificateName(profile.certificate())) {
                throw new IOException("Invalid relay certificate filename");
            }
            certificate = RelayProfiles.directory().resolve(profile.certificate());
            if (!Files.isRegularFile(certificate)) {
                throw new IOException("Put " + profile.certificate() + " in config/webcam-relay/");
            }
        } else if (!RelayProfiles.hasBuiltInCertificate(profile.host())) {
            throw new IOException("Specify the certificate of this relay in /camrelay menu");
        }
        String serverScope = "";
        if (allServers) {
            var address = ServerAddress.parseString(currentServer);
            String host = address.getHost().toLowerCase(Locale.ROOT);
            if (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1")) {
                host = "localhost";
            }
            serverScope = host + ":" + address.getPort();
        }
        return new RelayConfig(profile.host(), profile.port(), profile.room(), profile.token(), certificate, serverScope);
    }

    InputStream certificateStream() throws IOException {
        if (certificate != null) {
            return Files.newInputStream(certificate);
        }
        InputStream input = RelayConfig.class.getResourceAsStream(DEFAULT_CERTIFICATE);
        if (input == null) {
            throw new IOException("Missing default relay certificate");
        }
        return input;
    }

    String certificateHost() {
        // The bundled certificate identifies the original relay IP, including when reached via DNS.
        return certificate == null ? RelayProfiles.LEGACY_DEFAULT_HOST : host;
    }

    static boolean validHost(String host) {
        return host.matches("[A-Za-z0-9._:%\\[\\]-]{1,253}");
    }

    static boolean validCertificateName(String name) {
        return name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,80}\\.(crt|pem)");
    }
}
