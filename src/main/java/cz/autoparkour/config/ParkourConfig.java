package cz.autoparkour.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class ParkourConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance()
            .getConfigDir()
            .resolve("autoparkour_pro.json");

    public enum Mode {
        AUTO_PILOT("AUTO-PILOT"),
        EDGE_ASSIST("EDGE ASSIST");

        private final String displayName;

        Mode(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        public Mode next() {
            Mode[] values = values();
            return values[(ordinal() + 1) % values.length];
        }
    }

    public boolean enabled = false;
    public Mode mode = Mode.AUTO_PILOT;

    /** Automaticky sprintuje při běhu a skocích. */
    public boolean autoSprint = true;

    /** Automaticky se na 1x1 blocích přisune k zadní hraně pro rozběh na 3b+1y a 4b skoky. */
    public boolean runwayOptimizer = true;

    /** Stabilizuje a přibrzdí dopad na 1x1 bloky, aby nedošlo k přestřelení. */
    public boolean airBrake = true;

    /** Povolí 360° skenování (nutné pro generovací parkour, kde bloky vznikají i do stran). */
    public boolean omnidirectionalScan = true;

    /** Povolí automatické řešení neo-jumpů (obskok kolem zdi/sloupu). */
    public boolean neoJumps = true;

    /** Rychlost natáčení kamery v Auto-Pilotu (stupně za tick). */
    public float maxYawStepDeg = 42.0f;

    /** Automaticky upravuje i sklon kamery (pitch) směrem k cíli. */
    public boolean autoPitch = true;

    /** Horizontální dosah skenování bloků. */
    public double scanRadius = 6.2;

    /** Ignoruje nebezpečné bloky (láva, oheň, kaktus, magma, prašan). */
    public boolean avoidHazards = true;

    /** HUD panel vpravo nahoře. */
    public boolean hudEnabled = true;
    public int hudMarginRight = 10;
    public int hudMarginTop = 10;

    public static ParkourConfig load() {
        if (Files.exists(CONFIG_PATH)) {
            try {
                String json = Files.readString(CONFIG_PATH);
                ParkourConfig loaded = GSON.fromJson(json, ParkourConfig.class);
                if (loaded != null) {
                    if (loaded.mode == null) loaded.mode = Mode.AUTO_PILOT;
                    if (loaded.maxYawStepDeg < 10.0f) loaded.maxYawStepDeg = 42.0f;
                    if (loaded.scanRadius < 4.5) loaded.scanRadius = 6.2;
                    if (loaded.hudMarginRight <= 0) loaded.hudMarginRight = 10;
                    if (loaded.hudMarginTop <= 0) loaded.hudMarginTop = 10;
                    return loaded;
                }
            } catch (Exception ignored) {
            }
        }
        ParkourConfig fresh = new ParkourConfig();
        fresh.save();
        return fresh;
    }

    public void save() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(this));
        } catch (IOException ignored) {
        }
    }
}
