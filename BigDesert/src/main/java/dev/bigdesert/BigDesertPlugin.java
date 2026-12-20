package dev.bigdesert;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.LimitedRegion;
import org.bukkit.generator.WorldInfo;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.noise.SimplexOctaveGenerator;

import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

public class BigDesertPlugin extends JavaPlugin implements Listener {

    private String worldName;
    private int minX, maxX, minZ, maxZ, centerX, centerZ;
    private int hungerAmp;
    private boolean hungerEnabled;
    private int baseHeight, duneAmp;
    private SimplexOctaveGenerator bigNoise, smallNoise;
    private BukkitTask jobTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        registerPermission("bigdesert.admin", PermissionDefault.OP);
        registerPermission("bigdesert.tp", PermissionDefault.TRUE);
        registerPermission("bigdesert.immune", PermissionDefault.FALSE);

        worldName = getConfig().getString("world", "world");
        centerX = getConfig().getInt("center-x", -100000);
        centerZ = getConfig().getInt("center-z", -100000);
        int half = getConfig().getInt("size", 1000) / 2;
        minX = centerX - half; maxX = centerX + half;
        minZ = centerZ - half; maxZ = centerZ + half;
        hungerAmp = getConfig().getInt("hunger-amplifier", 1);
        hungerEnabled = getConfig().getBoolean("hunger-enabled", true);
        baseHeight = getConfig().getInt("base-height", 66);
        duneAmp = getConfig().getInt("dune-amplitude", 16);

