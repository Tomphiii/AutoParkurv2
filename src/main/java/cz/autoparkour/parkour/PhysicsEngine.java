package cz.autoparkour.parkour;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Přesný tick-by-tick simulátor vanilla fyziky Minecraftu 26.3.
 * Zohledňuje reálné pořadí operací LivingEntity#aiStep -> jumpFromGround -> travel -> move -> drag,
 * tření ledu/slime/soul sandu, kolize se stropem (headhitter) i bočními stěnami a lektvary.
 */
public final class PhysicsEngine {

    private static final double GRAVITY = 0.08;
    private static final double VERTICAL_DRAG = 0.98;
    private static final double AIR_DRAG = 0.91;
    private static final double BASE_JUMP_VY = 0.42;
    private static final double SPRINT_JUMP_BOOST = 0.20;
    private static final double BASE_WALK_SPEED = 0.10;
    private static final double SPRINT_MULT = 1.30;
    private static final double INPUT_SCALE = 0.98;
    private static final double AIR_ACCEL_WALK = 0.02;
    private static final double AIR_ACCEL_SPRINT = 0.026;

    private PhysicsEngine() {}

    /**
     * Stav tělesa pro krokovou simulaci.
     * Poznámka: vx, vz představují post-drag rychlost na začátku ticku (přesně jako player.getDeltaMovement()
     * v START_CLIENT_TICK).
     */
    public record SimState(
            double x,
            double y,
            double z,
            double vx,
            double vy,
            double vz,
            boolean onGround,
            boolean hitCeiling,
            boolean hitWall,
            boolean landedThisTick
    ) {
        public Vec3 pos() {
            return new Vec3(x, y, z);
        }

        public double horizontalSpeed() {
            return Math.hypot(vx, vz);
        }
    }

    /**
     * Vstupní příkaz pro 1 tick simulace.
     */
    public record TickInput(
            int forward,   // -1 = S, 0 = nic, +1 = W
            int strafe,    // -1 = D (vpravo), 0 = nic, +1 = A (vlevo)
            boolean jump,
            boolean sprint,
            boolean sneak,
            float yawDeg
    ) {
        public static TickInput sprintForward(float yaw) {
            return new TickInput(1, 0, false, true, false, yaw);
        }

        public static TickInput sprintJump(float yaw) {
            return new TickInput(1, 0, true, true, false, yaw);
        }

        public static TickInput walkForward(float yaw) {
            return new TickInput(1, 0, false, false, false, yaw);
        }

        public static TickInput walkJump(float yaw) {
            return new TickInput(1, 0, true, false, false, yaw);
        }

        public static TickInput idle(float yaw) {
            return new TickInput(0, 0, false, false, false, yaw);
        }
    }

    public static SimState fromPlayer(LocalPlayer player) {
        Vec3 p = player.position();
        Vec3 v = player.getDeltaMovement();
        return new SimState(p.x, p.y, p.z, v.x, v.y, v.z, player.onGround(), false, false, false);
    }

    public static boolean canSprint(LocalPlayer player) {
        return player.getFoodData().getFoodLevel() > 6 || player.getAbilities().mayfly;
    }

    public static double getSpeedModifier(LocalPlayer player) {
        double mult = 1.0;
        MobEffectInstance speed = player.getEffect(MobEffects.SPEED);
        if (speed != null) {
            mult *= 1.0 + 0.2 * (speed.getAmplifier() + 1);
        }
        MobEffectInstance slow = player.getEffect(MobEffects.SLOWNESS);
        if (slow != null) {
            mult *= Math.max(0.1, 1.0 - 0.15 * (slow.getAmplifier() + 1));
        }
        return mult;
    }

    public static double getJumpVelocity(ClientLevel level, LocalPlayer player, double x, double y, double z) {
        BlockPos below = BlockPos.containing(x, y - 0.05, z);
        float jumpFactor = level.getBlockState(below).getBlock().getJumpFactor();
        double vy = BASE_JUMP_VY * jumpFactor;
        MobEffectInstance jumpBoost = player.getEffect(MobEffects.JUMP_BOOST);
        if (jumpBoost != null) {
            vy += 0.1 * (jumpBoost.getAmplifier() + 1);
        }
        return vy;
    }

