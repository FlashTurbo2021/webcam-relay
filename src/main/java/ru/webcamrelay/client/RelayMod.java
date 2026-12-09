package ru.webcamrelay.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.dimaskama.webcam.client.DisplayingVideoManager;
import ru.dimaskama.webcam.client.KnownSourceClient;
import ru.dimaskama.webcam.client.KnownSourceManager;
import ru.dimaskama.webcam.config.ServerConfig;
import ru.dimaskama.webcam.client.WebcamModClient;
import ru.dimaskama.webcam.client.cap.Capturing;
import ru.dimaskama.webcam.client.cap.DeviceException;
import ru.dimaskama.webcam.client.screen.widget.UpdateDevicesButton;
import ru.dimaskama.webcam.client.net.WebcamClient;
import ru.dimaskama.webcam.net.NalUnit;
import ru.dimaskama.webcam.net.VideoSource;
import ru.webcamrelay.transport.Wire;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

public final class RelayMod implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("webcam-relay");
    static final ServerConfig WEBCAM_DEFAULTS = new ServerConfig();
    private static RelayMod instance;
    private static final long RETRY_DELAY = 15_000_000_000L;
    private final Set<UUID> displayed = new HashSet<>();
    private final RelayCapture capture = new RelayCapture(this::reportCaptureError);
    private RelayConnection connection;
    private ClientLevel previousLevel;
    private long nextPing;
    private long profileRevision;
    private long nextConnect;
    private boolean automaticConnectionPaused;
    private boolean invalidProfile;
    private long nextDeviceScan;

    @Override
    public void onInitializeClient() {
        instance = this;
        try {
            RelayProfiles.load();
        } catch (IOException | IllegalArgumentException e) {
            LOGGER.warn("Could not load Webcam Relay profiles", e);
        }
        Capturing.addListener(capture);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            disconnect();
            automaticConnectionPaused = false;
            invalidProfile = false;
            nextConnect = 0;
        }));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registry) -> dispatcher.register(
                literal("camrelay")
                        .executes(context -> status())
                        .then(literal("id").executes(context -> {
                            var player = Minecraft.getInstance().player;
                            if (player != null) {
                                message(player.getUUID().toString());
                            }
                            return 1;
                        }))
                        .then(literal("menu").executes(context -> {
                            var client = Minecraft.getInstance();
                            client.execute(() -> client.gui.setScreen(new RelaySelectionScreen(null)));
                            return 1;
                        }))
                        .then(literal("connect").executes(context -> {
                            automaticConnectionPaused = false;
                            invalidProfile = false;
                            return connect(true);
                        }))
                        .then(literal("start").executes(context -> startBroadcast()))
                        .then(literal("stop").executes(context -> {
                            stopBroadcast();
                            notify("stopped");
                            return 1;
                        }))
                        .then(literal("disconnect").executes(context -> {
                            automaticConnectionPaused = true;
                            stopBroadcast();
                            disconnect();
                            notify("disconnected");
                            return 1;
                        }))
        ));
    }

    public static WebcamState webcamState() {
        if (instance == null || instance.connection == null || WebcamClient.getInstance() != null) {
            return WebcamState.OFFLINE;
        }
        if (!instance.connection.ready) {
            return WebcamState.CONNECTING;
        }
        return instance.capture.isListeningFrames()
                && Capturing.isCapturing(instance.capture.getSelectedDevice())
                ? WebcamState.LIVE
                : WebcamState.READY;
    }

    public enum WebcamState {
        OFFLINE, CONNECTING, READY, LIVE
    }

    private int connect(boolean manual) {
        var client = Minecraft.getInstance();
        if (connection != null) {
            return status();
        }
        if (client.player == null || client.getCurrentServer() == null) {
            notify("multiplayer");
            return 0;
        }
        if (WebcamClient.getInstance() != null) {
            notify("upstream_active");
            return 0;
        }
        RelayConfig config;
        try {
            config = RelayConfig.load(client.getCurrentServer().ip.strip());
        } catch (IOException | IllegalArgumentException e) {
            invalidProfile = true;
            if (manual) {
                message(e.getMessage());
            }
            return 0;
        }
        // Capture the connection identity so callbacks from a previous session cannot affect a new one.
        var attempt = new RelayConnection(config, client.player.getUUID());
        connection = attempt;
        nextPing = 0;
        attempt.open(
                () -> client.execute(() -> {
                    if (connection == attempt) {
                        LOGGER.info("Connected to Webcam Relay at {}:{}", config.host(), config.port());
                        if (manual) {
                            notify("connected", config.host(), config.port());
                        }
                    }
                }),
                reason -> client.execute(() -> {
                    if (connection == attempt) {
                        disconnect();
                        nextConnect = System.nanoTime() + RETRY_DELAY;
                        if (manual) {
                            message(reason);
                        } else {
                            LOGGER.info("Webcam Relay: {}", reason);
                        }
                    }
                })
        );
        if (manual) {
            notify("connecting", config.host(), config.port());
        }
        return 1;
    }

    private int startBroadcast() {
        RelayConnection current = connection;
        if (current == null || !current.ready) {
            notify("connect_first");
            return 0;
        }
        if (capture.started()) {
            return status();
        }
        var config = WebcamModClient.CONFIG.getData();
        if (!Capturing.getDevices().contains(config.selectedDevice())) {
            notify("select_device");
            return 0;
        }
        WebcamModClient.CONFIG.setData(config.withWebcamEnabled(true));
        capture.start(current);
        notify("started");
        return 1;
    }

    private void reportCaptureError(DeviceException error) {
        Minecraft client = Minecraft.getInstance();
        client.execute(() -> {
            if (capture.started()) {
                stopBroadcast();
                if (client.player != null) {
                    client.player.sendSystemMessage(error.getText());
                }
            }
        });
    }

    private void stopBroadcast() {
        if (capture.started()) {
            capture.stop();
        }
        var config = WebcamModClient.CONFIG.getData();
        if (config.webcamEnabled()) {
            WebcamModClient.CONFIG.setData(config.withWebcamEnabled(false));
        }
    }

    private void disconnect() {
        RelayConnection current = connection;
        connection = null;
        if (current != null) {
            capture.stop();
            current.close();
            if (WebcamClient.getInstance() == null) {
                KnownSourceManager.INSTANCE.clear();
            }
        }
        clearVideo();
        previousLevel = null;
    }

    private int status() {
        RelayConnection current = connection;
        String status = current == null ? "offline" : !current.ready ? "pending"
                : capture.isListeningFrames() ? "broadcasting" : "viewing";
        notify(status);
        return 1;
    }

    private void tick(Minecraft client) {
        if (profileRevision != RelayProfiles.revision()) {
            profileRevision = RelayProfiles.revision();
            if (capture.started()) {
                stopBroadcast();
            }
            disconnect();
            invalidProfile = false;
            nextConnect = 0;
        }
        RelayConnection current = connection;
        if (client.level == null || client.player == null || client.getCurrentServer() == null
                || WebcamClient.getInstance() != null) {
            if (current != null) {
                disconnect();
            }
            return;
        }
        long now = System.nanoTime();
        if (current == null) {
            if (!automaticConnectionPaused && !invalidProfile && (nextConnect == 0 || now - nextConnect >= 0)) {
                connect(false);
            }
            return;
        }
        if (previousLevel != client.level) {
            clearVideo();
            previousLevel = client.level;
        }
        if (!current.ready) {
            return;
        }
        var webcam = WebcamModClient.CONFIG.getData();
        if (!webcam.webcamEnabled()) {
            if (capture.started()) {
                capture.stop();
            }
        } else if (!capture.started()) {
            if (Capturing.getDevices().contains(webcam.selectedDevice())) {
                capture.start(current);
            } else if (webcam.selectedDevice() >= 0 && (nextDeviceScan == 0 || now - nextDeviceScan >= 0)) {
                nextDeviceScan = now + 5_000_000_000L;
                UpdateDevicesButton.updateDevices();
            }
        }
        if (nextPing == 0 || now - nextPing >= 0) {
            current.ping();
            nextPing = now + 4_000_000_000L;
        }

        Set<UUID> visible = new HashSet<>();
        if (WebcamModClient.CONFIG.getData().showWebcams()) {
            client.level.players().forEach(player -> visible.add(player.getUUID()));
            if (!WEBCAM_DEFAULTS.displaySelfWebcam() || !capture.started()) {
                visible.remove(client.player.getUUID());
            }
        }
        displayed.removeIf(id -> {
            if (visible.contains(id)) {
                return false;
            }
            DisplayingVideoManager.INSTANCE.remove(id);
            return true;
        });

        for (int i = 0; i < 12; i++) {
            var packet = current.incoming.poll();
            if (packet == null) {
                break;
            }
            if (packet.frame() == null) {
                if (displayed.remove(packet.source())) {
                    DisplayingVideoManager.INSTANCE.remove(packet.source());
                }
            } else {
                var sources = KnownSourceManager.INSTANCE;
                var player = client.getConnection().getPlayerInfo(packet.source());
                if (sources.get(packet.source()) == null && player != null) {
                    sources.add(new KnownSourceClient(packet.source(), player.getProfile().name()));
                }
                if (visible.contains(packet.source())) {
                    acceptFrame(packet.source(), packet.frame());
                }
            }
        }
    }

    private void acceptFrame(UUID id, byte[] frame) {
        var input = ByteBuffer.wrap(frame);
        int sequence = input.getInt();
        var units = new ArrayList<NalUnit>();
        while (input.hasRemaining()) {
            if (input.remaining() < 2 || units.size() == Wire.MAX_NALS) {
                return;
            }
            int size = Short.toUnsignedInt(input.getShort());
            if (size == 0 || size > Wire.MAX_NAL || size > input.remaining()) {
                return;
            }
            byte[] data = new byte[size];
            input.get(data);
            units.add(new NalUnit(sequence++, data));
        }
        var defaults = WEBCAM_DEFAULTS;
        VideoSource source = defaults.displayOnFace()
                ? new VideoSource.Face(id, defaults.maxDisplayDistance())
                : new VideoSource.AboveHead(id, defaults.maxDisplayDistance(), defaults.displayShape(),
                        defaults.displayOffsetY(), defaults.displaySize(), defaults.hideNicknames(), null);
        var videos = DisplayingVideoManager.INSTANCE;
        for (var unit : units) {
            if (videos.onVideoPacket(source, unit) != DisplayingVideoManager.VideoPacketResponse.ACCEPTED) {
                if (displayed.remove(id)) {
                    videos.remove(id);
                }
                return;
            }
            displayed.add(id);
        }
    }

    private void clearVideo() {
        displayed.forEach(DisplayingVideoManager.INSTANCE::remove);
        displayed.clear();
    }

    private static void notify(String key, Object... args) {
        var player = Minecraft.getInstance().player;
        if (player != null) {
            player.sendSystemMessage(Component.translatable("webcam_relay." + key, args));
        }
    }

    private static void message(String text) {
        var player = Minecraft.getInstance().player;
        if (player != null) {
            player.sendSystemMessage(Component.literal(text));
        }
    }
}
