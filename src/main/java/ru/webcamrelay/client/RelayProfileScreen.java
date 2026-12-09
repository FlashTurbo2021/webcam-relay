package ru.webcamrelay.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import ru.webcamrelay.transport.Wire;

import java.io.IOException;

import static ru.webcamrelay.client.RelaySelectionScreen.text;

final class RelayProfileScreen extends Screen {
    private final RelaySelectionScreen parent;
    private final RelayProfiles settings;
    private final int index;
    private final RelayProfiles.Profile original;
    private EditBox host;
    private EditBox port;
    private EditBox server;
    private EditBox room;
    private EditBox certificate;
    private EditBox token;
    private Component error;

    RelayProfileScreen(RelaySelectionScreen parent, RelayProfiles settings, int index, RelayProfiles.Profile profile) {
        super(text(index == settings.profiles().size() ? "add" : "edit"));
        this.parent = parent;
        this.settings = settings;
        this.index = index;
        this.original = profile;
    }

    @Override
    protected void init() {
        int panelWidth = Math.min(300, width - 24);
        int x = (width - panelWidth) / 2;
        int y = (height - 214) / 2;
        int half = (panelWidth - 8) / 2;
        int portWidth = 66;
        int roomWidth = Math.max(88, panelWidth / 3);
        var currentServer = minecraft.getCurrentServer();
        String serverValue = original.minecraftServer();
        if (serverValue.isEmpty() && currentServer != null) {
            serverValue = currentServer.ip.strip();
        }

        host = field("host", x, y + 34, panelWidth - portWidth - 8, 253, value(host, original.host()));
        port = field("port", x + panelWidth - portWidth, y + 34, portWidth, 5, value(port, Integer.toString(original.port())));
        server = field("minecraft_server", x, y + 71, panelWidth - roomWidth - 8, 253, value(server, serverValue));
        server.setHint(Component.literal("*"));
        room = field("room", x + panelWidth - roomWidth, y + 71, roomWidth, 48, value(room, original.room()));
        certificate = field("certificate", x, y + 108, panelWidth, 85, value(certificate, original.certificate()));
        certificate.setHint(text("certificate_hint"));
        token = tokenField(x, y + 145, panelWidth, value(token, ""));
        addRenderableWidget(Button.builder(text("save"), button -> save())
                .bounds(x, y + 189, half, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), button -> onClose())
                .bounds(x + half + 8, y + 189, panelWidth - half - 8, 20).build());
    }

    private EditBox field(String key, int x, int y, int width, int length, String value) {
        var input = new EditBox(font, x, y, width, 20, text(key));
        input.setMaxLength(length);
        input.setValue(value);
        return addRenderableWidget(input);
    }

    private EditBox tokenField(int x, int y, int width, String value) {
        var input = new EditBox(font, x, y, width, 20, text("token")) {
            @Override
            protected MutableComponent createNarrationMessage() {
                return text("token").copy();
            }
        };
        input.setMaxLength(64);
        input.addFormatter((part, start) -> Component.literal("•".repeat(part.length())).getVisualOrderText());
        input.setValue(value);
        input.setHint(text(original.token().isEmpty() ? "token_new" : "token_saved"));
        return addRenderableWidget(input);
    }

    private static String value(EditBox input, String fallback) {
        return input == null ? fallback : input.getValue();
    }

    private void save() {
        String relay = host.getValue().strip();
        String game = server.getValue().strip();
        String channel = room.getValue().strip();
        String publicCert = certificate.getValue().strip();
        String personalToken = token.getValue().strip();
        int relayPort;
        try {
            relayPort = Integer.parseInt(port.getValue().strip());
        } catch (NumberFormatException e) {
            error = text("bad_address");
            return;
        }
        if (!RelayConfig.validHost(relay) || relayPort < 1 || relayPort > 65_535) {
            error = text("bad_address");
            return;
        }
        if (!Wire.validRoom(channel)) {
            error = text("bad_room");
            return;
        }
        if (!publicCert.isEmpty() && !RelayConfig.validCertificateName(publicCert)) {
            error = text("bad_certificate");
            return;
        }
        if (!personalToken.isEmpty() && !Wire.validToken(personalToken)) {
            error = text("bad_token");
            return;
        }
        // Keep a saved token only for the same relay, trust certificate and room.
        if (personalToken.isEmpty() && relay.equalsIgnoreCase(original.host()) && relayPort == original.port()
                && channel.equals(original.room()) && publicCert.equals(original.certificate())) {
            personalToken = original.token();
        }
        var updated = settings.edit(index, new RelayProfiles.Profile(relay, relayPort, game, channel, personalToken, publicCert));
        try {
            if (!settings.equals(updated)) {
                updated.save();
            }
            parent.edited(updated);
        } catch (IOException e) {
            error = text("save_error");
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float delta) {
        super.extractRenderState(gui, mouseX, mouseY, delta);
        int top = (height - 214) / 2;
        gui.centeredText(font, title, width / 2, top, 0xFFFFFFFF);
        for (var field : new EditBox[]{host, port, server, room, certificate, token}) {
            gui.text(font, field.getMessage(), field.getX(), field.getY() - 11, 0xFFDDDDDD);
        }
        if (error != null) {
            gui.centeredText(font, error, width / 2, top + 174, 0xFFFF7777);
        }
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