    public static float getFrictionBelow(ClientLevel level, double x, double y, double z) {
        BlockPos below = BlockPos.containing(x, y - 0.500001, z);
        BlockState state = level.getBlockState(below);
        if (state.getCollisionShape(level, below).isEmpty()) {
            below = BlockPos.containing(x, y - 0.05, z);
            state = level.getBlockState(below);
        }
        if (state.getCollisionShape(level, below).isEmpty()) {
            return 0.6f;
        }
        return state.getBlock().getFriction();
    }

    public static float getSpeedFactorAt(ClientLevel level, double x, double y, double z) {
        BlockPos at = BlockPos.containing(x, y - 0.05, z);
        Block block = level.getBlockState(at).getBlock();
        return block.getSpeedFactor();
    }

    /**
     * Post-drag rychlost na plném sprintu na normálním bloku (0.6 tření) je ~0.152 b/t.
     * Pre-drag posun za tick je ~0.280 b/t.
     */
    public static double getFullSprintPostDragSpeed(LocalPlayer player) {
        return 0.151 * getSpeedModifier(player);
    }

    public static AABB boxAt(LocalPlayer player, double x, double y, double z) {
        double hw = player.getBbWidth() * 0.5;
        double h = player.getBbHeight();
        return new AABB(x - hw, y, z - hw, x + hw, y + h, z + hw);
    }

    public static boolean isSupported(ClientLevel level, LocalPlayer player, AABB box) {
        return !level.noCollision(player, box.move(0.0, -0.05, 0.0));
    }

    public static boolean isSupportedAt(ClientLevel level, LocalPlayer player, double x, double y, double z) {
        return isSupported(level, player, boxAt(player, x, y, z));
    }

    public static boolean hasSpaceAt(ClientLevel level, LocalPlayer player, double x, double y, double z) {
        return level.noCollision(player, boxAt(player, x, y, z));
    }

