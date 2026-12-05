package dev.villagefit;

import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.util.BoundingBox;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Compara o terreno antes/depois de uma colagem, separa as construcoes (blocos conectados),
 * DESCE/SOBE cada uma ate o chao e corrige o que sobrar (fundacao, terreno dentro da casa).
 */
final class Fitter {

    record Op(int x, int y, int z, Material mat, BlockData data, BlockState state) {
        static Op mat(int x, int y, int z, Material m) {
            return new Op(x, y, z, m, null, null);
        }
    }

    record Move(BoundingBox box, int dy) {}

    record Plan(World world, List<Op> ops, int columns, int filled, int cleared, int moved, List<Move> moves) {}

    private final VillageFitPlugin plugin;
    private final World world;
    private final int minX, maxX, minZ, maxZ, minY, maxY;

    Fitter(VillageFitPlugin plugin, World world, int cx, int cy, int cz, int radius) {
        this.plugin = plugin;
        this.world = world;
        var cfg = plugin.getConfig();
        this.minX = cx - radius;
        this.maxX = cx + radius;
        this.minZ = cz - radius;
        this.maxZ = cz + radius;
        this.minY = Math.max(world.getMinHeight(), cy - cfg.getInt("vertical-below", 48));
        this.maxY = Math.min(world.getMaxHeight() - 1, cy + cfg.getInt("vertical-above", 64));
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xffffffffL);
    }

    Map<Long, ChunkSnapshot> snapshotChunks() {
        Map<Long, ChunkSnapshot> map = new HashMap<>();
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                map.put(key(cx, cz), world.getChunkAt(cx, cz).getChunkSnapshot());
            }
        }
        return map;
    }

    Plan compute(Map<Long, ChunkSnapshot> before) {
        var cfg = plugin.getConfig();
        final int maxFill = cfg.getInt("max-fill-depth", 6);
        final int clearAbove = cfg.getInt("clear-above", 8);
        final boolean clearInterior = cfg.getBoolean("clear-interior", true);
        final boolean fillNoGround = cfg.getBoolean("fill-even-if-no-ground", false);
        final int maxBlocks = cfg.getInt("max-blocks", 400000);
        final boolean snap = cfg.getBoolean("snap.enabled", true);
        final int snapThreshold = cfg.getInt("snap.threshold", 2);
        final boolean allowUp = cfg.getBoolean("snap.allow-up", true);
        final int minSize = cfg.getInt("snap.min-size", 20);

        Map<Long, ChunkSnapshot> after = new HashMap<>();
        for (Long k : before.keySet()) {
            after.put(k, world.getChunkAt((int) (k >> 32), (int) (long) k).getChunkSnapshot());
        }

        final int w = maxX - minX + 1;
        final int d = maxZ - minZ + 1;
        final int h = maxY - minY + 1;

        // 1) blocos da estrutura (mudaram e nao sao terreno/planta/liquido)
        boolean[] st = new boolean[w * d * h];
        int total = 0;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                ChunkSnapshot b = before.get(key(x >> 4, z >> 4));
                ChunkSnapshot a = after.get(key(x >> 4, z >> 4));
                int lx = x & 15, lz = z & 15;
                int baseIdx = ((x - minX) * d + (z - minZ)) * h;
                for (int y = minY; y <= maxY; y++) {
                    Material am = a.getBlockType(lx, y, lz);
                    if (am.isAir()) continue;
                    if (b.getBlockType(lx, y, lz) != am && isStructure(am)) {
                        st[baseIdx + (y - minY)] = true;
                        total++;
                    }
                }
            }
        }
        if (total == 0) return new Plan(world, new ArrayList<>(), 0, 0, 0, 0, new ArrayList<>());

        // 2) construcoes = componentes conectados (26 vizinhos)
        List<int[]> comps = new ArrayList<>();
        for (int i = 0; i < st.length; i++) {
            if (st[i]) comps.add(bfs(st, i, w, d, h));
        }

        int[] cmin = new int[w * d];
        int[] cmax = new int[w * d];
        Arrays.fill(cmin, Integer.MAX_VALUE);
        Arrays.fill(cmax, Integer.MIN_VALUE);

        List<Op> removals = new ArrayList<>();
        List<Op> placements = new ArrayList<>();
        List<Move> moves = new ArrayList<>();
        int moved = 0;

        for (int[] comp : comps) {
            int dy = 0;
            int base = Integer.MAX_VALUE, top = Integer.MIN_VALUE;
            Map<Integer, Integer> colMin = new HashMap<>();
            for (int c : comp) {
                int y = minY + c % h;
                int col = c / h;
                base = Math.min(base, y);
                top = Math.max(top, y);
                colMin.merge(col, y, Math::min);
            }

            if (snap && comp.length >= minSize) {
                // altura do chao sob a parte de baixo da construcao (mediana)
                List<Integer> surfaces = new ArrayList<>();
                for (Map.Entry<Integer, Integer> e : colMin.entrySet()) {
                    if (e.getValue() > base + 2) continue;
                    int col = e.getKey();
                    int sy = surfaceY(before, minX + col / d, minZ + col % d);
                    if (sy != Integer.MIN_VALUE) surfaces.add(sy);
                }
                if (!surfaces.isEmpty()) {
                    surfaces.sort(Integer::compare);
                    int ground = surfaces.get(surfaces.size() / 2);
                    int want = ground - base;
                    boolean ok = Math.abs(want) > snapThreshold && (want < 0 || allowUp)
                            && base + want >= world.getMinHeight() && top + want <= world.getMaxHeight() - 1;
                    if (ok) dy = want;
                }
            }

            if (dy != 0) {
                moved++;
                int mnx = Integer.MAX_VALUE, mxx = Integer.MIN_VALUE, mnz = Integer.MAX_VALUE, mxz = Integer.MIN_VALUE;
                for (int c : comp) {
                    int y = minY + c % h;
                    int col = c / h;
                    int x = minX + col / d, z = minZ + col % d;
                    mnx = Math.min(mnx, x);
                    mxx = Math.max(mxx, x);
                    mnz = Math.min(mnz, z);
                    mxz = Math.max(mxz, z);
                    Block bl = world.getBlockAt(x, y, z);
                    BlockState state = bl.getState(false);
                    if (state instanceof TileState) {
                        placements.add(new Op(x, y + dy, z, null, null, state.copy(new Location(world, x, y + dy, z))));
                    } else {
                        placements.add(new Op(x, y + dy, z, null, bl.getBlockData(), null));
                    }
                    removals.add(Op.mat(x, y, z, Material.AIR));
                }
                moves.add(new Move(new BoundingBox(mnx - 1, base, mnz - 1, mxx + 2, top + 3, mxz + 2), dy));
            }

            for (int c : comp) {
                int y = minY + c % h + dy;
                int col = c / h;
                if (y < cmin[col]) cmin[col] = y;
                if (y > cmax[col]) cmax[col] = y;
            }
        }

        // 3) fundacao / limpeza por coluna (com a posicao final de cada construcao)
        List<Op> natural = new ArrayList<>();
        int columns = 0, filled = 0, cleared = 0;
        for (int x = minX; x <= maxX && natural.size() < maxBlocks; x++) {
            for (int z = minZ; z <= maxZ && natural.size() < maxBlocks; z++) {
                int i = (x - minX) * d + (z - minZ);
                if (cmin[i] == Integer.MAX_VALUE) continue;
                columns++;
                ChunkSnapshot b = before.get(key(x >> 4, z >> 4));
                ChunkSnapshot a = after.get(key(x >> 4, z >> 4));
                int lx = x & 15, lz = z & 15;
                int lo = cmin[i], hi = cmax[i];

                int top = lo - 1;
                int y = top;
                Material stop = null;
                while (y >= world.getMinHeight() && top - y < maxFill) {
                    Material m = a.getBlockType(lx, y, lz);
                    if (!passable(m)) {
                        stop = m;
                        break;
                    }
                    y--;
                }
                if (stop != null || fillNoGround) {
                    for (int fy = top; fy > y; fy--) {
                        int layer = top - fy;
                        natural.add(Op.mat(x, fy, z, layer < 4 ? body(stop) : deep(stop, fy)));
                        filled++;
                    }
                }

                if (clearInterior) {
                    for (int cy = lo + 1; cy < hi && cy <= maxY; cy++) {
                        Material am = a.getBlockType(lx, cy, lz);
                        if (am == b.getBlockType(lx, cy, lz) && removable(am)) {
                            natural.add(Op.mat(x, cy, z, Material.AIR));
                            cleared++;
                        }
                    }
                }
                if (clearAbove > 0 && hi - lo >= 2) {
                    int end = Math.min(hi + clearAbove, maxY);
                    for (int cy = hi + 1; cy <= end; cy++) {
                        Material am = a.getBlockType(lx, cy, lz);
                        if (am == b.getBlockType(lx, cy, lz) && removable(am)) {
                            natural.add(Op.mat(x, cy, z, Material.AIR));
                            cleared++;
                        }
                    }
                }
            }
        }

        // ordem: remove o original -> limpa/preenche terreno -> coloca construcao movida
        List<Op> ops = new ArrayList<>(removals.size() + natural.size() + placements.size());
        ops.addAll(removals);
        ops.addAll(natural);
        ops.addAll(placements);
        return new Plan(world, ops, columns, filled, cleared, moved, moves);
    }

    private int[] bfs(boolean[] st, int start, int w, int d, int h) {
        int[] q = new int[256];
        int n = 0;
        q[n++] = start;
        st[start] = false;
        for (int head = 0; head < n; head++) {
            int c = q[head];
            int y = c % h;
            int t = c / h;
            int z = t % d;
            int x = t / d;
            for (int dx = -1; dx <= 1; dx++) {
                int nx = x + dx;
                if (nx < 0 || nx >= w) continue;
                for (int dz = -1; dz <= 1; dz++) {
                    int nz = z + dz;
                    if (nz < 0 || nz >= d) continue;
                    for (int dy = -1; dy <= 1; dy++) {
                        int ny = y + dy;
                        if (ny < 0 || ny >= h) continue;
                        int ni = (nx * d + nz) * h + ny;
                        if (st[ni]) {
                            st[ni] = false;
                            if (n == q.length) q = Arrays.copyOf(q, n * 2);
                            q[n++] = ni;
                        }
                    }
                }
            }
        }
        return Arrays.copyOf(q, n);
    }

    /** Altura do bloco de chao (antes da colagem) naquela coluna. */
    private int surfaceY(Map<Long, ChunkSnapshot> before, int x, int z) {
        ChunkSnapshot b = before.get(key(x >> 4, z >> 4));
        if (b == null) return Integer.MIN_VALUE;
        int lx = x & 15, lz = z & 15;
        for (int y = maxY; y >= minY; y--) {
            Material m = b.getBlockType(lx, y, lz);
            if (isLiquid(m) || !passable(m)) return y;
        }
        return Integer.MIN_VALUE;
    }

    // ---------- classificacao de blocos ----------
    private static boolean isLiquid(Material m) {
        return m == Material.WATER || m == Material.LAVA || m == Material.BUBBLE_COLUMN;
    }

    private static boolean isTerrain(Material m) {
        return Tag.BASE_STONE_OVERWORLD.isTagged(m) || Tag.DIRT.isTagged(m) || Tag.SAND.isTagged(m)
                || m == Material.GRAVEL || m == Material.CLAY || m == Material.SNOW_BLOCK
                || m == Material.POWDER_SNOW || m == Material.DIRT_PATH || m == Material.FARMLAND
                || m == Material.MUD;
    }

    private static boolean isPlant(Material m) {
        if (Tag.FLOWERS.isTagged(m) || Tag.SAPLINGS.isTagged(m)) return true;
        return switch (m) {
            case SHORT_GRASS, TALL_GRASS, FERN, LARGE_FERN, DEAD_BUSH, SWEET_BERRY_BUSH, VINE, SNOW,
                 CACTUS, SUGAR_CANE, BAMBOO, SEAGRASS, TALL_SEAGRASS, KELP, KELP_PLANT -> true;
            default -> false;
        };
    }

    private static boolean isStructure(Material m) {
        return !m.isAir() && !isLiquid(m) && !isTerrain(m) && !isPlant(m);
    }

    private static boolean removable(Material m) {
        return isTerrain(m) || isPlant(m) || isLiquid(m)
                || Tag.LEAVES.isTagged(m) || Tag.LOGS.isTagged(m);
    }

    private static boolean passable(Material m) {
        return m.isAir() || isLiquid(m) || isPlant(m) || Tag.LEAVES.isTagged(m)
                || Tag.LOGS.isTagged(m) || !m.isSolid();
    }

    private static Material body(Material stop) {
        if (stop == null) return Material.DIRT;
        if (Tag.DIRT.isTagged(stop) || stop == Material.DIRT_PATH || stop == Material.FARMLAND
                || stop == Material.MUD || stop == Material.SNOW_BLOCK || stop == Material.POWDER_SNOW) {
            return Material.DIRT;
        }
        if (isTerrain(stop) || stop.name().contains("SANDSTONE") || Tag.TERRACOTTA.isTagged(stop)) return stop;
        return Material.DIRT;
    }

    private static Material deep(Material stop, int y) {
        if (stop == Material.SAND) return Material.SANDSTONE;
        if (stop == Material.RED_SAND) return Material.RED_SANDSTONE;
        Material b = body(stop);
        if (Tag.BASE_STONE_OVERWORLD.isTagged(b) || b == Material.SANDSTONE || b == Material.RED_SANDSTONE) return b;
        return y < 0 ? Material.DEEPSLATE : Material.STONE;
    }
}
