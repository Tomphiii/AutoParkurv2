package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Plně autonomní AI řadič parkouru (v2).
 *
 * Řídí všechny vstupy (W/A/S/D/Space/Shift/Sprint + kameru), kombinuje
 * WorldTracker (detekce generovaných bloků), LandingScanner (360° 3D graf)
 * a TrajectoryPlanner (MPC rozběh na 3b+1y/4b, neo-jumpy a uzavřenou smyčku ve vzduchu).
 */
public class ParkourController {

    public enum State {
        OFF("VYPNUTO", 0xFF888888),
        SCANNING("HLEDÁ BLOK...", 0xFFBBBBCC),
        WALK_TO_EDGE("PŘESUN K HRANĚ", 0xFF55DDFF),
        RUNWAY_ALIGN("PŘÍPRAVA ROZBĚHU", 0xFFFFAA00),
        RUNWAY_SPRINT("ROZBĚH SPRINT", 0xFFFFDD33),
        JUMP_TRIGGER("ODRAZ!", 0xFF44FF55),
        AIR_MPC("LET (MPC AI)", 0xFF55FFBB),
        LANDING_STABILIZE("STABILIZACE", 0xFFFF77AA);

        private final String label;
        private final int color;

        State(String label, int color) {
            this.label = label;
            this.color = color;
        }

        public String label() {
            return label;
        }

        public int color() {
            return color;
        }
    }

    private final ParkourConfig config;
    private final WorldTracker tracker = new WorldTracker();

    private State state = State.OFF;
    private LandingScanner.JumpTarget activeTarget = null;
    private BlockPos alignedForTarget = null;
    private BlockPos lockedTargetPos = null;

    private boolean wasOnGround = true;
    private int airTicks = 0;
    private int alignTicks = 0;
    private int sprintTicks = 0;
    private int stabilizeTicks = 0;
    private int jumpCooldownTicks = 0;
    private int rescanCooldown = 0;

    private double lastActualSpeed = 0.0;
    private Vec3 prevPos = null;

    // Aktivní stavy kláves ovládaných modem (pro HUD i bezpečné uvolňování)
    private boolean modUp = false;
    private boolean modDown = false;
    private boolean modLeft = false;
    private boolean modRight = false;
    private boolean modJump = false;
    private boolean modShift = false;
    private boolean modSprint = false;

    public ParkourController(ParkourConfig config) {
        this.config = config;
    }

    public State getState() {
        return state;
    }

    public LandingScanner.JumpTarget getActiveTarget() {
        return activeTarget;
    }

    public double getLastActualSpeed() {
        return lastActualSpeed;
    }

    public int getJumpStreak() {
        return tracker.getSuccessfulJumps();
    }

    public boolean isModUp() { return modUp; }
    public boolean isModDown() { return modDown; }
    public boolean isModLeft() { return modLeft; }
    public boolean isModRight() { return modRight; }
    public boolean isModJump() { return modJump; }
    public boolean isModShift() { return modShift; }
    public boolean isModSprint() { return modSprint; }

    public void onToggle(Minecraft mc, boolean enabled) {
        if (!enabled) {
            releaseAllModKeys(mc);
            state = State.OFF;
            activeTarget = null;
            alignedForTarget = null;
            lockedTargetPos = null;
        } else {
            tracker.reset();
            alignedForTarget = null;
            lockedTargetPos = null;
            alignTicks = 0;
            sprintTicks = 0;
            stabilizeTicks = 0;
            state = State.SCANNING;
        }
    }

