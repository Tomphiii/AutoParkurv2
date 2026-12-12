package cz.autoparkour.parkour;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Model Predictive Control (MPC) řešič parkourových skoků.
 *
 * 1. Plánování na zemi: vyzkouší více strategií (StepUp, WalkHop, DirectSprint, OptimalRunway
 *    pro 3b+1y a 4b, i Neo-Left / Neo-Right kolem překážek) pomocí skutečné tick-by-tick simulace.
 * 2. Řízení ve vzduchu (AIR MPC): 20x za sekundu simuluje 11 možných kombinací kláves (W/A/S/D/Sprint/Coast)
 *    a volí tu, která přistane nejblíže středu cílového bloku s nejbezpečnější rychlostí.
 */
public final class TrajectoryPlanner {

    public enum Strategy {
        WALK_TO_EDGE("PŘESUN"),
        STEP_UP("VÝSKOK +1Y"),
        WALK_JUMP("KRÁTKÝ SKOK"),
        DIRECT_SPRINT("SPRINT SKOK"),
        RUNWAY_SPRINT("ROZBĚH 3b+1y/4b"),
        NEO_LEFT("NEO VLEVO"),
        NEO_RIGHT("NEO VPRAVO");

        private final String label;

        Strategy(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record JumpPlan(
            Strategy strategy,
            Vec3 runwayStartPos,
            Vec3 takeoffEdgePos,
            float takeoffYaw,
            boolean requireMaxEdge,
            boolean needRunwayAlign,
            boolean useSprint,
            int neoSide,          // -1 = vlevo, 0 = rovně, +1 = vpravo
            int neoOutTicks,
            float neoOutYawOffset,
            double predictedMargin, // čím menší vzdálenost od středu cíle, tím lepší (0 = trefa na střed)
            boolean verified
    ) {}

    public record AirControl(
            int forward,
            int strafe,
            boolean sprint,
            float yawDeg,
            boolean landsOnTarget
    ) {}

    private TrajectoryPlanner() {}

    /**
     * Najde nejlepší ověřený plán pro skok z aktuální platformy na cílový blok.
     */
    public static JumpPlan planJump(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            boolean allowNeo,
            boolean allowRunway
    ) {
        Vec3 playerPos = player.position();
        double dy = targetCenter.y - playerPos.y;
        double horizDist = Math.hypot(targetCenter.x - playerPos.x, targetCenter.z - playerPos.z);
        float directYaw = PhysicsEngine.yawTo(takeoffAnchor, targetCenter);

        // 0. Jednoduchý sousední výskok +1y přímo u hráče
        if (horizDist <= 1.65 && dy >= 0.35 && dy <= 1.25) {
            PhysicsEngine.SimState s = PhysicsEngine.fromPlayer(player);
            if (simulateSimpleJumpToTarget(level, player, s, directYaw, false, 14, targetBlock, targetCenter) < 0.72) {
                return new JumpPlan(
                        Strategy.STEP_UP, playerPos, takeoffAnchor, directYaw,
                        false, false, false, 0, 0, 0f, 0.1, true
                );
            }
        }

        JumpPlan best = null;

        // 1. Krátký chůzový skok (pro 1b-2b mezery, aby hráč nepřestřelil)
        if (horizDist <= 3.3 && dy <= 1.1) {
            double err = simulateFromEdgeWithAirMpc(
                    level, player, takeoffAnchor, 0.08, directYaw, false, targetBlock, targetCenter
            );
            if (err < 0.72) {
                best = new JumpPlan(
                        Strategy.WALK_JUMP, takeoffAnchor, takeoffAnchor, directYaw,
                        false, false, false, 0, 0, 0f, err, true
                );
            }
        }

        // 2. Přímý sprint skok z aktuální pozice (pokud je hráč blízko hrany a stačí stávající rozběh)
        double distFromAnchor = Math.hypot(playerPos.x - takeoffAnchor.x, playerPos.z - takeoffAnchor.z);
        if (distFromAnchor <= 1.45) {
            PhysicsEngine.SimState cur = PhysicsEngine.fromPlayer(player);
            double errNow = simulateRunFromStateAndJump(
                    level, player, cur, directYaw, true, targetBlock, targetCenter
            );
            if (errNow < 0.72) {
                boolean isHard = (dy >= 0.5 && horizDist >= 3.2) || horizDist >= 4.2;
                JumpPlan directPlan = new JumpPlan(
                        Strategy.DIRECT_SPRINT, playerPos, takeoffAnchor, directYaw,
                        isHard, false, true, 0, 0, 0f, errNow, true
                );
                if (best == null || directPlan.predictedMargin() + 0.08 < best.predictedMargin()) {
                    best = directPlan;
                }
            }
        }

        // 3. Optimalizovaný rozběh (RUNWAY_SPRINT) — řeší 3b+1y, 4b rovně i těžké diagonály na 1x1 pilířích!
        if (allowRunway) {
            JumpPlan runwayPlan = planOptimalRunway(level, player, targetBlock, targetCenter, takeoffAnchor, directYaw);
            if (runwayPlan != null) {
                // Použij runway, pokud přímý skok nevyšel NEBO runway dává výrazně bezpečnější dopad
                if (best == null || (best.strategy() != Strategy.WALK_JUMP && runwayPlan.predictedMargin() + 0.18 < best.predictedMargin())) {
                    best = runwayPlan;
                }
            }
        }

        // 4. Neo-Jump řešič (pokud přímá cesta selhala kvůli zdi nebo sloupu v cestě!)
        if (best == null && allowNeo && horizDist <= 5.2) {
            JumpPlan neo = planNeoJump(level, player, targetBlock, targetCenter, takeoffAnchor, directYaw);
            if (neo != null) {
                best = neo;
            }
        }

        return best;
    }

    /**
     * Proskenuje bezpečnou rozběhovou dráhu směrem dozadu od hrany na současné platformě
     * a najde přesný startovní bod, ze kterého sprint na hranu trefí cíl s maximální rezervou.
     */
    private static JumpPlan planOptimalRunway(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            float directYaw
    ) {
        double rad = Math.toRadians(directYaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        // Najdi nejzazší bezpečný bod za takeoffAnchor na téže výškové úrovni
        double maxBack = 0.0;
        for (double b = 0.08; b <= 2.40; b += 0.08) {
            double sx = takeoffAnchor.x - dirX * b;
            double sz = takeoffAnchor.z - dirZ * b;
            if (PhysicsEngine.isSupportedAt(level, player, sx, takeoffAnchor.y, sz)
                    && PhysicsEngine.hasSpaceAt(level, player, sx, takeoffAnchor.y, sz)) {
                maxBack = b;
            } else {
                break;
            }
        }

        if (maxBack < 0.35) {
            return null;
        }

        // Vzorkuj několik startovních bodů po rozběhové dráze (včetně optimální vzdálenosti ~1.35b pro 1x1 blok!)
        double safeMax = Math.max(0.25, maxBack - 0.08);
        double[] candidateBacks = {
                safeMax,
                Math.max(0.25, safeMax - 0.12),
                Math.max(0.25, safeMax - 0.24),
                Math.min(safeMax, 1.35),
                Math.min(safeMax, 1.05)
        };

        Vec3 bestStart = null;
        double bestErr = Double.MAX_VALUE;

        for (double b : candidateBacks) {
            double sx = takeoffAnchor.x - dirX * b;
            double sz = takeoffAnchor.z - dirZ * b;
            if (!PhysicsEngine.isSupportedAt(level, player, sx, takeoffAnchor.y, sz)) {
                continue;
            }
            PhysicsEngine.SimState startState = new PhysicsEngine.SimState(
                    sx, takeoffAnchor.y, sz, 0.0, 0.0, 0.0, true, false, false, false
            );
            double err = simulateRunFromStateAndJump(
                    level, player, startState, directYaw, true, targetBlock, targetCenter
            );
            if (err < bestErr) {
                bestErr = err;
                bestStart = new Vec3(sx, takeoffAnchor.y, sz);
            }
        }

        if (bestStart != null && bestErr < 0.72) {
            // Zjisti, jestli hráč už náhodou nestojí za nebo blízko optimálního startu
            Vec3 p = player.position();
            double distToStart = Math.hypot(p.x - bestStart.x, p.z - bestStart.z);
            boolean needAlign = distToStart > 0.28;
            return new JumpPlan(
                    Strategy.RUNWAY_SPRINT,
                    bestStart,
                    takeoffAnchor,
                    directYaw,
                    true,
                    needAlign,
                    true,
                    0, 0, 0f,
                    bestErr,
                    true
            );
        }

        return null;
    }

    /**
     * Řeší Neo-Jumpy (obskok kolem zdi nebo sloupu vlevo či vpravo).
     */
    private static JumpPlan planNeoJump(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            Vec3 takeoffAnchor,
            float directYaw
    ) {
        int[] sides = {-1, 1};
        float[] yawOffsets = {28.0f, 40.0f, 52.0f};
        int[] outTicksList = {3, 4, 5};

        JumpPlan bestNeo = null;

        for (int side : sides) {
            for (float yawOff : yawOffsets) {
                for (int outTicks : outTicksList) {
                    float signedOff = side * yawOff;
                    double err = simulateNeoCurve(
                            level, player, takeoffAnchor, directYaw, signedOff, outTicks, targetBlock, targetCenter
                    );
                    if (err < 0.72 && (bestNeo == null || err < bestNeo.predictedMargin())) {
                        bestNeo = new JumpPlan(
                                side < 0 ? Strategy.NEO_LEFT : Strategy.NEO_RIGHT,
                                takeoffAnchor,
                                takeoffAnchor,
                                Mth.wrapDegrees(directYaw + signedOff),
                                true,
                                false,
                                true,
                                side,
                                outTicks,
                                signedOff,
                                err,
                                true
                        );
                    }
                }
            }
        }
        return bestNeo;
    }

    /**
     * Simuluje rozběh ze zadaného stavu až na poslední podepřený tick na hraně a pak skok + AIR MPC.
     * Vrací vzdálenost dopadu od středu cíle (menší = lepší; >= 999 znamená neúspěch).
     */
    private static double simulateRunFromStateAndJump(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState startState,
            float yawDeg,
            boolean sprint,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        PhysicsEngine.SimState s = startState;
        PhysicsEngine.TickInput runInput = sprint
                ? PhysicsEngine.TickInput.sprintForward(yawDeg)
                : PhysicsEngine.TickInput.walkForward(yawDeg);

        double bestErr = 999.0;

        for (int groundTick = 0; groundTick < 14; groundTick++) {
            PhysicsEngine.SimState nextGround = PhysicsEngine.stepTick(level, player, s, runInput);

            boolean isEdgeTick = !nextGround.onGround() || nextGround.hitWall();

            // Otestuj skok z tohoto ticku, pokud jsme na hraně NEBO jsme už ušli část rozběhu
            if (isEdgeTick || groundTick >= 2) {
                double err = simulateJumpWithSmartAirControl(
                        level, player, s, yawDeg, sprint, targetBlock, targetCenter
                );
                if (err < bestErr) {
                    bestErr = err;
                }
            }

            if (isEdgeTick) {
                break; // Další pozemní tick by spadl z hrany
            }
            s = nextGround;
        }

        return bestErr;
    }

    private static double simulateFromEdgeWithAirMpc(
            ClientLevel level,
            LocalPlayer player,
            Vec3 edgePos,
            double startSpeed,
            float yawDeg,
            boolean sprint,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        double rad = Math.toRadians(yawDeg);
        double vx = -Math.sin(rad) * startSpeed;
        double vz = Math.cos(rad) * startSpeed;
        PhysicsEngine.SimState start = new PhysicsEngine.SimState(
                edgePos.x, edgePos.y, edgePos.z, vx, 0.0, vz, true, false, false, false
        );
        return simulateJumpWithSmartAirControl(level, player, start, yawDeg, sprint, targetBlock, targetCenter);
    }

    /**
     * Simuluje skok s různou délkou držení W ve vzduchu (řeší jak 1b/2b skoky bez přestřelení,
     * tak 3b+1y / 4b plným držením W+Sprint).
     */
    private static double simulateJumpWithSmartAirControl(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState takeoffState,
            float yawDeg,
            boolean sprint,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        double bestErr = 999.0;
        int[] holdProfiles = {20, 9, 6, 4, 2, 0};

        for (int holdTicks : holdProfiles) {
            PhysicsEngine.SimState s = PhysicsEngine.stepTick(
                    level, player, takeoffState,
                    sprint ? PhysicsEngine.TickInput.sprintJump(yawDeg) : PhysicsEngine.TickInput.walkJump(yawDeg)
            );

            for (int t = 1; t <= 22; t++) {
                if (s.landedThisTick() || s.onGround()) {
                    if (PhysicsEngine.isStandingOnBlock(level, player, s.x(), s.y(), s.z(), targetBlock)) {
                        double err = Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
                        if (err < bestErr) {
                            bestErr = err;
                        }
                    }
                    break;
                }
                if (s.y() < targetCenter.y - 4.5) {
                    break;
                }

                float aimYaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
                PhysicsEngine.TickInput airIn;
                if (t <= holdTicks) {
                    airIn = sprint
                            ? PhysicsEngine.TickInput.sprintForward(aimYaw)
                            : PhysicsEngine.TickInput.walkForward(aimYaw);
                } else {
                    // Aktivní přibrzdění, pokud už jsme nad cílem a hrozí přestřelení
                    double distToCenter = Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
                    if (distToCenter < 0.45 && s.horizontalSpeed() > 0.14) {
                        airIn = new PhysicsEngine.TickInput(-1, 0, false, false, false, aimYaw);
                    } else {
                        airIn = PhysicsEngine.TickInput.idle(aimYaw);
                    }
                }
                s = PhysicsEngine.stepTick(level, player, s, airIn);
            }

            if (bestErr < 0.18) {
                break; // Perfektní zásah do středu
            }
        }

        return bestErr;
    }

    private static double simulateSimpleJumpToTarget(
            ClientLevel level,
            LocalPlayer player,
            PhysicsEngine.SimState start,
            float yawDeg,
            boolean sprint,
            int maxTicks,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        PhysicsEngine.SimState s = PhysicsEngine.stepTick(
                level, player, start,
                sprint ? PhysicsEngine.TickInput.sprintJump(yawDeg) : PhysicsEngine.TickInput.walkJump(yawDeg)
        );
        for (int t = 1; t <= maxTicks; t++) {
            if (s.landedThisTick() || s.onGround()) {
                if (PhysicsEngine.isStandingOnBlock(level, player, s.x(), s.y(), s.z(), targetBlock)) {
                    return Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
                }
                return 999.0;
            }
            float aim = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
            s = PhysicsEngine.stepTick(level, player, s, PhysicsEngine.TickInput.walkForward(aim));
        }
        return 999.0;
    }

    private static double simulateNeoCurve(
            ClientLevel level,
            LocalPlayer player,
            Vec3 edgePos,
            float directYaw,
            float signedYawOffset,
            int outTicks,
            BlockPos targetBlock,
            Vec3 targetCenter
    ) {
        float outYaw = Mth.wrapDegrees(directYaw + signedYawOffset);
        double rad = Math.toRadians(outYaw);
        double vx = -Math.sin(rad) * 0.13;
        double vz = Math.cos(rad) * 0.13;
        PhysicsEngine.SimState s = new PhysicsEngine.SimState(
                edgePos.x, edgePos.y, edgePos.z, vx, 0.0, vz, true, false, false, false
        );

        // Odraz ven kolem překážky
        s = PhysicsEngine.stepTick(level, player, s, PhysicsEngine.TickInput.sprintJump(outYaw));

        for (int t = 1; t <= 22; t++) {
            if (s.landedThisTick() || s.onGround()) {
                if (PhysicsEngine.isStandingOnBlock(level, player, s.x(), s.y(), s.z(), targetBlock)) {
                    return Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
                }
                return 999.0;
            }
            if (s.y() < targetCenter.y - 4.0) {
                return 999.0;
            }

            float curYaw;
            if (t <= outTicks) {
                curYaw = outYaw;
            } else {
                curYaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
            }
            s = PhysicsEngine.stepTick(level, player, s, PhysicsEngine.TickInput.sprintForward(curYaw));
        }
        return 999.0;
    }

    /**
     * UZAVŘENÁ SMYČKA VE VZDUCHU (Closed-Loop Air MPC) — běží každý tick letu!
     * Otestuje 10 kombinací vstupů z reálné pozice a rychlosti hráče a vybere ten,
     * který nasměruje hráče přesně na střed cílového bloku a zabrání přestřelení.
     */
    public static AirControl computeBestAirControl(
            ClientLevel level,
            LocalPlayer player,
            BlockPos targetBlock,
            Vec3 targetCenter,
            boolean isolatedPillar,
            JumpPlan plan,
            int airTicks
    ) {
        PhysicsEngine.SimState current = PhysicsEngine.fromPlayer(player);
        float aimYaw = PhysicsEngine.yawTo(current.x(), current.z(), targetCenter.x, targetCenter.z);

        // Pokud probíhá úvodní fáze Neo-Jumpu (obskok kolem zdi), drž venkovní oblouk
        if (plan != null && plan.neoSide() != 0 && airTicks <= plan.neoOutTicks()) {
            return new AirControl(1, 0, true, plan.takeoffYaw(), false);
        }

        // Kandidátní akce pro tento tick: (forward, strafe, sprint)
        int[][] actions = {
                {1, 0, 1},   // W + Sprint (plný dopředný tah)
                {1, 0, 0},   // W (jemný dopředný tah)
                {0, 0, 0},   // Coast (bez kláves)
                {-1, 0, 0},  // S (vzdušná brzda proti přestřelení!)
                {1, 1, 1},   // W + A + Sprint
                {1, -1, 1},  // W + D + Sprint
                {0, 1, 0},   // A (jemná korekce vlevo)
                {0, -1, 0},  // D (jemná korekce vpravo)
                {-1, 1, 0},  // S + A (brzda + vlevo)
                {-1, -1, 0}  // S + D (brzda + vpravo)
        };

        AirControl bestCtrl = new AirControl(1, 0, true, aimYaw, false);
        double bestScore = -1e9;

        for (int[] act : actions) {
            int fwd = act[0];
            int str = act[1];
            boolean spr = act[2] == 1;

            PhysicsEngine.TickInput firstStep = new PhysicsEngine.TickInput(fwd, str, false, spr, false, aimYaw);
            PhysicsEngine.SimState s = PhysicsEngine.stepTick(level, player, current, firstStep);

            // Krátký rollout do dopadu (max 18 ticků)
            boolean landedOnTarget = false;
            double minDistSq = Double.MAX_VALUE;
            double landSpeed = s.horizontalSpeed();
            boolean hitWall = s.hitWall();

            for (int t = 1; t <= 18; t++) {
                double dSq = (s.x() - targetCenter.x) * (s.x() - targetCenter.x)
                        + (s.z() - targetCenter.z) * (s.z() - targetCenter.z);
                if (dSq < minDistSq) minDistSq = dSq;

                if (s.onGround() || s.landedThisTick()) {
                    landedOnTarget = PhysicsEngine.isStandingOnBlock(level, player, s.x(), s.y(), s.z(), targetBlock);
                    landSpeed = s.horizontalSpeed();
                    break;
                }
                if (s.y() < targetCenter.y - 4.0) {
                    break;
                }

                // Pokračuj stejným směrem (u brzdy pak coast)
                float followYaw = PhysicsEngine.yawTo(s.x(), s.z(), targetCenter.x, targetCenter.z);
                int contFwd = (fwd < 0 && t > 2) ? 0 : fwd;
                int contStr = (t > 2) ? 0 : str;
                s = PhysicsEngine.stepTick(level, player, s,
                        new PhysicsEngine.TickInput(contFwd, contStr, false, spr && contFwd > 0, false, followYaw));
                if (s.hitWall()) hitWall = true;
            }

            double finalDist = Math.hypot(s.x() - targetCenter.x, s.z() - targetCenter.z);
            double score;
            if (landedOnTarget) {
                // Obrovský bonus za reálný dopad na cílový blok + preferuj střed a klidný dopad na 1x1 pilíř
                score = 1000.0 - finalDist * 45.0;
                if (isolatedPillar) {
                    score -= landSpeed * 28.0;
                }
            } else {
                // Jinak minimalizuj vzdálenost k cíli a vyhýbej se nárazu do stěny
                double yPenalty = Math.abs(s.y() - targetCenter.y) * 8.0;
                score = -finalDist * 25.0 - Math.sqrt(minDistSq) * 10.0 - yPenalty - (hitWall ? 35.0 : 0.0);
            }

            if (score > bestScore) {
                bestScore = score;
                bestCtrl = new AirControl(fwd, str, spr, aimYaw, landedOnTarget);
            }
        }

        return bestCtrl;
    }

    /**
     * Najde nejlepší bod na okraji aktuální platformy nejblíže k cílovému bloku.
     */
    public static Vec3 findBestEdgeOnPlatform(
            ClientLevel level,
            LocalPlayer player,
            Vec3 anchorBlockCenter,
            Vec3 targetCenter
    ) {
        float yaw = PhysicsEngine.yawTo(anchorBlockCenter, targetCenter);
        double rad = Math.toRadians(yaw);
        double dirX = -Math.sin(rad);
        double dirZ = Math.cos(rad);

        double bestStep = 0.0;
        for (double step = 0.06; step <= 1.20; step += 0.06) {
            double nx = anchorBlockCenter.x + dirX * step;
            double nz = anchorBlockCenter.z + dirZ * step;
            if (!PhysicsEngine.hasSpaceAt(level, player, nx, anchorBlockCenter.y + 0.05, nz)) {
                break;
            }
            if (PhysicsEngine.isSupportedAt(level, player, nx, anchorBlockCenter.y, nz)) {
                bestStep = step;
            } else {
                break;
            }
        }
        return new Vec3(
                anchorBlockCenter.x + dirX * bestStep,
                anchorBlockCenter.y,
                anchorBlockCenter.z + dirZ * bestStep
        );
    }
}
