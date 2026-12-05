package dev.villagefit;

import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Compara o terreno antes/depois de uma colagem e calcula as correcoes. */
final class Fitter {

    record Op(int x, int y, int z, Material mat) {}

    record Plan(World world, List<Op> ops, int columns, int filled, int cleared) {}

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
        final int maxFill = cfg.getInt("max-fill-depth", 32);
        final int clearAbove = cfg.getInt("clear-above", 8);
        final boolean clearInterior = cfg.getBoolean("clear-interior", true);
        final boolean fillNoGround = cfg.getBoolean("fill-even-if-no-ground", false);
        final int maxBlocks = cfg.getInt("max-blocks", 400000);

        Map<Long, ChunkSnapshot> after = new HashMap<>();
        for (Long k : before.keySet()) {
            after.put(k, world.getChunkAt((int) (k >> 32), (int) (long) k).getChunkSnapshot());
        }

        final int d = maxZ - minZ + 1;
        final int w = maxX - minX + 1;
        int[] cmin = new int[w * d];
        int[] cmax = new int[w * d];
        java.util.Arrays.fill(cmin, Integer.MAX_VALUE);
        java.util.Arrays.fill(cmax, Integer.MIN_VALUE);

        int columns = 0;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                ChunkSnapshot b = before.get(key(x >> 4, z >> 4));
                ChunkSnapshot a = after.get(key(x >> 4, z >> 4));
                int lx = x & 15, lz = z & 15, i = (x - minX) * d + (z - minZ);
                for (int y = minY; y <= maxY; y++) {
                    Material am = a.getBlockType(lx, y, lz);
                    if (am.isAir()) continue;
                    Material bm = b.getBlockType(lx, y, lz);
                    if (bm != am && isStructure(am)) {
                        if (cmin[i] == Integer.MAX_VALUE) columns++;
                        if (y < cmin[i]) cmin[i] = y;
                        if (y > cmax[i]) cmax[i] = y;
                    }
                }
            }
        }

        List<Op> ops = new ArrayList<>();
        int filled = 0, cleared = 0;
        if (columns == 0) return new Plan(world, ops, 0, 0, 0);

        for (int x = minX; x <= maxX && ops.size() < maxBlocks; x++) {
            for (int z = minZ; z <= maxZ && ops.size() < maxBlocks; z++) {
                int i = (x - minX) * d + (z - minZ);
                if (cmin[i] == Integer.MAX_VALUE) continue;
                ChunkSnapshot b = before.get(key(x >> 4, z >> 4));
                ChunkSnapshot a = after.get(key(x >> 4, z >> 4));
                int lx = x & 15, lz = z & 15;
                int lo = cmin[i], hi = cmax[i];

                // 1) fundacao: preenche abaixo da construcao ate achar chao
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
                        ops.add(new Op(x, fy, z, layer < 4 ? body(stop) : deep(stop, fy)));
                        filled++;
                    }
                }

                // 2) terreno/arvores/agua dentro da construcao
                if (clearInterior) {
                    for (int cy = lo + 1; cy < hi; cy++) {
                        Material am = a.getBlockType(lx, cy, lz);
                        if (am == b.getBlockType(lx, cy, lz) && removable(am)) {
                            ops.add(new Op(x, cy, z, Material.AIR));
                            cleared++;
                        }
                    }
                }

                // 3) terreno/arvores por cima de predios (nao de caminhos)
                if (clearAbove > 0 && hi - lo >= 2) {
                    int end = Math.min(hi + clearAbove, maxY);
                    for (int cy = hi + 1; cy <= end; cy++) {
                        Material am = a.getBlockType(lx, cy, lz);
                        if (am == b.getBlockType(lx, cy, lz) && removable(am)) {
                            ops.add(new Op(x, cy, z, Material.AIR));
                            cleared++;
                        }
                    }
                }
            }
        }
        return new Plan(world, ops, columns, filled, cleared);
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

    /** Bloco que pertence a estrutura colada (nao eh terreno, planta nem liquido). */
    private static boolean isStructure(Material m) {
        return !m.isAir() && !isLiquid(m) && !isTerrain(m) && !isPlant(m);
    }

    /** Bloco natural que pode ser removido quando estiver dentro/acima da construcao. */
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
