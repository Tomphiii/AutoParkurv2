package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;

/**
 * 3D PlatformGraph & Target Finder:
 * - Zmapuje souvislou platformu, na které hráč stojí (flood-fill), takže umí dojít na její okraj
 *   a neskáče zbytečně po rovné podlaze.
 * - Skenuje 360° kolem hráče (nutné pro generovací parkour i ostré zatáčky).
 * - Prioritizuje nově vygenerované bloky z WorldTrackeru a ignoruje již navštívené bloky.
 * - Každého top kandidáta reálně ověří přes TrajectoryPlanner (fyzikální simulace).
 */
public final class LandingScanner {

    public record JumpTarget(
            BlockPos blockPos,
            Vec3 landingCenter,
            BlockPos takeoffBlock,
            Vec3 takeoffEdge,
            double centerDistance,
            double estimatedGap,
            double deltaY,
            float yawToTarget,
            boolean isHardJump,
            boolean isolatedPillar,
            boolean newlySpawned,
            TrajectoryPlanner.JumpPlan plan,
            double score
    ) {
        public String shortLabel() {
            String gapStr = String.format("%.1fb", Math.max(0.0, estimatedGap));
            if (Math.abs(deltaY) >= 0.25) {
                String sign = deltaY > 0 ? "+" : "";
                return gapStr + " " + sign + String.format("%.1fy", deltaY);
            }
            return gapStr;
        }
    }

    private record RawCandidate(
            BlockPos blockPos,
            Vec3 landingCenter,
            BlockPos takeoffBlock,
            Vec3 takeoffEdge,
            double centerDist,
            double estimatedGap,
            double deltaY,
            float yawToTarget,
            boolean newlySpawned,
            boolean isolatedPillar,
            double preScore
    ) {}

    private LandingScanner() {}

