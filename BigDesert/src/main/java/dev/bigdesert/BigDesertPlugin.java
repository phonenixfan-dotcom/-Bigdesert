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

public class BigDesertPlugin extends JavaPlugin {

    private String worldName;
    private int minX, maxX, minZ, maxZ, centerX, centerZ;
    private int hungerAmp;
    private BukkitTask pregenTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        registerPermission("bigdesert.admin", PermissionDefault.OP);
        registerPermission("bigdesert.tp", PermissionDefault.TRUE);
        registerPermission("bigdesert.immune", PermissionDefault.FALSE);

        worldName = getConfig().getString("world", "world");
        centerX = getConfig().getInt("center-x", 100000);
        centerZ = getConfig().getInt("center-z", 100000);
        int half = getConfig().getInt("size", 1000) / 2;
        minX = centerX - half; maxX = centerX + half;
        minZ = centerZ - half; maxZ = centerZ + half;
        hungerAmp = getConfig().getInt("hunger-amplifier", 1);

        registerCommands();

        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            getLogger().severe("World '" + worldName + "' not found. Check config.yml");
            return;
        }

        world.getPopulators().add(new DesertPopulator(
                world.getSeed(),
                getConfig().getInt("base-height", 66),
                getConfig().getInt("dune-amplitude", 16)));

        long period = Math.max(5, getConfig().getInt("hunger-check-ticks", 20));
        Bukkit.getScheduler().runTaskTimer(this, this::hungerTick, period, period);

        getLogger().info("Desert region X " + minX + ".." + maxX + " Z " + minZ + ".." + maxZ);
    }

    private void registerPermission(String node, PermissionDefault def) {
        if (Bukkit.getPluginManager().getPermission(node) == null) {
            Bukkit.getPluginManager().addPermission(new Permission(node, def));
        }
    }

    // ---------------------------------------------------------------- commands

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

            // /desert <tp|pregen|stop|info>
            cmds.register(
                    Commands.literal("desert")
                            .requires(src -> src.getSender().hasPermission("bigdesert.admin"))
                            .executes(ctx -> info(ctx.getSource().getSender()))
                            .then(Commands.literal("info").executes(ctx -> info(ctx.getSource().getSender())))
                            .then(Commands.literal("tp").executes(ctx -> teleport(ctx, false)))
                            .then(Commands.literal("pregen").executes(ctx -> {
                                startPregen(ctx.getSource().getSender());
                                return Command.SINGLE_SUCCESS;
                            }))
                            .then(Commands.literal("stop").executes(ctx -> {
                                if (pregenTask != null) { pregenTask.cancel(); pregenTask = null; }
                                ctx.getSource().getSender().sendMessage(Component.text("Pregen stopped."));
                                return Command.SINGLE_SUCCESS;
                            }))
                            .build(),
                    "BigDesert admin commands");
        });
    }

    private int info(CommandSender s) {
        s.sendMessage(Component.text("Desert: X " + minX + ".." + maxX + ", Z " + minZ + ".." + maxZ
                + " | /deserttp | /desert pregen | stop", NamedTextColor.GOLD));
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

    /** Loads the target chunk, finds the sand surface and teleports the player onto it. */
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
            int y = world.getHighestBlockYAt(tx, tz);
            while (y > world.getMinHeight() && world.getBlockAt(tx, y, tz).getType() != Material.SAND) y--;
            Location dest = new Location(world, tx + 0.5, y + 1, tz + 0.5, p.getLocation().getYaw(), 0f);
            p.teleportAsync(dest).thenAccept(ok -> p.sendMessage(ok
                    ? Component.text("Welcome to the desert (X " + tx + ", Z " + tz + "). Watch your hunger!", NamedTextColor.GOLD)
                    : Component.text("Teleport failed.", NamedTextColor.RED)));
        });
    }

    // ----------------------------------------------------------------- hunger

    private boolean inRegion(double x, double z) {
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    private void hungerTick() {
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

    // ------------------------------------------------------------- generation

    /** Rewrites newly generated chunks inside the region into dune desert. */
    private class DesertPopulator extends BlockPopulator {
        private final SimplexOctaveGenerator big, small;
        private final int base, amp;

        DesertPopulator(long seed, int base, int amp) {
            this.base = base;
            this.amp = amp;
            big = new SimplexOctaveGenerator(seed ^ 0xD35E27L, 4);
            big.setScale(1.0 / 160.0);
            small = new SimplexOctaveGenerator(seed ^ 0x51DEL, 3);
            small.setScale(1.0 / 35.0);
        }

        @Override
        public void populate(WorldInfo info, Random random, int chunkX, int chunkZ, LimitedRegion region) {
            int bx = chunkX << 4, bz = chunkZ << 4;
            if (bx + 15 < minX || bx > maxX || bz + 15 < minZ || bz > maxZ) return;

            int minY = info.getMinHeight();
            int topClear = Math.min(info.getMaxHeight() - 1, 220);
            int floorY = Math.max(minY + 5, 40);

            for (int dx = 0; dx < 16; dx++) {
                for (int dz = 0; dz < 16; dz++) {
                    int x = bx + dx, z = bz + dz;
                    if (x < minX || x > maxX || z < minZ || z > maxZ) continue;

                    // Dunes: big rolling ridges + small ripples
                    double n1 = big.noise(x, z, 2.0, 0.5, true);
                    double n2 = small.noise(x, z, 2.0, 0.5, true);
                    double ridge = 1.0 - Math.abs(n1);             // sharp dune crests
                    int h = (int) Math.round(base - amp * 0.5 + ridge * amp + n2 * 3);
                    h = Math.max(h, 50);

                    // Clear everything above the dune surface (trees, water, hills)
                    for (int y = h + 1; y <= topClear; y++) {
                        if (region.getType(x, y, z) != Material.AIR) {
                            region.setType(x, y, z, Material.AIR);
                        }
                    }
                    // Fill the column
                    for (int y = floorY; y <= h; y++) {
                        region.setType(x, y, z, (y > h - 5) ? Material.SAND : Material.SANDSTONE);
                    }

                    // Decoration
                    if (random.nextInt(900) == 0) {
                        int cactusH = 1 + random.nextInt(3);
                        for (int i = 1; i <= cactusH; i++) region.setType(x, h + i, z, Material.CACTUS);
                    } else if (random.nextInt(250) == 0) {
                        region.setType(x, h + 1, z, Material.DEAD_BUSH);
                    }
                }
            }

            // Biome -> desert (4x4x4 cells)
            for (int x = bx; x < bx + 16; x += 4)
                for (int z = bz; z < bz + 16; z += 4)
                    for (int y = minY; y < info.getMaxHeight(); y += 4)
                        if (x >= minX && x <= maxX && z >= minZ && z <= maxZ)
                            region.setBiome(x, y, z, Biome.DESERT);
        }
    }

    // ----------------------------------------------------------------- pregen

    private void startPregen(CommandSender s) {
        World world = Bukkit.getWorld(worldName);
        if (world == null) { s.sendMessage(Component.text("World not found.", NamedTextColor.RED)); return; }
        if (pregenTask != null) { s.sendMessage(Component.text("Pregen already running.")); return; }

        final int cMinX = minX >> 4, cMaxX = maxX >> 4, cMinZ = minZ >> 4, cMaxZ = maxZ >> 4;
        final int perTick = Math.max(1, getConfig().getInt("pregen-chunks-per-tick", 2));
        final long total = (long) (cMaxX - cMinX + 1) * (cMaxZ - cMinZ + 1);
        final int[] cur = {cMinX, cMinZ};
        final long[] done = {0};
        final int[] inFlight = {0};
        s.sendMessage(Component.text("Pregenerating " + total + " chunks. Use /desert stop to cancel."));

        pregenTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (int i = 0; i < perTick && inFlight[0] < 16; i++) {
                if (cur[0] > cMaxX) {
                    if (inFlight[0] == 0) {
                        pregenTask.cancel(); pregenTask = null;
                        s.sendMessage(Component.text("Desert pregeneration finished!", NamedTextColor.GREEN));
                    }
                    return;
                }
                inFlight[0]++;
                world.getChunkAtAsync(cur[0], cur[1], true).thenAccept(ch -> {
                    inFlight[0]--;
                    if (++done[0] % 2000 == 0) getLogger().info("Pregen " + done[0] + "/" + total);
                });
                if (++cur[1] > cMaxZ) { cur[1] = cMinZ; cur[0]++; }
            }
        }, 1L, 1L);
    }

    @Override
    public void onDisable() {
        if (pregenTask != null) pregenTask.cancel();
    }
}