        registerCommands();

        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            getLogger().severe("World '" + worldName + "' not found. Check config.yml");
            return;
        }

        long seed = world.getSeed();
        bigNoise = new SimplexOctaveGenerator(seed ^ 0xD35E27L, 4);
        bigNoise.setScale(1.0 / 160.0);
        smallNoise = new SimplexOctaveGenerator(seed ^ 0x51DEL, 3);
        smallNoise.setScale(1.0 / 35.0);

        world.getPopulators().add(new DesertPopulator());
        Bukkit.getPluginManager().registerEvents(this, this);

        long period = Math.max(5, getConfig().getInt("hunger-check-ticks", 20));
        Bukkit.getScheduler().runTaskTimer(this, this::hungerTick, period, period);

        getLogger().info("Desert region X " + minX + ".." + maxX + " Z " + minZ + ".." + maxZ);
    }

    private void registerPermission(String node, PermissionDefault def) {
        if (Bukkit.getPluginManager().getPermission(node) == null) {
            Bukkit.getPluginManager().addPermission(new Permission(node, def));
        }
    }

    // ------------------------------------------------------------- terrain math

    /** Surface height of the desert at a given column. */
    private int surfaceHeight(int x, int z) {
        double n1 = bigNoise.noise(x, z, 2.0, 0.5, true);
        double n2 = smallNoise.noise(x, z, 2.0, 0.5, true);
        double ridge = 1.0 - Math.abs(n1);
        int h = (int) Math.round(baseHeight - duneAmp * 0.5 + ridge * duneAmp + n2 * 3);
        return Math.max(h, 50);
    }

    private boolean inRegion(double x, double z) {
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    private boolean chunkTouchesRegion(int cx, int cz) {
        int bx = cx << 4, bz = cz << 4;
        return !(bx + 15 < minX || bx > maxX || bz + 15 < minZ || bz > maxZ);
    }

    // ------------------------------------------------------------------ cleanup

    /** Removes everything above the dune surface except cacti and dead bushes (leaves, logs, leaf litter, water...). */
    private int cleanChunk(Chunk chunk) {
        if (!chunk.getWorld().getName().equals(worldName)) return 0;
        if (!chunkTouchesRegion(chunk.getX(), chunk.getZ())) return 0;

        int bx = chunk.getX() << 4, bz = chunk.getZ() << 4;
        ChunkSnapshot snap = chunk.getChunkSnapshot(true, false, false);
        int removed = 0;
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                int x = bx + dx, z = bz + dz;
                if (!inRegion(x, z)) continue;
                int h = surfaceHeight(x, z);
                int top = snap.getHighestBlockYAt(dx, dz);
                for (int y = top; y > h; y--) {
                    Material m = snap.getBlockType(dx, y, dz);
                    if (m.isAir() || m == Material.CACTUS || m == Material.DEAD_BUSH) continue;
                    chunk.getBlock(dx, y, dz).setType(Material.AIR, false);
                    removed++;
                }
            }
        }
        return removed;
    }

    /** Newly generated desert chunks get cleaned, then cleaned again a few seconds later
     *  (neighbouring chunks can drop leaves/trees into them after they load). */
    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        if (!e.isNewChunk()) return;
        Chunk chunk = e.getChunk();
        if (!chunk.getWorld().getName().equals(worldName)) return;
        if (!chunkTouchesRegion(chunk.getX(), chunk.getZ())) return;
        cleanChunk(chunk);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (chunk.isLoaded()) cleanChunk(chunk);
        }, 100L);
    }

    // ------------------------------------------------------------------- hunger

    private void hungerTick() {
        if (!hungerEnabled) return;
        World world = Bukkit.getWorld(worldName);
        if (world == null) return;
        for (Player p : world.getPlayers()) {
            if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) continue;
            if (p.hasPermission("bigdesert.immune")) continue;
            Location l = p.getLocation();
            if (inRegion(l.getX(), l.getZ())) {
                p.addPotionEffect(new PotionEffect(PotionEffectType.HUNGER, 100, hungerAmp, true, false, true));
            }
        }
    }

    private int setHunger(CommandSender s, boolean on) {
        hungerEnabled = on;
        getConfig().set("hunger-enabled", on);
        saveConfig();
        if (!on) {
            World world = Bukkit.getWorld(worldName);
            if (world != null) for (Player p : world.getPlayers()) p.removePotionEffect(PotionEffectType.HUNGER);
        }
        s.sendMessage(Component.text("Desert hunger is now " + (on ? "ON" : "OFF") + ".",
                on ? NamedTextColor.RED : NamedTextColor.GREEN));
        return Command.SINGLE_SUCCESS;
    }

    // ----------------------------------------------------------------- commands

    private void registerCommands() {
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands cmds = event.registrar();

            // /deserttp [random]
            cmds.register(
                    Commands.literal("deserttp")
                            .requires(src -> src.getSender().hasPermission("bigdesert.tp"))
                            .executes(ctx -> teleport(ctx, false))
                            .then(Commands.literal("random").executes(ctx -> teleport(ctx, true)))
                            .build(),
                    "Teleport to the big desert",
                    List.of("dtp", "gotodesert"));

            // /desert ...
            cmds.register(
                    Commands.literal("desert")
                            .requires(src -> src.getSender().hasPermission("bigdesert.admin"))
                            .executes(ctx -> info(ctx.getSource().getSender()))
                            .then(Commands.literal("info").executes(ctx -> info(ctx.getSource().getSender())))
                            .then(Commands.literal("tp").executes(ctx -> teleport(ctx, false)))
                            .then(Commands.literal("hunger")
                                    .then(Commands.literal("on").executes(ctx -> setHunger(ctx.getSource().getSender(), true)))
                                    .then(Commands.literal("off").executes(ctx -> setHunger(ctx.getSource().getSender(), false))))
                            .then(Commands.literal("clean").executes(ctx -> {
                                startCleanJob(ctx.getSource().getSender());
                                return Command.SINGLE_SUCCESS;
                            }))
                            .then(Commands.literal("pregen").executes(ctx -> {
                                startPregen(ctx.getSource().getSender());
                                return Command.SINGLE_SUCCESS;
                            }))
                            .then(Commands.literal("stop").executes(ctx -> {
                                if (jobTask != null) { jobTask.cancel(); jobTask = null; }
                                ctx.getSource().getSender().sendMessage(Component.text("Stopped."));
                                return Command.SINGLE_SUCCESS;
                            }))
                            .then(Commands.literal("setspawn").executes(ctx -> setSpawn(ctx.getSource().getSender())))
                            .build(),
                    "BigDesert admin commands");
        });
    }

    private int info(CommandSender s) {
        s.sendMessage(Component.text("Desert: X " + minX + ".." + maxX + ", Z " + minZ + ".." + maxZ
                + " | hunger " + (hungerEnabled ? "ON" : "OFF"), NamedTextColor.GOLD));
        s.sendMessage(Component.text("/deserttp | /desert hunger on|off | clean | pregen | stop | setspawn", NamedTextColor.GRAY));
        return Command.SINGLE_SUCCESS;
    }

    private int teleport(CommandContext<CommandSourceStack> ctx, boolean random) {
        CommandSender sender = ctx.getSource().getSender();
        if (!(ctx.getSource().getExecutor() instanceof Player p)) {
            sender.sendMessage(Component.text("Players only.", NamedTextColor.RED));
            return 0;
        }
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            sender.sendMessage(Component.text("Desert world not found.", NamedTextColor.RED));
            return 0;
        }
        teleportToDesert(p, world, random);
        return Command.SINGLE_SUCCESS;
    }

    private int findSurfaceY(World world, int x, int z) {
        int y = world.getHighestBlockYAt(x, z);
        while (y > world.getMinHeight() && world.getBlockAt(x, y, z).getType() != Material.SAND) y--;
        return y;
    }

    private void teleportToDesert(Player p, World world, boolean random) {
        int x = centerX, z = centerZ;
        if (random) {
            Random r = new Random();
            x = minX + r.nextInt(maxX - minX + 1);
            z = minZ + r.nextInt(maxZ - minZ + 1);
        }
        final int tx = x, tz = z;
        p.sendMessage(Component.text("Teleporting to the desert... (loading chunks)", NamedTextColor.YELLOW));
        world.getChunkAtAsync(tx >> 4, tz >> 4, true).thenAccept(chunk -> {
            int y = findSurfaceY(world, tx, tz);
            Location dest = new Location(world, tx + 0.5, y + 1, tz + 0.5, p.getLocation().getYaw(), 0f);
            p.teleportAsync(dest).thenAccept(ok -> p.sendMessage(ok
                    ? Component.text("Welcome to the desert (X " + tx + ", Z " + tz + ").", NamedTextColor.GOLD)
                    : Component.text("Teleport failed.", NamedTextColor.RED)));
        });
    }

    private int setSpawn(CommandSender s) {
        World world = Bukkit.getWorld(worldName);
        if (world == null) { s.sendMessage(Component.text("World not found.", NamedTextColor.RED)); return 0; }
        world.getChunkAtAsync(centerX >> 4, centerZ >> 4, true).thenAccept(chunk -> {
            int y = findSurfaceY(world, centerX, centerZ) + 1;
            world.setSpawnLocation(centerX, y, centerZ);
            s.sendMessage(Component.text("World spawn set to " + centerX + " " + y + " " + centerZ, NamedTextColor.GREEN));
        });
        return Command.SINGLE_SUCCESS;
    }

    // ------------------------------------------------------------ region jobs

    private void startPregen(CommandSender s) {
        runRegionJob(s, "Pregenerating", null, () -> {
            s.sendMessage(Component.text("Generation done. Cleaning up leaves and leftovers...", NamedTextColor.YELLOW));
            startCleanJob(s);
        });
    }

    private void startCleanJob(CommandSender s) {
        runRegionJob(s, "Cleaning", this::cleanChunk, () ->
                s.sendMessage(Component.text("Desert cleanup finished!", NamedTextColor.GREEN)));
    }

    private void runRegionJob(CommandSender s, String label, Consumer<Chunk> action, Runnable onFinish) {
        World world = Bukkit.getWorld(worldName);
        if (world == null) { s.sendMessage(Component.text("World not found.", NamedTextColor.RED)); return; }
        if (jobTask != null) { s.sendMessage(Component.text("A job is already running. Use /desert stop.")); return; }

        final int cMinX = minX >> 4, cMaxX = maxX >> 4, cMinZ = minZ >> 4, cMaxZ = maxZ >> 4;
        final int perTick = Math.max(1, getConfig().getInt("pregen-chunks-per-tick", 4));
        final long total = (long) (cMaxX - cMinX + 1) * (cMaxZ - cMinZ + 1);
        final int[] cur = {cMinX, cMinZ};
        final long[] done = {0};
        final int[] inFlight = {0};
        s.sendMessage(Component.text(label + " " + total + " chunks. Use /desert stop to cancel."));

        jobTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (int i = 0; i < perTick && inFlight[0] < 16; i++) {
                if (cur[0] > cMaxX) {
                    if (inFlight[0] == 0) {
                        jobTask.cancel(); jobTask = null;
                        onFinish.run();
                    }
                    return;
                }
                inFlight[0]++;
                world.getChunkAtAsync(cur[0], cur[1], true).thenAccept(ch -> {
                    inFlight[0]--;
                    try { if (action != null) action.accept(ch); }
                    catch (Exception ex) { getLogger().warning("Chunk job error: " + ex); }
                    if (++done[0] % 2000 == 0) getLogger().info(label + " " + done[0] + "/" + total);
                });
                if (++cur[1] > cMaxZ) { cur[1] = cMinZ; cur[0]++; }
            }
        }, 1L, 1L);
    }

    // ------------------------------------------------------------- generation

    /** Rewrites newly generated chunks inside the region into dune desert. */
    private class DesertPopulator extends BlockPopulator {
        @Override
        public void populate(WorldInfo info, Random random, int chunkX, int chunkZ, LimitedRegion region) {
            if (!chunkTouchesRegion(chunkX, chunkZ)) return;
            int bx = chunkX << 4, bz = chunkZ << 4;

            int minY = info.getMinHeight();
            int topClear = Math.min(info.getMaxHeight() - 1, 220);
            int floorY = Math.max(minY + 5, 40);

            for (int dx = 0; dx < 16; dx++) {
                for (int dz = 0; dz < 16; dz++) {
                    int x = bx + dx, z = bz + dz;
                    if (!inRegion(x, z)) continue;
                    int h = surfaceHeight(x, z);

                    for (int y = h + 1; y <= topClear; y++) {
                        if (region.getType(x, y, z) != Material.AIR) region.setType(x, y, z, Material.AIR);
                    }
                    for (int y = floorY; y <= h; y++) {
                        region.setType(x, y, z, (y > h - 5) ? Material.SAND : Material.SANDSTONE);
                    }

                    if (random.nextInt(900) == 0) {
                        int cactusH = 1 + random.nextInt(3);
                        for (int i = 1; i <= cactusH; i++) region.setType(x, h + i, z, Material.CACTUS);
                    } else if (random.nextInt(250) == 0) {
                        region.setType(x, h + 1, z, Material.DEAD_BUSH);
                    }
                }
            }

            for (int x = bx; x < bx + 16; x += 4)
                for (int z = bz; z < bz + 16; z += 4)
                    for (int y = minY; y < info.getMaxHeight(); y += 4)
                        if (inRegion(x, z)) region.setBiome(x, y, z, Biome.DESERT);
        }
    }

    @Override
    public void onDisable() {
        if (jobTask != null) jobTask.cancel();
    }
}