    /**
     * Provede PŘESNĚ JEDEN tick vanilla fyziky se zadaným vstupem.
     */
    public static SimState stepTick(
            ClientLevel level,
            LocalPlayer player,
            SimState state,
            TickInput input
    ) {
        double x = state.x;
        double y = state.y;
        double z = state.z;
        double vx = state.vx;
        double vy = state.vy;
        double vz = state.vz;
        boolean wasOnGround = state.onGround;

        boolean sprintActive = input.sprint && input.forward > 0 && !input.sneak && canSprint(player);

        double yawRad = Math.toRadians(input.yawDeg);
        double sinYaw = Math.sin(yawRad);
        double cosYaw = Math.cos(yawRad);

        // 1. jumpFromGround() probíhá v vanilla MC PŘED travel()
        if (input.jump && wasOnGround) {
            vy = getJumpVelocity(level, player, x, y, z);
            if (sprintActive) {
                vx -= sinYaw * SPRINT_JUMP_BOOST;
                vz += cosYaw * SPRINT_JUMP_BOOST;
            }
        }

        // 2. Výpočet zrychlení (handleRelativeFrictionAndCalculateMovement)
        float friction = wasOnGround ? getFrictionBelow(level, x, y, z) : 0.6f;
        float speedFactor = wasOnGround ? getSpeedFactorAt(level, x, y, z) : 1.0f;
        double speedMod = getSpeedModifier(player);

        double forwardImp = input.forward;
        double strafeImp = input.strafe;
        if (input.sneak) {
            forwardImp *= 0.3;
            strafeImp *= 0.3;
        }

        double mag = Math.hypot(forwardImp, strafeImp);
        if (mag > 1.0) {
            forwardImp /= mag;
            strafeImp /= mag;
        }
        forwardImp *= INPUT_SCALE;
        strafeImp *= INPUT_SCALE;

        double accel;
        if (wasOnGround) {
            double moveSpeed = BASE_WALK_SPEED * (sprintActive ? SPRINT_MULT : 1.0) * speedMod;
            double f3 = friction * friction * friction;
            accel = moveSpeed * (0.21600002 / Math.max(0.05, f3));
        } else {
            accel = (sprintActive ? AIR_ACCEL_SPRINT : AIR_ACCEL_WALK) * speedMod;
        }

        // Minecraft moveRelative transformace z lokálních os (strafe, forward) do světových (X, Z)
        double ax = (strafeImp * cosYaw - forwardImp * sinYaw) * accel;
        double az = (forwardImp * cosYaw + strafeImp * sinYaw) * accel;
        vx += ax;
        vz += az;

        // 3. Krok kolize a posunu (Entity#move - osa Y, X, Z)
        double hw = player.getBbWidth() * 0.5;
        double h = player.getBbHeight();

        boolean hitCeiling = false;
        boolean hitWall = false;
        boolean nowOnGround = false;

        AABB box = new AABB(x - hw, y, z - hw, x + hw, y + h, z + hw);

        // Osa Y
        if (Math.abs(vy) > 1e-7) {
            if (level.noCollision(player, box.move(0.0, vy, 0.0))) {
                y += vy;
            } else {
                if (vy > 0.0) {
                    hitCeiling = true;
                    double lo = 0.0, hi = vy;
                    for (int i = 0; i < 6; i++) {
                        double mid = (lo + hi) * 0.5;
                        if (level.noCollision(player, box.move(0.0, mid, 0.0))) lo = mid;
                        else hi = mid;
                    }
                    y += lo;
                    vy = 0.0;
                } else {
                    nowOnGround = true;
                    double lo = 0.0, hi = -vy;
                    for (int i = 0; i < 6; i++) {
                        double mid = (lo + hi) * 0.5;
                        if (level.noCollision(player, box.move(0.0, -mid, 0.0))) lo = mid;
                        else hi = mid;
                    }
                    y -= lo;
                    vy = 0.0;
                }
            }
        } else if (wasOnGround) {
            // Pokud stojíme na zemi bez vy, ověř, zda pod námi po horizontálním pohybu zůstane zem
            nowOnGround = false; // vyhodnotíme až po X/Z posunu
        }

        // Osa X
        box = new AABB(x - hw, y, z - hw, x + hw, y + h, z + hw);
        if (Math.abs(vx) > 1e-7) {
            if (level.noCollision(player, box.move(vx, 0.0, 0.0))) {
                x += vx;
            } else {
                hitWall = true;
                double sign = Math.signum(vx);
                double lo = 0.0, hi = Math.abs(vx);
                for (int i = 0; i < 5; i++) {
                    double mid = (lo + hi) * 0.5;
                    if (level.noCollision(player, box.move(sign * mid, 0.0, 0.0))) lo = mid;
                    else hi = mid;
                }
                x += sign * lo;
                vx = 0.0;
            }
        }

        // Osa Z
        box = new AABB(x - hw, y, z - hw, x + hw, y + h, z + hw);
        if (Math.abs(vz) > 1e-7) {
            if (level.noCollision(player, box.move(0.0, 0.0, vz))) {
                z += vz;
            } else {
                hitWall = true;
                double sign = Math.signum(vz);
                double lo = 0.0, hi = Math.abs(vz);
                for (int i = 0; i < 5; i++) {
                    double mid = (lo + hi) * 0.5;
                    if (level.noCollision(player, box.move(0.0, 0.0, sign * mid))) lo = mid;
                    else hi = mid;
                }
                z += sign * lo;
                vz = 0.0;
            }
        }

        // Kontrola opory na konci ticku (pokud jsme neskákali nahoru)
        if (!nowOnGround && vy <= 0.0) {
            AABB finalBox = new AABB(x - hw, y, z - hw, x + hw, y + h, z + hw);
            nowOnGround = !level.noCollision(player, finalBox.move(0.0, -0.05, 0.0));
        }

        // 4. Drag & gravitace na konci ticku (v vanilla MC používá g z doby PŘED move()!)
        double drag = wasOnGround ? (friction * AIR_DRAG) : AIR_DRAG;
        vx *= drag * speedFactor;
        vz *= drag * speedFactor;

        if (!nowOnGround) {
            vy = (vy - GRAVITY) * VERTICAL_DRAG;
        } else {
            vy = 0.0;
        }

        boolean landedThisTick = !wasOnGround && nowOnGround;
        return new SimState(x, y, z, vx, vy, vz, nowOnGround, hitCeiling, hitWall, landedThisTick);
    }

