package ru.webcamrelay.mixin;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.dimaskama.webcam.WebcamMod;
import ru.dimaskama.webcam.client.net.WebcamClient;
import ru.dimaskama.webcam.client.screen.widget.StatusWidget;
import ru.webcamrelay.client.RelayMod;
import ru.webcamrelay.client.RelayMod.WebcamState;

@Mixin(StatusWidget.class)
abstract class StatusWidgetMixin extends AbstractWidget {
    @Unique
    private WebcamState webcamRelay$previous = WebcamState.OFFLINE;

    protected StatusWidgetMixin(int x, int y, int width, int height, Component message) {
        super(x, y, width, height, message);
    }

    @Inject(method = "update", at = @At("RETURN"))
    private void webcamRelay$updateTooltip(CallbackInfo ci) {
        WebcamState state = RelayMod.webcamState();
        if (state == webcamRelay$previous) {
            return;
        }
        webcamRelay$previous = state;
        WebcamClient client = WebcamClient.getInstance();
        String status = switch (state) {
            case OFFLINE -> client == null ? "no_connection" : client.isAuthenticated() ? "connected" : "connecting";
            case CONNECTING -> "connecting";
            case READY, LIVE -> "connected";
        };
        Component text = Component.translatable("webcam.screen.webcam.status." + status);
        setMessage(text);
        setTooltip(Tooltip.create(text));
    }

    @ModifyArg(
            method = "extractWidgetRenderState",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V"),
            index = 1
    )
    private Identifier webcamRelay$sprite(Identifier nativeSprite) {
        return switch (RelayMod.webcamState()) {
            case OFFLINE -> nativeSprite;
            case CONNECTING -> WebcamMod.id("not_fine");
            case READY, LIVE -> WebcamMod.id("fine");
        };
    }
}
