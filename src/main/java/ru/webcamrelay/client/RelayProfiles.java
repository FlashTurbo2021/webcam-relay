package ru.webcamrelay.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;
import ru.webcamrelay.transport.Wire;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

record RelayProfiles(List<Profile> profiles, int selected) {
    static final String DEFAULT_HOST = "webcam.nefthelp.ru";
    static final String LEGACY_DEFAULT_HOST = "2.26.50.232";
    static final String DEFAULT_ROOM = "friends";
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static long revision;

    RelayProfiles {
        profiles = List.copyOf(profiles);
        if (selected < 0 || selected >= profiles.size()) {
            throw new IllegalArgumentException("Invalid relay selection");
        }
    }

    static Path directory() {
        return FabricLoader.getInstance().getConfigDir().resolve("webcam-relay");
    }

    static long revision() {
        return revision;
    }

    static RelayProfiles load() throws IOException {
        Path directory = directory();
        Path file = directory.resolve("profiles.json");
        if (Files.notExists(file)) {
            var result = fromLegacy(directory);
            result.save();
            return result;
        }
        try (var reader = Files.newBufferedReader(file)) {
            var profiles = JSON.fromJson(reader, RelayProfiles.class);
            if (profiles == null) {
                throw new IOException("Empty relay profile file");
            }
            return profiles;
        } catch (JsonParseException | IllegalArgumentException e) {
            throw new IOException("Invalid profiles.json", e);
        }
    }

    private static RelayProfiles fromLegacy(Path directory) throws IOException {
        var settings = new Properties();
        Path legacy = directory.resolve("client.properties");
        if (Files.exists(legacy)) {
            try (var input = Files.newBufferedReader(legacy)) {
                settings.load(input);
            }
        }
        String host = settings.getProperty("host", DEFAULT_HOST).strip();
        int port = Integer.parseInt(settings.getProperty("port", String.valueOf(Wire.PORT)).strip());
        String room = settings.getProperty("room", "").strip();
        String certificate = Files.isRegularFile(directory.resolve("relay.crt")) ? "relay.crt" : "";
        var previous = new Profile(host, port, settings.getProperty("minecraftServer", "").strip(),
                room.isEmpty() ? DEFAULT_ROOM : room, settings.getProperty("token", "").strip(), certificate);
        if (hasBuiltInCertificate(host) && port == Wire.PORT) {
            return new RelayProfiles(List.of(previous), 0);
        }
        return new RelayProfiles(List.of(defaultProfile(), previous), 1);
    }

    static Profile defaultProfile() {
        return new Profile(DEFAULT_HOST, Wire.PORT, "*", DEFAULT_ROOM, "", "");
    }

    static boolean hasBuiltInCertificate(String host) {
        return DEFAULT_HOST.equalsIgnoreCase(host) || LEGACY_DEFAULT_HOST.equals(host);
    }

    Profile active() {
        return profiles.get(selected);
    }

    RelayProfiles select(int index) {
        return new RelayProfiles(profiles, index);
    }

    RelayProfiles edit(int index, Profile profile) {
        var updated = new ArrayList<>(profiles);
        if (index == profiles.size()) {
            updated.add(profile);
        } else {
            updated.set(index, profile);
        }
        return new RelayProfiles(updated, index);
    }

    void save() throws IOException {
        Path directory = directory();
        Files.createDirectories(directory);
        Path file = directory.resolve("profiles.json");
        Path temporary = Files.createTempFile(directory, "profiles-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(temporary)) {
                JSON.toJson(this, writer);
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            revision++;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    record Profile(String host, int port, String minecraftServer, String room, String token, String certificate) {
        Profile {
            Objects.requireNonNull(host);
            minecraftServer = Objects.requireNonNullElse(minecraftServer, "");
            room = Objects.requireNonNullElse(room, DEFAULT_ROOM);
            token = Objects.requireNonNullElse(token, "");
            certificate = Objects.requireNonNullElse(certificate, "");
        }

        String label() {
            String address = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            return address + ":" + port + " · " + room;
        }
    }
}
