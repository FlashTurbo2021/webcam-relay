package ru.webcamrelay.mixin;

import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import ru.dimaskama.webcam.WebcamMod;
import ru.dimaskama.webcam.client.render.WebcamHud;
import ru.webcamrelay.client.RelayMod;

@Mixin(WebcamHud.class)
abstract class WebcamHudMixin {
    @ModifyArg(
            method = "drawHud",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blitSprite(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lnet/minecraft/resources/Identifier;IIII)V"),
            index = 1
    )
    private static Identifier webcamRelay$sprite(Identifier nativeSprite) {
        return switch (RelayMod.webcamState()) {
            case OFFLINE -> nativeSprite;
            case CONNECTING -> WebcamMod.id("webcam_connecting");
            case READY -> WebcamMod.id("webcam_disabled");
            case LIVE -> WebcamMod.id("webcam");
        };
    }
}