    /**
     * Běží v ClientTickEvents.START_CLIENT_TICK (před KeyboardInput#tick a LocalPlayer#aiStep).
     */
    public void onStartClientTick(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;

        if (!config.enabled || player == null || level == null || mc.gui.screen() != null) {
            releaseAllModKeys(mc);
            state = config.enabled ? State.SCANNING : State.OFF;
            activeTarget = null;
            prevPos = null;
            return;
        }

        // Nepůsob ve vodě, lávě, na žebříku, s elytrou, v creative letu nebo na mountu
        if (player.isInWater() || player.isInLava() || player.onClimbable()
                || player.isFallFlying() || player.getAbilities().flying || player.isPassenger()) {
            releaseAllModKeys(mc);
            state = State.SCANNING;
            activeTarget = null;
            prevPos = player.position();
            return;
        }

        // Reálná rychlost pohybu za poslední tick (přesnější údaj pro HUD než post-drag deltaMovement)
        Vec3 curPos = player.position();
        if (prevPos != null) {
            lastActualSpeed = Math.hypot(curPos.x - prevPos.x, curPos.z - prevPos.z);
        } else {
            lastActualSpeed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        }
        prevPos = curPos;

        // Aktualizuj sledování světa a nově vygenerovaných bloků
        tracker.update(level, player);

        if (jumpCooldownTicks > 0) jumpCooldownTicks--;
        if (rescanCooldown > 0) rescanCooldown--;

        // Jednorázový skok vždy po 1 ticku uvolni (nuluje noJumpDelay v vanilla MC)
        setKeyJump(mc, false);

        boolean onGround = player.onGround();

        // Přechod VZDUCH -> ZEM (dopad)
        if (onGround && !wasOnGround) {
            airTicks = 0;
            sprintTicks = 0;
            alignTicks = 0;
            alignedForTarget = null;
            lockedTargetPos = null;

            BlockPos landedOn = tracker.findSupportingBlock(level, player);
            if (landedOn != null) {
                tracker.onJumpLanded(player, landedOn);
            }

            // Okamžitý sken dalšího cíle po dopadu
            activeTarget = LandingScanner.findBestTarget(level, player, config, tracker).orElse(null);

            if (config.airBrake && shouldStabilizeLanding(level, player)) {
                stabilizeTicks = 3;
            }
        }

        wasOnGround = onGround;

        if (config.mode == ParkourConfig.Mode.EDGE_ASSIST) {
            handleEdgeAssist(mc, level, player, onGround);
        } else {
            handleAutoPilot(mc, level, player, onGround);
        }
    }

    // =========================================================================
    //  PLNĚ AUTONOMNÍ AUTO-PILOT AI
    // =========================================================================

