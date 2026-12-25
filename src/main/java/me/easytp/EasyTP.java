package me.easytp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Bed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

public final class EasyTP extends JavaPlugin implements Listener {

    private record Request(UUID from, boolean here, long expires) {}

    private final Map<UUID, Request> requests = new HashMap<>(); // keyed by target
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Set<UUID> searching = new HashSet<>();
    private record Warmup(Location start, BukkitTask task) {}

    private static final class HomeMenu implements InventoryHolder {
        final Map<Integer, String> slots = new HashMap<>();
        Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }

    private final Map<UUID, Warmup> warmups = new HashMap<>();
    private File homesFile;
    private YamlConfiguration homes;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        homesFile = new File(getDataFolder(), "homes.yml");
        homes = YamlConfiguration.loadConfiguration(homesFile);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Players only.");
            return true;
        }
        switch (command.getName()) {
            case "rtp" -> rtp(p);
            case "tpa" -> request(p, args, false);
            case "tpahere" -> request(p, args, true);
            case "tpaccept" -> answer(p, true);
            case "tpdeny" -> answer(p, false);
            case "tpcancel" -> {
                boolean removed = requests.values().removeIf(r -> r.from().equals(p.getUniqueId()));
                msg(p, removed ? "Request cancelled." : "You have no pending request.", NamedTextColor.YELLOW);
            }
            case "home" -> {
                if (args.length == 0) openMenu(p);
                else goHome(p, homeName(args));
            }
            case "delhome" -> delHome(p, homeName(args));
            case "homes" -> openMenu(p);
        }
        return true;
    }

    // ---------- RTP ----------

    private void rtp(Player p) {
        UUID id = p.getUniqueId();
        if (p.getWorld().getEnvironment() != World.Environment.NORMAL) {
            msg(p, "/rtp only works in the overworld.", NamedTextColor.RED);
            return;
        }
        long left = (cooldowns.getOrDefault(id, 0L) - System.currentTimeMillis()) / 1000;
        if (left > 0) {
            msg(p, "Wait " + left + "s before using /rtp again.", NamedTextColor.RED);
            return;
        }
        if (!searching.add(id)) return;
        msg(p, "Looking for a safe spot...", NamedTextColor.YELLOW);
        tryRtp(p, p.getWorld(), 10);
    }

    private void tryRtp(Player p, World world, int attempts) {
        if (attempts == 0 || !p.isOnline()) {
            searching.remove(p.getUniqueId());
            if (p.isOnline()) msg(p, "Couldn't find a safe spot, try again.", NamedTextColor.RED);
            return;
        }
        int min = getConfig().getInt("rtp.min-radius");
        int max = Math.max(min + 1, getConfig().getInt("rtp.max-radius"));
        double angle = ThreadLocalRandom.current().nextDouble(Math.PI * 2);
        double dist = ThreadLocalRandom.current().nextDouble(min, max);
        Location center = world.getWorldBorder().getCenter();
        int x = center.getBlockX() + (int) (Math.cos(angle) * dist);
        int z = center.getBlockZ() + (int) (Math.sin(angle) * dist);

        world.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk -> {
            Block ground = world.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            Location spot = ground.getLocation().add(0.5, 1, 0.5);
            if (!world.getWorldBorder().isInside(spot) || !isSafe(ground)) {
                // wait a tick so retries don't stack up
                getServer().getScheduler().runTask(this, () -> tryRtp(p, world, attempts - 1));
                return;
            }
            searching.remove(p.getUniqueId());
            if (!p.isOnline()) return;
            warmup(p, () -> spot, () -> cooldowns.put(p.getUniqueId(), System.currentTimeMillis()
                    + getConfig().getLong("rtp.cooldown-seconds") * 1000));
        });
    }

    private boolean isSafe(Block ground) {
        Material type = ground.getType();
        if (!type.isSolid() || type == Material.MAGMA_BLOCK || type == Material.CACTUS) return false;
        for (int i = 1; i <= 2; i++) {
            Block above = ground.getRelative(0, i, 0);
            if (!above.isPassable() || above.isLiquid() || above.getType() == Material.POWDER_SNOW) return false;
        }
        return true;
    }

    // ---------- Teleport requests ----------

    private void request(Player p, String[] args, boolean here) {
        Player target = args.length == 1 ? getServer().getPlayerExact(args[0]) : null;
        if (target == null || target.equals(p) || !p.canSee(target)) {
            msg(p, "Type the name of another online player.", NamedTextColor.RED);
            return;
        }
        long timeout = getConfig().getLong("request-timeout-seconds");
        requests.put(target.getUniqueId(),
                new Request(p.getUniqueId(), here, System.currentTimeMillis() + timeout * 1000));
        msg(p, "Request sent to " + target.getName() + ".", NamedTextColor.GREEN);
        msg(target, p.getName() + (here ? " wants you to teleport to them." : " wants to teleport to you.")
                + " /tpaccept or /tpdeny", NamedTextColor.AQUA);
    }

    private void answer(Player target, boolean accept) {
        Request r = requests.remove(target.getUniqueId());
        Player from = r == null ? null : getServer().getPlayer(r.from());
        if (from == null || r.expires() < System.currentTimeMillis()) {
            msg(target, "You have no pending request.", NamedTextColor.RED);
            return;
        }
        if (!accept) {
            msg(from, target.getName() + " denied your request.", NamedTextColor.RED);
            msg(target, "Request denied.", NamedTextColor.YELLOW);
            return;
        }
        Player mover = r.here() ? target : from;
        Player dest = r.here() ? from : target;
        warmup(mover, () -> dest.isOnline() ? dest.getLocation() : null, () -> {});
        msg(from, target.getName() + " accepted your request.", NamedTextColor.GREEN);
        msg(target, "Request accepted.", NamedTextColor.GREEN);
    }

    // ---------- Homes ----------

    private String homeName(String[] args) {
        return args.length == 0 ? "home1" : args[0].toLowerCase(Locale.ROOT);
    }

    private List<String> homeNames(Player p) {
        ConfigurationSection s = homes.getConfigurationSection(p.getUniqueId().toString());
        if (s == null) return List.of();
        return s.getKeys(false).stream().filter(k -> s.contains(k + ".bed")).sorted().toList();
    }

    private String path(Player p, String name) {
        return p.getUniqueId() + "." + name;
    }

    private void goHome(Player p, String name) {
        if (!homeNames(p).contains(name)) {
            msg(p, "No home called '" + name + "'.", NamedTextColor.RED);
            return;
        }
        Location bed = homes.getLocation(path(p, name) + ".bed");
        Location loc = homes.getLocation(path(p, name) + ".loc");
        if (bed == null || loc == null || !Tag.BEDS.isTagged(bed.getBlock().getType())) {
            removeHome(p.getUniqueId() + "." + name);
            msg(p, "That bed is gone, so the home was removed.", NamedTextColor.RED);
            return;
        }
        warmup(p, () -> loc, () -> {});
    }

    private void delHome(Player p, String name) {
        if (!homeNames(p).contains(name)) {
            msg(p, "No home called '" + name + "'.", NamedTextColor.RED);
            return;
        }
        removeHome(path(p, name));
        msg(p, "Home '" + name + "' deleted.", NamedTextColor.YELLOW);
    }

    private void removeHome(String path) {
        homes.set(path, null);
        saveHomes();
    }

    // ---------- Bed homes ----------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!Tag.BEDS.isTagged(e.getBlockPlaced().getType())) return;
        Player p = e.getPlayer();
        List<String> names = homeNames(p);
        int max = getConfig().getInt("max-bed-homes");
        for (int i = 1; i <= max; i++) {
            String name = "home" + i;
            if (names.contains(name)) continue;
            homes.set(path(p, name) + ".bed", e.getBlockPlaced().getLocation());
            homes.set(path(p, name) + ".loc", p.getLocation());
            saveHomes();
            msg(p, "Saved " + name + ". Open it with /home.", NamedTextColor.GREEN);
            return;
        }
        msg(p, "You already have " + max + " homes. Delete one in /home first.", NamedTextColor.RED);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        Block block = e.getBlock();
        if (!(block.getBlockData() instanceof Bed bed)) return;
        if (bed.getPart() == Bed.Part.HEAD) block = block.getRelative(bed.getFacing().getOppositeFace());
        Location foot = block.getLocation();
        for (String owner : homes.getKeys(false)) {
            ConfigurationSection s = homes.getConfigurationSection(owner);
            if (s == null) continue;
            for (String name : s.getKeys(false)) {
                if (foot.equals(s.getLocation(name + ".bed"))) removeHome(owner + "." + name);
            }
        }
    }

    // ---------- Home menu ----------

    private void openMenu(Player p) {
        HomeMenu menu = new HomeMenu();
        menu.inventory = getServer().createInventory(menu, 9, Component.text("Your homes"));
        int slot = 1;
        for (String name : homeNames(p)) {
            if (slot > 8) break;
            Location loc = homes.getLocation(path(p, name) + ".loc");
            if (loc == null) continue;
            ItemStack item = new ItemStack(Material.RED_BED);
            ItemMeta meta = item.getItemMeta();
            meta.displayName(Component.text(name, NamedTextColor.GREEN));
            meta.lore(List.of(
                    Component.text(loc.getBlockX() + ", " + loc.getBlockY() + ", " + loc.getBlockZ(), NamedTextColor.GRAY),
                    Component.text("Click to teleport", NamedTextColor.YELLOW),
                    Component.text("Shift-right-click to delete", NamedTextColor.RED)));
            item.setItemMeta(meta);
            menu.inventory.setItem(slot, item);
            menu.slots.put(slot, name);
            slot += 2;
        }
        if (menu.slots.isEmpty()) msg(p, "No homes yet. Place a bed to make one.", NamedTextColor.YELLOW);
        else p.openInventory(menu.inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof HomeMenu menu)) return;
        e.setCancelled(true);
        String name = menu.slots.get(e.getRawSlot());
        if (name == null || !(e.getWhoClicked() instanceof Player p)) return;
        boolean delete = e.getClick() == org.bukkit.event.inventory.ClickType.SHIFT_RIGHT;
        menu.slots.clear(); // one action per opened menu
        getServer().getScheduler().runTask(this, () -> {
            p.closeInventory();
            if (delete) delHome(p, name);
            else goHome(p, name);
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof HomeMenu) e.setCancelled(true);
    }

    // ---------- Countdown ----------

    private void warmup(Player p, Supplier<Location> destination, Runnable after) {
        cancelWarmup(p, null);
        UUID id = p.getUniqueId();
        int[] left = {getConfig().getInt("warmup-seconds")};
        BukkitTask task = getServer().getScheduler().runTaskTimer(this, () -> {
            if (left[0] > 0) {
                p.sendActionBar(Component.text("Teleporting in " + left[0] + "... don't move", NamedTextColor.YELLOW));
                left[0]--;
                return;
            }
            cancelWarmup(p, null);
            Location to = destination.get();
            if (to == null) {
                p.sendActionBar(Component.text("Teleport cancelled, player left", NamedTextColor.RED));
                return;
            }
            p.teleportAsync(to).thenAccept(ok -> {
                if (!ok) return;
                p.sendActionBar(Component.text("Teleported!", NamedTextColor.GREEN));
                after.run();
            });
        }, 0L, 20L);
        warmups.put(id, new Warmup(p.getLocation(), task));
    }

    private void cancelWarmup(Player p, String reason) {
        Warmup w = warmups.remove(p.getUniqueId());
        if (w == null) return;
        w.task().cancel();
        if (reason != null) p.sendActionBar(Component.text(reason, NamedTextColor.RED));
    }

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Warmup w = warmups.get(e.getPlayer().getUniqueId());
        if (w == null) return;
        if (!e.getTo().getWorld().equals(w.start().getWorld()) || e.getTo().distanceSquared(w.start()) > 0.25) {
            cancelWarmup(e.getPlayer(), "Teleport cancelled, you moved");
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        cancelWarmup(e.getPlayer(), null);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        cancelWarmup(e.getEntity(), null);
    }

    private void saveHomes() {
        try {
            homes.save(homesFile);
        } catch (IOException e) {
            getLogger().severe("Could not save homes.yml: " + e.getMessage());
        }
    }

    private void msg(Player p, String text, NamedTextColor color) {
        p.sendMessage(Component.text(text, color));
    }
}
