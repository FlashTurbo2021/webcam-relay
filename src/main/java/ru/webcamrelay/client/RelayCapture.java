package ru.webcamrelay.client;

import ru.dimaskama.webcam.client.AdaptableH264Encoder;
import ru.dimaskama.webcam.client.WebcamModClient;
import ru.dimaskama.webcam.client.cap.DeviceException;
import ru.dimaskama.webcam.client.cap.DeviceOutputListener;
import ru.dimaskama.webcam.client.config.Resolution;
import ru.webcamrelay.transport.Wire;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

final class RelayCapture implements DeviceOutputListener {
    private static final int MAX_FPS = 20;
    private final AdaptableH264Encoder encoder = new AdaptableH264Encoder();
    private final Consumer<DeviceException> errors;
    private volatile RelayConnection active;
    private int sequence;
    private long nextFrame;

    RelayCapture(Consumer<DeviceException> errors) {
        this.errors = errors;
    }

    synchronized void start(RelayConnection connection) {
        sequence = 0;
        nextFrame = 0;
        active = connection;
    }

    synchronized void stop() {
        RelayConnection connection = active;
        active = null;
        if (connection != null) {
            connection.stopVideo();
        }
        encoder.close();
    }

    boolean started() {
        return active != null;
    }

    @Override
    public int getSelectedDevice() {
        return WebcamModClient.CONFIG.getData().selectedDevice();
    }

    @Override
    public Resolution getResolution() {
        return WebcamModClient.CONFIG.getData().webcamResolution();
    }

    @Override
    public int getFps() {
        return Math.min(WebcamModClient.CONFIG.getData().webcamFps(), MAX_FPS);
    }

    @Override
    public int getImageDimension() {
        return RelayMod.WEBCAM_DEFAULTS.synced().imageDimension();
    }

    @Override
    public boolean isListeningFrames() {
        RelayConnection connection = active;
        return connection != null && connection.ready && WebcamModClient.CONFIG.getData().webcamEnabled();
    }

    @Override
    public synchronized void onFrame(int deviceNumber, int fps, int width, int height, byte[] rgba) {
        if (!isListeningFrames() || deviceNumber != getSelectedDevice()) {
            return;
        }
        long now = System.nanoTime();
        if (nextFrame != 0 && now - nextFrame < 0) {
            return;
        }
        int targetFps = getFps();
        nextFrame = now + 1_000_000_000L / targetFps;
        var defaults = RelayMod.WEBCAM_DEFAULTS.synced();
        int bitrate = Math.min(WebcamModClient.CONFIG.getData().maxBitrate(), defaults.bitrate());
        byte[][] nals;
        try {
            nals = encoder.encode(targetFps, defaults.mtu(), bitrate, width, height, rgba);
        } catch (DeviceException e) {
            onError(e);
            return;
        }
        if (nals.length == 0 || nals.length > Wire.MAX_NALS) {
            return;
        }
        int length = 4;
        for (byte[] nal : nals) {
            if (nal.length == 0 || nal.length > Wire.MAX_NAL) {
                return;
            }
            length += 2 + nal.length;
        }
        if (length > Wire.MAX_FRAME) {
            return;
        }
        var packet = ByteBuffer.allocate(length).putInt(sequence);
        sequence += nals.length;
        for (byte[] nal : nals) {
            packet.putShort((short) nal.length).put(nal);
        }
        active.send(packet.array());
    }

    @Override
    public void onError(DeviceException e) {
        if (started()) {
            errors.accept(e);
        }
    }
}
