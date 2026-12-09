package ru.webcamrelay.transport;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

public final class Wire {
    public static final int MAGIC = 0x57435231;
    public static final int SCOPED_MAGIC = 0x57435232;
    public static final int PORT = 25454;
    public static final int TIMEOUT_MS = 15_000;
    public static final int MAX_FRAME = 65_536;
    public static final int MAX_NAL = 8_192;
    public static final int MAX_NALS = 128;
    public static final int FRAME = 1;
    public static final int STOP = 2;
    public static final int PING = 3;
    private static final Pattern ROOM = Pattern.compile("[a-zA-Z0-9_-]{1,48}");
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");

    private Wire() {}

    public static boolean validRoom(String value) {
        return ROOM.matcher(value).matches();
    }

    public static boolean validToken(String value) {
        return TOKEN.matcher(value).matches();
    }

    public static void writeUuid(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    public static UUID readUuid(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    public static byte[] readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 7 || length > MAX_FRAME) {
            throw new IOException("Invalid video frame size");
        }
        byte[] frame = new byte[length];
        in.readFully(frame);
        return frame;
    }

    public static void writeFrame(DataOutputStream out, byte[] frame) throws IOException {
        out.writeInt(frame.length);
        out.write(frame);
    }
}
