package cz.autoparkour.parkour;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Mozek pro generovací (procedurální) parkour i klasické mapy:
 * - V reálném čase detekuje NOVĚ VYGENEROVANÉ bloky (s nulovými falešnými poplachy z pohybu hráče).
 * - Pamatuje si navštívené bloky, takže se AI nikdy neotočí a neskočí zpět.
 * - Sleduje směr postupu (flowYaw) a při teleportu / pádu automaticky resetuje paměť.
 */
public final class WorldTracker {

    private static final int SNAP_RADIUS_XZ = 6;
    private static final int SNAP_DOWN_Y = 4;
    private static final int SNAP_UP_Y = 4;
    private static final long NEW_BLOCK_TTL_TICKS = 140L;
    private static final long VISITED_TTL_TICKS = 360L;

    private long tickCounter = 0L;
    private Vec3 lastPlayerPos = null;
    private BlockPos lastScanCenter = null;

    private final Set<BlockPos> previousSolidBlocks = new HashSet<>();
    private final Map<BlockPos, Long> newlySpawnedBlocks = new HashMap<>();
    private final Map<BlockPos, Long> visitedBlocks = new HashMap<>();

    private float flowYaw = Float.NaN;
    private int successfulJumps = 0;
    private BlockPos lastStandingBlock = null;

    public void reset() {
        previousSolidBlocks.clear();
        newlySpawnedBlocks.clear();
        visitedBlocks.clear();
        lastScanCenter = null;
        lastPlayerPos = null;
        lastStandingBlock = null;
    }

    public void resetStreak() {
        successfulJumps = 0;
    }

    public int getSuccessfulJumps() {
        return successfulJumps;
    }

    public float getFlowYaw() {
        return flowYaw;
    }

    public boolean hasFlowYaw() {
        return !Float.isNaN(flowYaw);
    }

    public boolean isNewlySpawned(BlockPos pos) {
        Long ts = newlySpawnedBlocks.get(pos);
        return ts != null && (tickCounter - ts) <= NEW_BLOCK_TTL_TICKS;
    }

    public long getNewBlockAge(BlockPos pos) {
        Long ts = newlySpawnedBlocks.get(pos);
        return ts == null ? Long.MAX_VALUE : (tickCounter - ts);
    }

    public boolean isRecentlyVisited(BlockPos pos) {
        Long ts = visitedBlocks.get(pos);
        return ts != null && (tickCounter - ts) <= VISITED_TTL_TICKS;
    }

    public void markVisited(BlockPos pos) {
        visitedBlocks.put(pos.immutable(), tickCounter);
        newlySpawnedBlocks.remove(pos);
    }

    public void markVisitedSet(Set<BlockPos> blocks) {
        for (BlockPos p : blocks) {
            visitedBlocks.put(p.immutable(), tickCounter);
            newlySpawnedBlocks.remove(p);
        }
    }

    public void onJumpLanded(LocalPlayer player, BlockPos newBlock) {
        if (lastStandingBlock != null && !lastStandingBlock.equals(newBlock)) {
            double dx = newBlock.getX() - lastStandingBlock.getX();
            double dz = newBlock.getZ() - lastStandingBlock.getZ();
            if (Math.hypot(dx, dz) >= 1.2) {
                successfulJumps++;
                float jumpYaw = PhysicsEngine.yawTo(
                        lastStandingBlock.getX() + 0.5, lastStandingBlock.getZ() + 0.5,
                        newBlock.getX() + 0.5, newBlock.getZ() + 0.5
                );
                if (Float.isNaN(flowYaw)) {
                    flowYaw = jumpYaw;
                } else {
                    // Exponenciální vyhlazení směru postupu (rychle reaguje i na zatáčky)
                    float diff = PhysicsEngine.angleDelta(flowYaw, jumpYaw);
                    flowYaw = Mth.wrapDegrees(flowYaw + diff * 0.55f);
                }
            }
        }
        lastStandingBlock = newBlock.immutable();
        markVisited(newBlock);
    }

