package cz.autoparkour.hud;

import cz.autoparkour.config.ParkourConfig;
import cz.autoparkour.parkour.LandingScanner;
import cz.autoparkour.parkour.ParkourController;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Moderní HUD panel ukotvený VPRAVO NAHOŘE (Minecraft 26.3 GuiGraphicsExtractor).
 * Zobrazuje režim, stav AI, rychlost, sérii skoků, strategii cíle i živý indikátor kláves.
 */
public final class ParkourHud {

    private final ParkourConfig config;
    private final ParkourController controller;

    public ParkourHud(ParkourConfig config, ParkourController controller) {
        this.config = config;
        this.controller = controller;
    }

    public void render(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        if (!config.hudEnabled) {
            return;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.gui.hud.isHidden()) {
            return;
        }

        Font font = mc.font;
        ParkourController.State state = controller.getState();
        LandingScanner.JumpTarget target = controller.getActiveTarget();

        String modeTag = config.enabled ? config.mode.displayName() : "VYPNUTO";
        String line1 = "AutoParkour AI v2  [" + modeTag + "]";
        String line2 = state.label()
                + String.format("  |  %.3f b/t  |  #%d", controller.getLastActualSpeed(), controller.getJumpStreak());

        String line3;
        int line3Color;
        if (target != null) {
            String newTag = target.newlySpawned() ? " NEW!" : "";
            String strat = target.plan().strategy().label();
            line3 = "Cíl: " + target.shortLabel() + " [" + strat + "]" + newTag;
            line3Color = target.newlySpawned()
                    ? 0xFF55FFFF
                    : (target.isHardJump() ? 0xFFFFCC44 : 0xFF55FF77);
        } else {
            line3 = "Cíl: ---  |  Brzda: " + (config.airBrake ? "ZAP" : "VYP");
            line3Color = 0xFF9AA3B2;
        }

        int minWidth = 176;
        int textWidth = Math.max(font.width(line1), Math.max(font.width(line2), font.width(line3)));
        int width = Math.max(minWidth, textWidth + 16);
        int height = 52;

        // Ukotvení VPRAVO NAHOŘE podle aktuálního GUI rozlišení
        int x = graphics.guiWidth() - width - config.hudMarginRight;
        int y = config.hudMarginTop;

        // Tmavé poloprůhledné pozadí + tenký rámeček
        graphics.fill(x, y, x + width, y + height, 0xC410141D);
        graphics.outline(x, y, width, height, 0x44FFFFFF);

        // Pravý barevný akcentní proužek podle aktuálního stavu AI
        int accent = config.enabled ? state.color() : 0xFF555566;
        graphics.fill(x + width - 3, y, x + width, y + height, accent);

        // Texty (v 26.3 musí barvy obsahovat plnou alfu 0xFF......)
        graphics.text(font, line1, x + 7, y + 5, config.enabled ? 0xFFFFFFFF : 0xFF999999, true);
        graphics.text(font, line2, x + 7, y + 16, state.color(), true);
        graphics.text(font, line3, x + 7, y + 27, line3Color, true);

        // Živý indikátor stisknutých AI kláves dole v panelu
        int ky = y + 39;
        int kx = x + 7;
        kx = drawKeyPill(graphics, font, kx, ky, "W", controller.isModUp());
        kx = drawKeyPill(graphics, font, kx, ky, "A", controller.isModLeft());
        kx = drawKeyPill(graphics, font, kx, ky, "S", controller.isModDown());
        kx = drawKeyPill(graphics, font, kx, ky, "D", controller.isModRight());
        kx = drawKeyPill(graphics, font, kx + 2, ky, "SPC", controller.isModJump());
        kx = drawKeyPill(graphics, font, kx, ky, "SHF", controller.isModShift());
        drawKeyPill(graphics, font, kx, ky, "SPR", controller.isModSprint());
    }

    private int drawKeyPill(GuiGraphicsExtractor graphics, Font font, int x, int y, String label, boolean active) {
        int pw = font.width(label) + 6;
        int ph = 10;
        int bg = active ? 0xDD22AA55 : 0x88222836;
        int fg = active ? 0xFFFFFFFF : 0xFF6B7485;
        graphics.fill(x, y, x + pw, y + ph, bg);
        graphics.text(font, label, x + 3, y + 1, fg, false);
        return x + pw + 3;
    }
}