    public static Optional<JumpTarget> findBestTarget(
            ClientLevel level,
            LocalPlayer player,
            ParkourConfig config,
            WorldTracker tracker
    ) {
        Vec3 playerPos = player.position();
        BlockPos startBlock = tracker.findSupportingBlock(level, player);
        if (startBlock == null) {
            startBlock = BlockPos.containing(playerPos.x, playerPos.y - 0.1, playerPos.z);
        }

        // 1. Zmapuj souvislou aktuální platformu (max 36 bloků v dosahu 4 bloků od hráče)
        Set<BlockPos> currentPlatform = floodFillCurrentPlatform(level, player, startBlock, playerPos.y);

        int px = Mth.floor(playerPos.x);
        int py = Mth.floor(playerPos.y - 0.05);
        int pz = Mth.floor(playerPos.z);

        int radius = Mth.ceil(config.scanRadius);
        int maxUp = 1;
        MobEffectInstance jumpBoost = player.getEffect(MobEffects.JUMP_BOOST);
        if (jumpBoost != null) {
            maxUp += (jumpBoost.getAmplifier() + 1);
        }

        float referenceYaw = tracker.hasFlowYaw() ? tracker.getFlowYaw() : player.getYRot();
        float playerYaw = player.getYRot();

        List<RawCandidate> candidates = new ArrayList<>(32);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                double horizFromPlayer = Math.hypot(dx, dz);
                if (horizFromPlayer < 0.9 || horizFromPlayer > config.scanRadius + 0.5) {
                    continue;
                }

                for (int dy = maxUp; dy >= -5; dy--) {
                    BlockPos candidate = new BlockPos(px + dx, py + dy, pz + dz);

                    // Přeskoč bloky, které jsou součástí stejné ploché platformy pod námi
                    if (currentPlatform.contains(candidate)) {
                        continue;
                    }

                    // 1. Pevný povrch bloku
                    Vec3 targetCenter = PhysicsEngine.getBlockLandingCenter(level, candidate);
                    if (targetCenter == null) {
                        continue;
                    }

                    double deltaY = targetCenter.y - playerPos.y;
                    double maxReachY = 1.24 + (jumpBoost != null ? 0.65 * (jumpBoost.getAmplifier() + 1) : 0.0);
                    if (deltaY > maxReachY || deltaY < -5.5) {
                        continue;
                    }

                    // 2. Ochrana před nebezpečnými bloky
                    if (config.avoidHazards && (PhysicsEngine.isHazardousBlock(level, candidate)
                            || PhysicsEngine.isHazardousBlock(level, candidate.above()))) {
                        continue;
                    }

                    // 3. Ověř prostor pro postavu nad cílovým blokem
                    double hw = player.getBbWidth() * 0.5 - 0.02;
                    AABB standBox = new AABB(
                            targetCenter.x - hw, targetCenter.y + 0.02, targetCenter.z - hw,
                            targetCenter.x + hw, targetCenter.y + player.getBbHeight(), targetCenter.z + hw
                    );
                    if (!level.noCollision(player, standBox)) {
                        continue;
                    }

                    // 4. Najdi nejlepší odrazový blok na naší aktuální platformě směrem k tomuto cíli
                    BlockPos takeoffBlock = findClosestPlatformBlock(currentPlatform, targetCenter, startBlock);
                    Vec3 takeoffBlockCenter = PhysicsEngine.getBlockLandingCenter(level, takeoffBlock);
                    if (takeoffBlockCenter == null) {
                        takeoffBlockCenter = new Vec3(takeoffBlock.getX() + 0.5, playerPos.y, takeoffBlock.getZ() + 0.5);
                    }

                    double distFromTakeoff = Math.hypot(
                            targetCenter.x - takeoffBlockCenter.x,
                            targetCenter.z - takeoffBlockCenter.z
                    );

                    // Příliš daleko i od hrany aktuální platformy -> fyzicky nedosažitelné
                    double maxHorizReach = deltaY >= 0.5 ? 4.85 : (deltaY <= -1.0 ? 6.2 : 5.45);
                    if (distFromTakeoff > maxHorizReach) {
                        continue;
                    }

                    // Musí být oddělený mezerou NEBO výškovým rozdílem (jinak by byl v currentPlatform)
                    boolean hasGap = hasAirGapBetween(level, takeoffBlockCenter, targetCenter);
                    if (!hasGap && Math.abs(deltaY) < 0.35) {
                        continue;
                    }

                    boolean newlySpawned = tracker.isNewlySpawned(candidate);
                    boolean visited = tracker.isRecentlyVisited(candidate);

                    // Pokud nejsme v omnidirectional módu a blok není nově vygenerovaný, respektuj výhled
                    float yawToTarget = PhysicsEngine.yawTo(takeoffBlockCenter, targetCenter);
                    float yawDiffLook = Math.abs(PhysicsEngine.angleDelta(playerYaw, yawToTarget));
                    float yawDiffFlow = Math.abs(PhysicsEngine.angleDelta(referenceYaw, yawToTarget));

                    if (!config.omnidirectionalScan && !newlySpawned && yawDiffLook > 75.0f) {
                        continue;
                    }

                    // Ignoruj bloky, ze kterých jsme právě přiskákali (pokud neexistuje nově vygenerovaný)
                    if (visited && !newlySpawned) {
                        continue;
                    }

                    Vec3 takeoffEdge = TrajectoryPlanner.findBestEdgeOnPlatform(level, player, takeoffBlockCenter, targetCenter);
                    double estimatedGap = Math.max(0.0, distFromTakeoff - 1.0);
                    boolean isolated = isIsolatedPlatform(level, candidate);

                    // Předběžné skórování (řadí kandidáty pro detailní fyzikální simulaci)
                    double preScore = 100.0;
                    if (newlySpawned) {
                        // Obrovská priorita pro čerstvě vygenerovaný blok v procedurálním parkouru!
                        long age = tracker.getNewBlockAge(candidate);
                        preScore += 320.0 - Math.min(80.0, age * 0.5);
                    }
                    // Preferuj směr postupu (flow) a pohled hráče
                    preScore -= yawDiffFlow * 0.65;
                    preScore -= yawDiffLook * 0.45;
                    // Preferuj rozumnou parkour vzdálenost (2 až 4.5 bloku) a skoky nahoru/rovně nad pádem dolů
                    preScore -= Math.abs(distFromTakeoff - 3.0) * 5.0;
                    if (deltaY >= 0.4) preScore += 18.0;
                    if (deltaY < -1.5) preScore -= Math.abs(deltaY) * 14.0;
                    // Preferuj, když je odrazový blok blízko hráče
                    double walkDist = Math.hypot(takeoffBlockCenter.x - playerPos.x, takeoffBlockCenter.z - playerPos.z);
                    preScore -= walkDist * 6.0;
                    // Malý bonus za typický parkourový pilíř (ne obří podlaha dole)
                    if (isolated) preScore += 14.0;

                    candidates.add(new RawCandidate(
                            candidate, targetCenter, takeoffBlock, takeoffEdge,
                            distFromTakeoff, estimatedGap, deltaY, yawToTarget,
                            newlySpawned, isolated, preScore
                    ));
                }
            }
        }

        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        // Seřaď kandidáty podle předběžného skóre a detailně nasimuluj top 10
        candidates.sort(Comparator.comparingDouble(RawCandidate::preScore).reversed());

        int limit = Math.min(10, candidates.size());
        JumpTarget bestVerified = null;

        for (int i = 0; i < limit; i++) {
            RawCandidate c = candidates.get(i);
            TrajectoryPlanner.JumpPlan plan = TrajectoryPlanner.planJump(
                    level, player, c.blockPos, c.landingCenter, c.takeoffEdge,
                    config.neoJumps, config.runwayOptimizer
            );
            if (plan == null || !plan.verified()) {
                continue;
            }

            boolean isHard = (c.deltaY >= 0.45 && c.estimatedGap >= 2.15)
                    || c.estimatedGap >= 3.05
                    || plan.strategy() == TrajectoryPlanner.Strategy.RUNWAY_SPRINT
                    || plan.neoSide() != 0;

            double finalScore = c.preScore - plan.predictedMargin() * 30.0;
            if (plan.neoSide() != 0) {
                finalScore -= 12.0; // Přímý skok má přednost před neo, pokud oba existují
            }

            JumpTarget jt = new JumpTarget(
                    c.blockPos, c.landingCenter, c.takeoffBlock, c.takeoffEdge,
                    c.centerDist, c.estimatedGap, c.deltaY, c.yawToTarget,
                    isHard, c.isolatedPillar, c.newlySpawned, plan, finalScore
            );

            if (bestVerified == null || jt.score() > bestVerified.score()) {
                bestVerified = jt;
            }

            // Pokud jsme našli ověřený nově vygenerovaný blok s čistým skokem, ber ho hned!
            if (c.newlySpawned && plan.predictedMargin() < 0.45) {
                return Optional.of(jt);
            }
        }

        return Optional.ofNullable(bestVerified);
    }

    /**
     * Zmapuje souvislou pochůznou platformu pod hráčem (stejná výška ±0.45 bloku).
     */
    private static Set<BlockPos> floodFillCurrentPlatform(
            ClientLevel level,
            LocalPlayer player,
            BlockPos startBlock,
            double playerY
    ) {
        Set<BlockPos> result = new HashSet<>();
        Queue<BlockPos> queue = new ArrayDeque<>();
        result.add(startBlock.immutable());
        queue.add(startBlock.immutable());

        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

        while (!queue.isEmpty() && result.size() < 40) {
            BlockPos cur = queue.poll();
            for (int[] d : dirs) {
                BlockPos next = cur.offset(d[0], 0, d[1]);
                if (result.contains(next)) continue;
                if (Math.abs(next.getX() - startBlock.getX()) > 4 || Math.abs(next.getZ() - startBlock.getZ()) > 4) {
                    continue;
                }
                Vec3 center = PhysicsEngine.getBlockLandingCenter(level, next);
                if (center == null) continue;
                if (Math.abs(center.y - playerY) > 0.45) continue;
                if (!PhysicsEngine.hasSpaceAt(level, player, center.x, center.y + 0.02, center.z)) continue;

                result.add(next);
                queue.add(next);
            }
        }
        return result;
    }

    private static BlockPos findClosestPlatformBlock(Set<BlockPos> platform, Vec3 targetCenter, BlockPos fallback) {
        BlockPos best = fallback;
        double bestDistSq = Double.MAX_VALUE;
        for (BlockPos p : platform) {
            double dx = (p.getX() + 0.5) - targetCenter.x;
            double dz = (p.getZ() + 0.5) - targetCenter.z;
            double dSq = dx * dx + dz * dz;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = p;
            }
        }
        return best;
    }

    private static boolean hasAirGapBetween(ClientLevel level, Vec3 from, Vec3 to) {
        int steps = 7;
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            double sx = Mth.lerp(t, from.x, to.x);
            double sz = Mth.lerp(t, from.z, to.z);
            double sy = from.y - 0.15;
            BlockPos check = BlockPos.containing(sx, sy, sz);
            if (Double.isNaN(PhysicsEngine.getBlockTopY(level, check))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIsolatedPlatform(ClientLevel level, BlockPos pos) {
        int solidNeighbors = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (!Double.isNaN(PhysicsEngine.getBlockTopY(level, pos.offset(dx, 0, dz)))) {
                    solidNeighbors++;
                }
            }
        }
        return solidNeighbors <= 2;
    }
}