    public void update(ClientLevel level, LocalPlayer player) {
        tickCounter++;
        Vec3 pos = player.position();

        // Detekce teleportu / resetu parkouru (skok > 5 bloků za 1 tick)
        if (lastPlayerPos != null && pos.distanceToSqr(lastPlayerPos) > 25.0) {
            reset();
            successfulJumps = 0;
            flowYaw = player.getYRot();
        }
        lastPlayerPos = pos;

        if (Float.isNaN(flowYaw)) {
            flowYaw = player.getYRot();
        }

        // Zaznamenej blok pod nohama
        if (player.onGround()) {
            BlockPos under = findSupportingBlock(level, player);
            if (under != null) {
                if (lastStandingBlock == null) {
                    lastStandingBlock = under;
                }
                visitedBlocks.put(under, tickCounter);
                newlySpawnedBlocks.remove(under);
            }
        }

        // Pročisti expirované záznamy
        if ((tickCounter & 7) == 0) {
            pruneOldEntries(newlySpawnedBlocks, NEW_BLOCK_TTL_TICKS);
            pruneOldEntries(visitedBlocks, VISITED_TTL_TICKS);
        }

        // Sken okolí pro okamžitou detekci nově vygenerovaných bloků
        BlockPos scanCenter = BlockPos.containing(pos.x, pos.y, pos.z);
        Set<BlockPos> currentSolid = new HashSet<>(1024);

        int cx = scanCenter.getX();
        int cy = scanCenter.getY();
        int cz = scanCenter.getZ();

        for (int dx = -SNAP_RADIUS_XZ; dx <= SNAP_RADIUS_XZ; dx++) {
            for (int dz = -SNAP_RADIUS_XZ; dz <= SNAP_RADIUS_XZ; dz++) {
                for (int dy = -SNAP_DOWN_Y; dy <= SNAP_UP_Y; dy++) {
                    BlockPos p = new BlockPos(cx + dx, cy + dy, cz + dz);
                    if (!Double.isNaN(PhysicsEngine.getBlockTopY(level, p))) {
                        currentSolid.add(p);

                        // Skutečně NOVÝ blok = tato přesná souřadnice byla v minulém skenu UŽ uvnitř boxu
                        // a předtím tam byl vzduch! (Nulové falešné poplachy z pohybu hráče.)
                        if (lastScanCenter != null
                                && isInsideBox(p, lastScanCenter)
                                && !previousSolidBlocks.contains(p)) {
                            newlySpawnedBlocks.put(p, tickCounter);
                            // Pokud se nový blok vygeneroval na starém místě, odznač ho z visited
                            visitedBlocks.remove(p);
                        }
                    }
                }
            }
        }

        previousSolidBlocks.clear();
        previousSolidBlocks.addAll(currentSolid);
        lastScanCenter = scanCenter;
    }

    public BlockPos findSupportingBlock(ClientLevel level, LocalPlayer player) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double hw = player.getBbWidth() * 0.5 - 0.01;

        // Nejprve střed, pak 4 rohy hitboxu (řeší stání na hraně / přesah)
        double[][] probes = {
                {px, pz},
                {px - hw, pz - hw},
                {px + hw, pz - hw},
                {px - hw, pz + hw},
                {px + hw, pz + hw}
        };

        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;

        for (double[] pr : probes) {
            BlockPos bp = BlockPos.containing(pr[0], py - 0.06, pr[1]);
            double topY = PhysicsEngine.getBlockTopY(level, bp);
            if (!Double.isNaN(topY) && Math.abs(topY - py) <= 0.25) {
                double d = Math.hypot((bp.getX() + 0.5) - px, (bp.getZ() + 0.5) - pz);
                if (d < bestDist) {
                    bestDist = d;
                    best = bp.immutable();
                }
            }
        }
        return best;
    }

    private boolean isInsideBox(BlockPos p, BlockPos center) {
        return Math.abs(p.getX() - center.getX()) <= SNAP_RADIUS_XZ
                && Math.abs(p.getZ() - center.getZ()) <= SNAP_RADIUS_XZ
                && (p.getY() - center.getY()) >= -SNAP_DOWN_Y
                && (p.getY() - center.getY()) <= SNAP_UP_Y;
    }

    private void pruneOldEntries(Map<BlockPos, Long> map, long ttl) {
        Iterator<Map.Entry<BlockPos, Long>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            if ((tickCounter - it.next().getValue()) > ttl) {
                it.remove();
            }
        }
    }
}
