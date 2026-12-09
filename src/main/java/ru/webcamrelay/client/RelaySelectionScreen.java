package ru.webcamrelay.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.util.stream.IntStream;

final class RelaySelectionScreen extends Screen {
    private final Screen parent;
    private RelayProfiles settings;
    private int chosen;
    private Component error;

    RelaySelectionScreen(Screen parent) {
        super(text("title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int panelWidth = Math.min(290, width - 24);
        int left = (width - panelWidth) / 2;
        int top = (height - 122) / 2;
        int half = (panelWidth - 8) / 2;
        try {
            if (settings == null) {
                settings = RelayProfiles.load();
                chosen = settings.selected();
            }
            var indexes = IntStream.range(0, settings.profiles().size()).boxed().toList();
            int available = panelWidth - 50;
            var selector = CycleButton.<Integer>builder(
                            index -> Component.literal(font.plainSubstrByWidth(settings.profiles().get(index).label(), available)),
                            chosen)
                    .withValues(indexes)
                    .displayOnlyValue()
                    .create(left, top + 36, panelWidth, 20, text("profile"), (button, index) -> chosen = index);
            addRenderableWidget(selector);
            addRenderableWidget(Button.builder(text("edit"), button -> openEditor(chosen))
                    .bounds(left, top + 62, half, 20).build());
            addRenderableWidget(Button.builder(text("add"), button -> openEditor(settings.profiles().size()))
                    .bounds(left + half + 8, top + 62, panelWidth - half - 8, 20).build());
            addRenderableWidget(Button.builder(text("use"), button -> saveSelection())
                    .bounds(left, top + 98, half, 20).build());
        } catch (IOException | IllegalArgumentException e) {
            error = text("load_error");
        }
        addRenderableWidget(Button.builder(Component.translatable("gui.back"), button -> onClose())
                .bounds(left + half + 8, top + 98, panelWidth - half - 8, 20).build());
    }

    private void saveSelection() {
        try {
            if (settings.selected() != chosen) {
                settings.select(chosen).save();
            }
            onClose();
        } catch (IOException e) {
            error = text("save_error");
        }
    }

    private void openEditor(int index) {
        RelayProfiles.Profile current = index < settings.profiles().size()
                ? settings.profiles().get(index)
                : new RelayProfiles.Profile("", ru.webcamrelay.transport.Wire.PORT, "", RelayProfiles.DEFAULT_ROOM, "", "");
        minecraft.gui.setScreen(new RelayProfileScreen(this, settings, index, current));
    }

    void edited(RelayProfiles updated) {
        settings = updated;
        chosen = updated.selected();
        error = null;
        minecraft.gui.setScreen(this);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor gui, int mouseX, int mouseY, float delta) {
        super.extractRenderState(gui, mouseX, mouseY, delta);
        int top = (height - 122) / 2;
        gui.centeredText(font, title, width / 2, top, 0xFFFFFFFF);
        if (settings != null) {
            String address = settings.active().label();
            String clipped = font.plainSubstrByWidth(address, Math.max(50, Math.min(215, width - 80)));
            gui.centeredText(font, text("active", clipped), width / 2, top + 17, 0xFFBBBBBB);
        }
        if (error != null) {
            gui.centeredText(font, error, width / 2, top + 86, 0xFFFF7777);
        }
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    static Component text(String key, Object... args) {
        return Component.translatable("webcam_relay.menu." + key, args);
    }
}
