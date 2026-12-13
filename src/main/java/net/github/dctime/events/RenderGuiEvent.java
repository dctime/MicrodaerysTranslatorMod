package net.github.dctime.events;

import net.github.dctime.Config;
import net.github.dctime.MicrodaerysTranslatorClient;
import net.github.dctime.libs.Translator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber(modid = MicrodaerysTranslatorClient.MODID, value = Dist.CLIENT, bus= Mod.EventBusSubscriber.Bus.FORGE)
public class RenderGuiEvent {
    // 定義你的材質位置
    private static final ResourceLocation MY_IMAGE = ResourceLocation.fromNamespaceAndPath(
            MicrodaerysTranslatorClient.MODID,
            "textures/gui/logo.png"
    );

    /** Logo + animated dots + "translating N · queued M" counts, top-left corner. */
    public static void thinkingAnimation(GuiGraphics guiGraphics) {
        Minecraft mc = Minecraft.getInstance();

        // 左上角位置
        int x = 10;  // 距離左邊 10 像素
        int y = 10;  // 距離上方 10 像素

        // 圖片尺寸
        int width = 20;
        int height = 20;

        guiGraphics.pose().pushPose();
        // above slot items (z ~150-250) and vanilla tooltips (z 400) when drawn over a screen
        guiGraphics.pose().translate(0, 0, 500);

        // 繪製圖片
        guiGraphics.blit(
                MY_IMAGE,     // 材質位置
                x, y,         // 螢幕位置 (x, y)
                0, 0,         // 材質上的 UV 起始位置
                width, height,// 繪製的寬高
                width, height // 材質的實際寬高
        );

        // "翻譯中 3・待翻 12" -- inFlight = texts inside a request that's already been sent,
        // pending = texts queued for the next batch (waiting for the collect window or a free
        // slot in the requests-per-minute budget)
        Component status = Component.translatable(MicrodaerysTranslatorClient.MODID + ".hud.translating_status",
                Translator.getInFlightCount(), Translator.getPendingCount());
        int textX = x + width + 4;
        int textY = y + height / 2 - mc.font.lineHeight / 2;
        guiGraphics.drawString(mc.font, status, textX, textY, 0xFFFFFFFF, true);

        int distance = 3;
        int pointWidth = 3;
        int pointHeight = 3;

        // wall clock, not level.getGameTime(): this is also drawn over screens, where the game can
        // be paused (singleplayer menus) and the level time would freeze the animation
        int i = (int) (System.currentTimeMillis() / 500 % 4);
        int dotsX = textX + mc.font.width(status) + distance;
        int dotsY = y + height / 2 - pointHeight / 2;

        for (int pointTime = 0; pointTime < i; pointTime++) {
            int left = dotsX + (pointWidth + distance) * pointTime;
            guiGraphics.fill(left, dotsY, left + pointWidth, dotsY + pointHeight, 0xFFFFFFFF);
        }

        guiGraphics.pose().popPose();
    }

    private static boolean shouldShow() {
        return Config.ENABLE_TRANSLATING_ANIMATION_CONFIG.get() && Translator.isTranslating();
    }

    @SubscribeEvent
    public static void onRenderGui(net.minecraftforge.client.event.RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        // with a screen open the HUD sits under the screen's dark background -- onScreenRender
        // draws it on top instead (most translating happens with an inventory/quest book open)
        if (mc.screen != null) return;
        if (shouldShow()) thinkingAnimation(event.getGuiGraphics());
    }

    @SubscribeEvent
    public static void onScreenRender(ScreenEvent.Render.Post event) {
        if (Minecraft.getInstance().player == null) return;
        if (shouldShow()) thinkingAnimation(event.getGuiGraphics());
    }
}
