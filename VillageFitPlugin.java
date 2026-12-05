package dev.villagefit;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.ChunkSnapshot;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * VillageFit: depois de /place (vanilla) ou //paste, //schem paste, //structure (WorldEdit),
 * adapta a estrutura ao terreno (fundacao, limpeza de terreno/arvores dentro da construcao).
 */
public final class VillageFitPlugin extends JavaPlugin implements Listener {

    private boolean active;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        active = getConfig().getBoolean("enabled", true);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("VillageFit ativo. Hooks: /place e comandos WorldEdit configurados.");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("villagefit.admin")) {
            sender.sendMessage(ChatColor.RED + "Sem permissao.");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            active = getConfig().getBoolean("enabled", true);
            sender.sendMessage(ChatColor.GREEN + "VillageFit: config recarregada.");
        } else if (args.length == 1 && args[0].equalsIgnoreCase("toggle")) {
            active = !active;
            sender.sendMessage(ChatColor.YELLOW + "VillageFit " + (active ? "ligado" : "desligado") + ".");
        } else {
            sender.sendMessage(ChatColor.GRAY + "Uso: /villagefit <reload|toggle>");
        }
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent e) {
        handle(e.getPlayer(), e.getMessage());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onServerCommand(ServerCommandEvent e) {
        handle(e.getSender(), "/" + e.getCommand());
    }

    private void handle(CommandSender sender, String raw) {
        if (!active) return;
        String s = raw.trim();
        int slashes = 0;
        while (slashes < s.length() && s.charAt(slashes) == '/') slashes++;
        String[] t = s.substring(slashes).split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) return;

        String head = t[0].toLowerCase(Locale.ROOT);
        boolean prefixedWe = false;
        if (head.startsWith("minecraft:")) head = head.substring("minecraft:".length());
        for (String p : new String[]{"worldedit:", "fastasyncworldedit:", "fawe:"}) {
            if (head.startsWith(p)) {
                head = head.substring(p.length());
                prefixedWe = true;
            }
        }

        if (head.equals("place") && slashes <= 1 && !prefixedWe) {
            handlePlace(sender, t);
        } else if ((slashes >= 2 || prefixedWe) && sender instanceof Player p) {
            handleWorldEdit(p, head, t);
        }
    }

    // ---------- /place ----------
    private void handlePlace(CommandSender sender, String[] t) {
        if (!getConfig().getBoolean("place.enabled", true) || t.length < 2) return;
        String mode = t[1].toLowerCase(Locale.ROOT);
        if (!getConfig().getStringList("place.modes").contains(mode)) return;
        int idx = mode.equals("jigsaw") ? 5 : 3;

        Location base = baseOf(sender);
        Double x = null, y = null, z = null;
        if (t.length >= idx + 3) {
            x = coord(t[idx], base == null ? null : base.getX());
            y = coord(t[idx + 1], base == null ? null : base.getY());
            z = coord(t[idx + 2], base == null ? null : base.getZ());
        }
        World world = base != null ? base.getWorld() : Bukkit.getWorlds().get(0);
        if (x == null || y == null || z == null) {
            if (base == null) return;
            x = base.getX();
            y = base.getY();
            z = base.getZ();
        }
        schedule(world, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z),
                getConfig().getInt("place.radius", 96),
                getConfig().getInt("place.delay-ticks", 2),
                getConfig().getInt("place.retries", 0), sender);
    }

    // ---------- WorldEdit ----------
    private void handleWorldEdit(Player p, String head, String[] t) {
        if (!getConfig().getBoolean("worldedit.enabled", true)) return;
        String two = head + (t.length > 1 ? " " + t[1].toLowerCase(Locale.ROOT) : "");
        List<String> cmds = getConfig().getStringList("worldedit.commands");
        boolean match = false;
        for (String c : cmds) {
            if (c.equalsIgnoreCase(head) || c.equalsIgnoreCase(two)) {
                match = true;
                break;
            }
        }
        if (!match) return;
        Location l = p.getLocation();
        schedule(l.getWorld(), l.getBlockX(), l.getBlockY(), l.getBlockZ(),
                getConfig().getInt("worldedit.radius", 64),
                getConfig().getInt("worldedit.delay-ticks", 20),
                getConfig().getInt("worldedit.retries", 10), p);
    }

    private Location baseOf(CommandSender s) {
        if (s instanceof Player p) return p.getLocation();
        if (s instanceof BlockCommandSender b) return b.getBlock().getLocation();
        return null;
    }

    private Double coord(String tok, Double base) {
        try {
            if (tok.startsWith("^")) return null;
            if (tok.startsWith("~")) {
                if (base == null) return null;
                return base + (tok.length() == 1 ? 0 : Double.parseDouble(tok.substring(1)));
            }
            return Double.parseDouble(tok);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    // ---------- job ----------
    private void schedule(World world, int cx, int cy, int cz, int radius, int delay, int retries, CommandSender who) {
        Fitter fitter = new Fitter(this, world, cx, cy, cz, radius);
        Map<Long, ChunkSnapshot> before = fitter.snapshotChunks();
        new BukkitRunnable() {
            @Override
            public void run() {
                finishOrRetry(fitter.compute(before), who, fitter, before, retries);
            }
        }.runTaskLater(this, Math.max(1, delay));
    }

    private void finishOrRetry(Fitter.Plan plan, CommandSender who, Fitter fitter, Map<Long, ChunkSnapshot> before, int left) {
        if (plan.columns() > 0) {
            apply(plan, who);
        } else if (left > 0) {
            final int next = left - 1;
            new BukkitRunnable() {
                @Override
                public void run() {
                    finishOrRetry(fitter.compute(before), who, fitter, before, next);
                }
            }.runTaskLater(this, 20L);
        }
    }

    private void apply(Fitter.Plan plan, CommandSender who) {
        final int perTick = Math.max(500, getConfig().getInt("blocks-per-tick", 20000));
        final List<Fitter.Op> ops = plan.ops();
        final World world = plan.world();
        new BukkitRunnable() {
            int i = 0;

            @Override
            public void run() {
                int end = Math.min(ops.size(), i + perTick);
                for (; i < end; i++) {
                    Fitter.Op op = ops.get(i);
                    if (op.state() != null) {
                        op.state().update(true, false);
                    } else if (op.data() != null) {
                        world.getBlockAt(op.x(), op.y(), op.z()).setBlockData(op.data(), false);
                    } else {
                        world.getBlockAt(op.x(), op.y(), op.z()).setType(op.mat(), false);
                    }
                }
                if (i >= ops.size()) {
                    cancel();
                    // leva villagers/golems junto com a casa
                    for (Fitter.Move mv : plan.moves()) {
                        for (org.bukkit.entity.Entity en : world.getNearbyEntities(mv.box(), x -> !(x instanceof Player))) {
                            Location l = en.getLocation();
                            l.setY(l.getY() + mv.dy());
                            en.teleport(l);
                            en.setFallDistance(0f);
                        }
                    }
                    if (getConfig().getBoolean("notify", true)) {
                        who.sendMessage(ChatColor.GREEN + "[VillageFit] Adaptado ao terreno: "
                                + plan.moved() + " construcoes ajustadas ao chao, +" + plan.filled()
                                + " blocos de fundacao, -" + plan.cleared() + " blocos removidos.");
                    }
                }
            }
        }.runTaskTimer(this, 0L, 1L);
    }
}