    private void handleAutoPilot(Minecraft mc, ClientLevel level, LocalPlayer player, boolean onGround) {
        // 1. VE VZDUCHU -> Closed-Loop Air MPC (20x za sekundu aktivně koriguje let)
        if (!onGround) {
            airTicks++;
            state = State.AIR_MPC;
            setKeyShift(mc, false);

            if (activeTarget != null) {
                TrajectoryPlanner.AirControl ctrl = TrajectoryPlanner.computeBestAirControl(
                        level, player,
                        activeTarget.blockPos(),
                        activeTarget.landingCenter(),
                        activeTarget.isolatedPillar(),
                        activeTarget.plan(),
                        airTicks
                );

                smoothAim(player, ctrl.yawDeg(), activeTarget.landingCenter(), config.maxYawStepDeg);
                applyMoveKeys(mc, player, ctrl.forward(), ctrl.strafe(), ctrl.sprint(), false);
            } else {
                // Záložní let bez cíle
                applyMoveKeys(mc, player, 1, 0, config.autoSprint, false);
            }
            return;
        }

        // 2. STABILIZACE PO DOPADU (zabraňuje sklouznutí z 1x1 bloku)
        if (stabilizeTicks > 0) {
            stabilizeTicks--;
            state = State.LANDING_STABILIZE;
            applySafeBrake(mc, player);
            // I během brzdy kontroluj, jestli se právě nevygeneroval nový blok
            if (activeTarget == null) {
                activeTarget = LandingScanner.findBestTarget(level, player, config, tracker).orElse(null);
            }
            return;
        }

        // 3. NA ZEMI: Skenuj / udržuj cíl
        // Pokud nejsme uprostřed rozběhu, pravidelně obnovuj nejlepší cíl (okamžitě chytá nově generované bloky!)
        boolean inFinalSprint = (state == State.RUNWAY_SPRINT && activeTarget != null && sprintTicks < 16);
        if (!inFinalSprint && (activeTarget == null || rescanCooldown == 0 || !isTargetStillValid(level, activeTarget))) {
            Optional<LandingScanner.JumpTarget> found = LandingScanner.findBestTarget(level, player, config, tracker);
            if (found.isPresent()) {
                LandingScanner.JumpTarget next = found.get();
                if (lockedTargetPos == null || !lockedTargetPos.equals(next.blockPos())) {
                    // Nový cíl -> resetuj přípravu rozběhu
                    alignedForTarget = null;
                    alignTicks = 0;
                    sprintTicks = 0;
                    lockedTargetPos = next.blockPos();
                }
                activeTarget = next;
                rescanCooldown = 2;
            } else {
                activeTarget = null;
                lockedTargetPos = null;
                rescanCooldown = 1; // Rychlý rescan 10x/s pro generovací parkour!
            }
        }

        // Pokud žádný cíl není vidět (čekáme na vygenerování dalšího bloku)
        if (activeTarget == null) {
            state = State.SCANNING;
            // Pokud se hráč ještě pohybuje poblíž hrany, podrž Shift, aby nespadl
            Vec3 v = player.getDeltaMovement();
            if (Math.hypot(v.x, v.z) > 0.03) {
                applySafeBrake(mc, player);
            } else {
                releaseAllModKeys(mc);
            }
            return;
        }

        TrajectoryPlanner.JumpPlan plan = activeTarget.plan();
        Vec3 playerPos = player.position();

        // 4. POKUD STOJÍME NA VĚTŠÍ PLATFORMĚ DALEKO OD ODRAZOVÉ HRANY -> PŘESUN K HRANĚ
        double distToTakeoffEdge = Math.hypot(
                playerPos.x - activeTarget.takeoffEdge().x,
                playerPos.z - activeTarget.takeoffEdge().z
        );
        double distToRunwayStart = Math.hypot(
                playerPos.x - plan.runwayStartPos().x,
                playerPos.z - plan.runwayStartPos().z
        );

        boolean alreadyAligned = activeTarget.blockPos().equals(alignedForTarget);

        if (distToTakeoffEdge > 1.85 && distToRunwayStart > 1.55 && !alreadyAligned) {
            state = State.WALK_TO_EDGE;
            Vec3 waypoint = plan.needRunwayAlign() ? plan.runwayStartPos() : activeTarget.takeoffEdge();
            float walkYaw = PhysicsEngine.yawTo(playerPos, waypoint);
            smoothAim(player, walkYaw, activeTarget.landingCenter(), config.maxYawStepDeg);

            // Bezpečnostní pojistka: ověř, že další krok na platformě nespadne do prázdna
            PhysicsEngine.SimState nextStep = PhysicsEngine.predictNextGroundTick(level, player, true, walkYaw);
            if (!nextStep.onGround()) {
                // Jsme už na hraně! Nechoď přes ni naslepo, přepni na skok
                alignedForTarget = activeTarget.blockPos();
                executeSprintAndJump(mc, level, player, activeTarget);
            } else {
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), walkYaw));
                boolean sprintWalk = distToTakeoffEdge > 2.4 && yawErr < 25.0f;
                applyMoveKeys(mc, player, yawErr < 40.0f ? 1 : 0, 0, sprintWalk, false);
            }
            return;
        }

        // 5. PŘÍPRAVA ROZBĚHU NA 1x1 PILÍŘI (pro 3b+1y, 4b, tvrdé diagonály)
        if (config.runwayOptimizer && plan.needRunwayAlign() && !alreadyAligned) {
            state = State.RUNWAY_ALIGN;
            alignTicks++;

            // Dívej se rovnou na cíl, zatímco se v bezpečném plížení přesouváš na startovní bod rozběhu
            smoothAim(player, plan.takeoffYaw(), activeTarget.landingCenter(), config.maxYawStepDeg);

            Vec3 targetStart = plan.runwayStartPos();
            double dx = targetStart.x - playerPos.x;
            double dz = targetStart.z - playerPos.z;
            double errDist = Math.hypot(dx, dz);

            float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), plan.takeoffYaw()));

            if ((errDist <= 0.14 && yawErr <= 8.0f) || alignTicks >= 18) {
                // Připraveno na přesném bodě -> vyrážíme do plného sprintu!
                alignedForTarget = activeTarget.blockPos();
                alignTicks = 0;
                sprintTicks = 0;
                state = State.RUNWAY_SPRINT;
                executeSprintAndJump(mc, level, player, activeTarget);
                return;
            }

            // Převod vektoru chyby do lokálního systému kamery hráče (W/A/S/D při držení Shift)
            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);

            double localFwd = dx * fwdX + dz * fwdZ;
            double localLeft = dx * leftX + dz * leftZ;

            int cmdFwd = localFwd > 0.04 ? 1 : (localFwd < -0.04 ? -1 : 0);
            int cmdStr = localLeft > 0.04 ? 1 : (localLeft < -0.04 ? -1 : 0);

            applyMoveKeys(mc, player, cmdFwd, cmdStr, false, true); // Shift = nemožné spadnout z bloku!
            return;
        }

        // 6. FINÁLNÍ ROZBĚH A PIXEL-PERFECT ODRAZ
        executeSprintAndJump(mc, level, player, activeTarget);
    }

    private void executeSprintAndJump(
            Minecraft mc,
            ClientLevel level,
            LocalPlayer player,
            LandingScanner.JumpTarget target
    ) {
        TrajectoryPlanner.JumpPlan plan = target.plan();
        float aimYaw = (plan.neoSide() != 0)
                ? plan.takeoffYaw()
                : PhysicsEngine.yawTo(player.position(), target.landingCenter());

        smoothAim(player, aimYaw, target.landingCenter(), config.maxYawStepDeg);
        float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), aimYaw));

        // Pokud se kamera ještě otáčí o velký úhel (např. 120° zatáčka), počkej 1-2 ticky na místě v bezpečí
        if (yawErr > 22.0f) {
            state = State.RUNWAY_ALIGN;
            applySafeBrake(mc, player);
            return;
        }

        // Sousední výskok +1y (Step-Up)
        if (plan.strategy() == TrajectoryPlanner.Strategy.STEP_UP) {
            applyMoveKeys(mc, player, 1, 0, false, false);
            if (jumpCooldownTicks == 0) {
                triggerJump(mc, player, false);
            }
            return;
        }

        boolean useSprint = plan.useSprint() && config.autoSprint && PhysicsEngine.canSprint(player);
        state = State.RUNWAY_SPRINT;
        sprintTicks++;

        // Plný pohyb vpřed (bez Shiftu!)
        applyMoveKeys(mc, player, 1, 0, useSprint, false);

        // Přesná 1-ticková predikce: zůstane hráč na zemi po ještě jednom kroku vpřed?
        PhysicsEngine.SimState nextGround = PhysicsEngine.predictNextGroundTick(level, player, useSprint, aimYaw);
        boolean mustJumpNow = !nextGround.onGround() || nextGround.hitWall();

        // Pro snadné/krátké skoky (které nevyžadují maximální hranu) ověř, jestli skok už teď trefí střed
        boolean canJumpEarly = false;
        if (!mustJumpNow && !plan.requireMaxEdge() && sprintTicks >= 2) {
            PhysicsEngine.SimState cur = PhysicsEngine.fromPlayer(player);
            PhysicsEngine.SimState afterJump = PhysicsEngine.stepTick(
                    level, player, cur,
                    useSprint ? PhysicsEngine.TickInput.sprintJump(aimYaw) : PhysicsEngine.TickInput.walkJump(aimYaw)
            );
            // Rychlá kontrola, zda skok z aktuální pozice dosáhne cíle s rezervou
            if (quickJumpReaches(level, player, afterJump, target.blockPos(), target.landingCenter(), useSprint)) {
                canJumpEarly = true;
            }
        }

        if ((mustJumpNow || canJumpEarly) && jumpCooldownTicks == 0) {
            triggerJump(mc, player, useSprint);
            sprintTicks = 0;
        }
    }

    private boolean quickJumpReaches(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState afterJumpTick,
            BlockPos targetBlock,
            Vec3 targetCenter,
            boolean sprint
    ) {
        PhysicsEngine.SimState s = afterJumpTick;
        for (int t = 1; t <= 20; t++) {
            if (s.landedThisTick() || s.onGround()) {
                if (PhysicsEngine.isStandingOnBlock(level, player, s.x(), s.y(), s.z(), targetBlock)) {
                    return Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z) <= 0.42;
                }
                return false;
            }
            if (s.y() < targetCenter.y - 4.0) return false;
            float yaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
            s = PhysicsEngine.stepTick(level, player, s,
                    sprint ? PhysicsEngine.TickInput.sprintForward(yaw) : PhysicsEngine.TickInput.walkForward(yaw));
        }
        return false;
    }

    // =========================================================================
    //  REŽIM EDGE ASSIST (hráč řídí WASD + myš, mod hlídá hranu, sprint a brzdu)
    // =========================================================================

    private void handleEdgeAssist(Minecraft mc, ClientLevel level, LocalPlayer player, boolean onGround) {
        // V assist módu nikdy neovládáme W/A/S/D
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);

        if (!onGround) {
            airTicks++;
            state = State.AIR_MPC;
            setKeyShift(mc, false);
            return;
        }

        if (stabilizeTicks > 0) {
            stabilizeTicks--;
            state = State.LANDING_STABILIZE;
            setKeySprint(mc, false);
            setKeyShift(mc, true);
            if (stabilizeTicks == 0) setKeyShift(mc, false);
            return;
        } else {
            setKeyShift(mc, false);
        }

        boolean movingForward = mc.options.keyUp.isDown() && !mc.options.keyShift.isDown();
        if (!movingForward) {
            setKeySprint(mc, false);
            state = State.SCANNING;
            return;
        }

        boolean sprint = config.autoSprint && PhysicsEngine.canSprint(player);
        if (sprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }

        PhysicsEngine.SimState nextGround = PhysicsEngine.predictNextGroundTick(level, player, sprint, player.getYRot());

        if ((!nextGround.onGround() || nextGround.hitWall()) && jumpCooldownTicks == 0) {
            triggerJump(mc, player, sprint);
            return;
        }

        state = State.RUNWAY_SPRINT;
    }

    // =========================================================================
    //  POMOCNÉ METODY (kamera, brzda, bezpečné ovládání kláves)
    // =========================================================================

    private boolean isTargetStillValid(ClientLevel level, LandingScanner.JumpTarget target) {
        if (Double.isNaN(PhysicsEngine.getBlockTopY(level, target.blockPos()))) {
            return false; // Blok zmizel!
        }
        if (tracker.isRecentlyVisited(target.blockPos()) && !tracker.isNewlySpawned(target.blockPos())) {
            return false;
        }
        return true;
    }

    private boolean shouldStabilizeLanding(ClientLevel level, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        if (Math.hypot(v.x, v.z) < 0.08) {
            return false;
        }
        // Pokud v Auto-Pilotu hned navazuje jednoduchý skok rovně bez rozběhu, nebrzdi — řetěz plynule!
        if (config.mode == ParkourConfig.Mode.AUTO_PILOT && activeTarget != null) {
            TrajectoryPlanner.JumpPlan p = activeTarget.plan();
            float yawDiff = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), p.takeoffYaw()));
            if (!p.needRunwayAlign() && yawDiff < 25.0f && p.strategy() == TrajectoryPlanner.Strategy.DIRECT_SPRINT) {
                return false;
            }
        }
        // Přibrzdi, pokud by setrvačnost shodila hráče z bloku
        return !PhysicsEngine.isSupportedAt(
                level, player,
                player.getX() + v.x * 2.5,
                player.getY(),
                player.getZ() + v.z * 2.5
        );
    }

    private void applySafeBrake(Minecraft mc, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        double speed = Math.hypot(v.x, v.z);
        int cmdFwd = 0;
        int cmdStr = 0;
        if (speed > 0.04) {
            // Proti-impuls proti setrvačnosti
            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);
            double velFwd = v.x * fwdX + v.z * fwdZ;
            double velLeft = v.x * leftX + v.z * leftZ;
            if (velFwd > 0.03) cmdFwd = -1;
            else if (velFwd < -0.03) cmdFwd = 1;
            if (velLeft > 0.03) cmdStr = -1;
            else if (velLeft < -0.03) cmdStr = 1;
        }
        applyMoveKeys(mc, player, cmdFwd, cmdStr, false, true);
    }

    private void triggerJump(Minecraft mc, LocalPlayer player, boolean sprint) {
        if (sprint && PhysicsEngine.canSprint(player)) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }
        setKeyShift(mc, false);
        setKeyJump(mc, true);
        jumpCooldownTicks = 3;
        state = State.JUMP_TRIGGER;
    }

    private void smoothAim(LocalPlayer player, float targetYaw, Vec3 targetCenter, float maxStepDeg) {
        float diffYaw = PhysicsEngine.angleDelta(player.getYRot(), targetYaw);
        float stepYaw = Mth.clamp(diffYaw, -maxStepDeg, maxStepDeg);
        player.setYRot(player.getYRot() + stepYaw);

        if (config.autoPitch && targetCenter != null) {
            Vec3 eye = new Vec3(player.getX(), player.getY() + 1.62, player.getZ());
            float desiredPitch = Mth.clamp(PhysicsEngine.pitchTo(eye, targetCenter), -20.0f, 42.0f);
            float diffPitch = desiredPitch - player.getXRot();
            float stepPitch = Mth.clamp(diffPitch, -10.0f, 10.0f);
            player.setXRot(Mth.clamp(player.getXRot() + stepPitch, -89.0f, 89.0f));
        }
    }

    private void applyMoveKeys(
            Minecraft mc,
            LocalPlayer player,
            int forward,
            int strafe,
            boolean sprint,
            boolean sneak
    ) {
        setKeyUp(mc, forward > 0);
        setKeyDown(mc, forward < 0);
        setKeyLeft(mc, strafe > 0);
        setKeyRight(mc, strafe < 0);
        setKeyShift(mc, sneak);

        boolean wantSprint = sprint && forward > 0 && !sneak && PhysicsEngine.canSprint(player);
        setKeySprint(mc, wantSprint);
        if (wantSprint) {
            player.setSprinting(true);
        }
    }

    private void setKeyUp(Minecraft mc, boolean down) {
        if (down) { mc.options.keyUp.setDown(true); modUp = true; }
        else if (modUp) { mc.options.keyUp.setDown(false); modUp = false; }
    }

    private void setKeyDown(Minecraft mc, boolean down) {
        if (down) { mc.options.keyDown.setDown(true); modDown = true; }
        else if (modDown) { mc.options.keyDown.setDown(false); modDown = false; }
    }

    private void setKeyLeft(Minecraft mc, boolean down) {
        if (down) { mc.options.keyLeft.setDown(true); modLeft = true; }
        else if (modLeft) { mc.options.keyLeft.setDown(false); modLeft = false; }
    }

    private void setKeyRight(Minecraft mc, boolean down) {
        if (down) { mc.options.keyRight.setDown(true); modRight = true; }
        else if (modRight) { mc.options.keyRight.setDown(false); modRight = false; }
    }

    private void setKeyJump(Minecraft mc, boolean down) {
        if (down) { mc.options.keyJump.setDown(true); modJump = true; }
        else if (modJump) { mc.options.keyJump.setDown(false); modJump = false; }
    }

    private void setKeyShift(Minecraft mc, boolean down) {
        if (down) { mc.options.keyShift.setDown(true); modShift = true; }
        else if (modShift) { mc.options.keyShift.setDown(false); modShift = false; }
    }

    private void setKeySprint(Minecraft mc, boolean down) {
        if (down) { mc.options.keySprint.setDown(true); modSprint = true; }
        else if (modSprint) { mc.options.keySprint.setDown(false); modSprint = false; }
    }

    public void releaseAllModKeys(Minecraft mc) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);
        setKeyJump(mc, false);
        setKeyShift(mc, false);
        setKeySprint(mc, false);
        stabilizeTicks = 0;
        alignTicks = 0;
        sprintTicks = 0;
    }
}