    /**
     * Predikuje přesně 1 pozemní tick vpřed (bez skoku) — používá se pro pixel-perfect detekci hrany!
     */
    public static SimState predictNextGroundTick(
            ClientLevel level,
            LocalPlayer player,
            boolean sprint,
            float yawDeg
    ) {
        SimState current = fromPlayer(player);
        TickInput in = sprint ? TickInput.sprintForward(yawDeg) : TickInput.walkForward(yawDeg);
        return stepTick(level, player, current, in);
    }

    /**
     * Vrací přesný střed a nejvyšší plochu kolizního tvaru bloku (funguje i na ploty, tyče, slaby, schody).
     * Vrací null, pokud blok nemá pevnou kolizi.
     */
    public static Vec3 getBlockLandingCenter(ClientLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return null;
        }
        AABB bounds = shape.bounds();
        double cx = pos.getX() + (bounds.minX + bounds.maxX) * 0.5;
        double cz = pos.getZ() + (bounds.minZ + bounds.maxZ) * 0.5;
        double topY = pos.getY() + bounds.maxY;
        return new Vec3(cx, topY, cz);
    }

    public static double getBlockTopY(ClientLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        VoxelShape shape = state.getCollisionShape(level, pos);
        if (shape.isEmpty()) {
            return Double.NaN;
        }
        return pos.getY() + shape.max(Direction.Axis.Y);
    }

    /**
     * Ověří, zda pozice těla hráče (střed x, y, z) reálně stojí na zadaném cílovém bloku.
     */
    public static boolean isStandingOnBlock(ClientLevel level, LocalPlayer player, double x, double y, double z, BlockPos targetBlock) {
        BlockState state = level.getBlockState(targetBlock);
        VoxelShape shape = state.getCollisionShape(level, targetBlock);
        if (shape.isEmpty()) {
            return false;
        }
        AABB b = shape.bounds().move(targetBlock.getX(), targetBlock.getY(), targetBlock.getZ());
        double hw = player.getBbWidth() * 0.5;
        boolean overlapX = (x + hw) > (b.minX + 0.01) && (x - hw) < (b.maxX - 0.01);
        boolean overlapZ = (z + hw) > (b.minZ + 0.01) && (z - hw) < (b.maxZ - 0.01);
        boolean matchY = Math.abs(y - b.maxY) <= 0.18;
        return overlapX && overlapZ && matchY;
    }

    public static boolean isHazardousBlock(ClientLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        return state.is(Blocks.LAVA)
                || state.is(Blocks.FIRE)
                || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.CACTUS)
                || state.is(Blocks.CAMPFIRE)
                || state.is(Blocks.SOUL_CAMPFIRE)
                || state.is(Blocks.POWDER_SNOW)
                || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.is(Blocks.WITHER_ROSE);
    }

    public static float yawTo(double fromX, double fromZ, double toX, double toZ) {
        double dx = toX - fromX;
        double dz = toZ - fromZ;
        return (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
    }

    public static float yawTo(Vec3 from, Vec3 to) {
        return yawTo(from.x, from.z, to.x, to.z);
    }

    public static float pitchTo(Vec3 eyePos, Vec3 targetPos) {
        double dx = targetPos.x - eyePos.x;
        double dy = targetPos.y - eyePos.y;
        double dz = targetPos.z - eyePos.z;
        double horiz = Math.hypot(dx, dz);
        return (float) (-Mth.atan2(dy, Math.max(0.01, horiz)) * (180.0 / Math.PI));
    }

    public static float angleDelta(float currentDeg, float targetDeg) {
        return Mth.wrapDegrees(targetDeg - currentDeg);
    }
}
