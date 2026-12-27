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
import java.util.function.Consumer;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.ClickType;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.block.BlockFace;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;

public final class EasyTP extends JavaPlugin implements Listener {

    private record Request(UUID from, boolean here, long expires) {}

    private final Map<UUID, Request> requests = new HashMap<>(); // keyed by target
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Set<UUID> searching = new HashSet<>();
    private record Warmup(Location start, BukkitTask task) {}

    private static final class Menu implements InventoryHolder {
        final Map<Integer, Consumer<ClickType>> actions = new HashMap<>();
        Inventory inventory;
        final Set<Integer> keepOpen = new HashSet<>();
        @Override public Inventory getInventory() { return inventory; }
    }

    private final Set<UUID> autoAccept = new HashSet<>();
    private final Map<UUID, Long> combat = new HashMap<>();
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
            case "rtp" -> rtpMenu(p);
            case "tpauto" -> {
                boolean on = autoAccept.add(p.getUniqueId());
                if (!on) autoAccept.remove(p.getUniqueId());
                msg(p, "Auto-accept for /tpa is now " + (on ? "ON" : "OFF") + ".", NamedTextColor.YELLOW);
            }
            case "tpa" -> request(p, args, false);
            case "tpahere" -> request(p, args, true);
            case "tpaccept" -> confirmMenu(p);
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

    private void rtp(Player p, World.Environment env) {
        UUID id = p.getUniqueId();
        World world = getServer().getWorlds().stream()
                .filter(w -> w.getEnvironment() == env).findFirst().orElse(null);
        if (world == null) {
            msg(p, "That dimension is disabled.", NamedTextColor.RED);
            return;
        }
        long left = (cooldowns.getOrDefault(id, 0L) - System.currentTimeMillis()) / 1000;
        if (left > 0) {
            msg(p, "Wait " + left + "s before using /rtp again.", NamedTextColor.RED);
            return;
        }
        if (!searching.add(id)) return;
        msg(p, "Looking for a safe spot...", NamedTextColor.YELLOW);
        tryRtp(p, world, 25);
    }

    private Block findGround(World world, int x, int z) {
        if (world.getEnvironment() != World.Environment.NETHER) {
            return world.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        }
        for (int y = 120; y > 31; y--) { // stay under the nether roof
            Block b = world.getBlockAt(x, y, z);
            if (isSafe(b)) return b;
        }
        return null;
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
            Block ground = findGround(world, x, z);
            Location spot = ground == null ? null : ground.getLocation().add(0.5, 1, 0.5);
            if (spot == null || !world.getWorldBorder().isInside(spot) || !isSafe(ground)) {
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
        if (!here && autoAccept.contains(target.getUniqueId())) {
            answer(target, true);
            return;
        }
        target.sendMessage(Component.text(p.getName()
                        + (here ? " wants you to teleport to them. " : " wants to teleport to you. "), NamedTextColor.AQUA)
                .append(Component.text("[Accept] ", NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/tpaccept")))
                .append(Component.text("[Deny]", NamedTextColor.RED).clickEvent(ClickEvent.runCommand("/tpdeny"))));
        target.playSound(target, Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.5f);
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
        if (args.length == 0) return "home1";
        String a = args[args.length - 1].toLowerCase(Locale.ROOT);
        return a.startsWith("home") ? a : "home" + a;
    }

    private String path(Player p, String name) {
        return p.getUniqueId() + "." + name;
    }

    /** The foot block of a set home's bed, or null. A home whose bed is gone gets cleared. */
    private Block homeBed(Player p, String name) {
        Location loc = homes.getLocation(path(p, name) + ".bed");
        if (loc == null) return null;
        Block b = loc.getBlock();
        if (b.getBlockData() instanceof Bed bed && bed.getPart() == Bed.Part.FOOT) return b;
        removeHome(path(p, name));
        return null;
    }

    private Block headOf(Block foot) {
        return foot.getRelative(((Bed) foot.getBlockData()).getFacing());
    }

    private void removeBed(Block foot) {
        Block head = headOf(foot);
        if (head.getBlockData() instanceof Bed) head.setType(Material.AIR, false);
        foot.setType(Material.AIR, false);
    }

    private Location standSpot(Block foot) {
        for (Block half : List.of(foot, headOf(foot))) {
            for (BlockFace face : List.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST)) {
                Block side = half.getRelative(face);
                if (isSafe(side.getRelative(BlockFace.DOWN))) return side.getLocation().add(0.5, 0, 0.5);
            }
        }
        return foot.getLocation().add(0.5, 0.6, 0.5);
    }

    private void goHome(Player p, String name) {
        Block bed = homeBed(p, name);
        if (bed == null) {
            msg(p, "That home isn't set.", NamedTextColor.RED);
            return;
        }
        Location spot = standSpot(bed);
        warmup(p, () -> spot, () -> {});
    }

    private void delHome(Player p, String name) {
        Block bed = homeBed(p, name);
        if (bed == null) {
            msg(p, "That home isn't set.", NamedTextColor.RED);
            return;
        }
        removeBed(bed);
        removeHome(path(p, name));
        msg(p, "Home deleted.", NamedTextColor.YELLOW);
    }

    private void removeHome(String path) {
        homes.set(path, null);
        saveHomes();
    }

    // ---------- Temporary home bed ----------

    private NamespacedKey bedKey() {
        return new NamespacedKey(this, "home_bed");
    }

    private boolean isTemp(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(bedKey(), PersistentDataType.INTEGER);
    }

    private boolean removeTemp(Player p) {
        boolean found = false;
        for (int i = 0; i < p.getInventory().getSize(); i++) {
            if (isTemp(p.getInventory().getItem(i))) {
                p.getInventory().setItem(i, null);
                found = true;
            }
        }
        return found;
    }

    private void giveTemp(Player p, int number) {
        removeTemp(p);
        for (int slot = 0; slot < 9; slot++) {
            ItemStack there = p.getInventory().getItem(slot);
            if (there != null && !there.getType().isAir()) continue;
            ItemStack item = new ItemStack(Material.RED_BED);
            ItemMeta meta = item.getItemMeta();
            meta.displayName(Component.text("Home " + number, NamedTextColor.GREEN)
                    .decoration(TextDecoration.ITALIC, false));
            meta.getPersistentDataContainer().set(bedKey(), PersistentDataType.INTEGER, number);
            item.setItemMeta(meta);
            p.getInventory().setItem(slot, item);
            p.getInventory().setHeldItemSlot(slot);
            msg(p, "Place the bed to set Home " + number + ".", NamedTextColor.GREEN);
            return;
        }
        msg(p, "Clear a hotbar slot first.", NamedTextColor.RED);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        ItemStack item = e.getItemInHand();
        if (!isTemp(item)) return;
        int number = item.getItemMeta().getPersistentDataContainer().get(bedKey(), PersistentDataType.INTEGER);
        Player p = e.getPlayer();
        String name = "home" + number;
        Block old = homeBed(p, name);
        if (old != null) removeBed(old);
        homes.set(path(p, name) + ".bed", e.getBlockPlaced().getLocation());
        homes.set(path(p, name) + ".color", "RED");
        saveHomes();
        msg(p, "Home " + number + " set.", NamedTextColor.GREEN);
        getServer().getScheduler().runTask(this, () -> { removeTemp(p); });
    }

    @EventHandler
    public void onSwitch(PlayerItemHeldEvent e) {
        removeTemp(e.getPlayer());
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (isTemp(e.getItemDrop().getItemStack())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onSwapHands(PlayerSwapHandItemsEvent e) {
        if (isTemp(e.getMainHandItem()) || isTemp(e.getOffHandItem())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onUseOnEntity(PlayerInteractEntityEvent e) {
        if (isTemp(e.getPlayer().getInventory().getItem(e.getHand()))) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryWithTemp(InventoryClickEvent e) {
        if (e.getWhoClicked() instanceof Player p && removeTemp(p)) e.setCancelled(true);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        removeTemp(e.getPlayer());
    }

    @Override
    public void onDisable() {
        getServer().getOnlinePlayers().forEach(this::removeTemp);
    }

    // ---------- Protecting home beds (so they never drop free beds) ----------

    private String findHome(Block block) {
        if (!(block.getBlockData() instanceof Bed bed)) return null;
        if (bed.getPart() == Bed.Part.HEAD) block = block.getRelative(bed.getFacing().getOppositeFace());
        Location foot = block.getLocation();
        for (String owner : homes.getKeys(false)) {
            ConfigurationSection s = homes.getConfigurationSection(owner);
            if (s == null) continue;
            for (String name : s.getKeys(false)) {
                if (foot.equals(s.getLocation(name + ".bed"))) return owner + "." + name;
            }
        }
        return null;
    }

    private boolean destroyIfHome(Block block) {
        String home = findHome(block);
        if (home == null) return false;
        removeBed(homes.getLocation(home + ".bed").getBlock());
        removeHome(home);
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (destroyIfHome(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(this::destroyIfHome);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(this::destroyIfHome);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPiston(BlockPistonExtendEvent e) {
        if (e.getBlocks().stream().anyMatch(b -> findHome(b) != null)) e.setCancelled(true);
    }

    // ---------- Menus ----------

    private Menu menu(String title) {
        Menu m = new Menu();
        m.inventory = getServer().createInventory(m, 27, Component.text(title));
        return m;
    }

    private void button(Menu m, int slot, Material icon, String title, NamedTextColor color,
                        Consumer<ClickType> action, String... lore) {
        ItemStack item = new ItemStack(icon);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(title, color).decoration(TextDecoration.ITALIC, false));
        meta.lore(Arrays.stream(lore).map(l -> (Component) Component.text(l, NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta);
        m.inventory.setItem(slot, item);
        if (action != null) m.actions.put(slot, action);
    }

    private void rtpMenu(Player p) {
        Menu m = new Menu();
        m.inventory = getServer().createInventory(m, 27,
                Component.text("Random Teleport", NamedTextColor.GOLD, TextDecoration.BOLD));
        button(m, 11, Material.GRASS_BLOCK, "Overworld", NamedTextColor.GREEN,
                c -> rtp(p, World.Environment.NORMAL), "Click to teleport");
        button(m, 13, Material.NETHERRACK, "Nether", NamedTextColor.RED,
                c -> rtp(p, World.Environment.NETHER), "Click to teleport");
        button(m, 15, Material.END_STONE, "The End", NamedTextColor.LIGHT_PURPLE,
                c -> rtp(p, World.Environment.THE_END), "Click to teleport");
        p.openInventory(m.inventory);
    }

    private void openMenu(Player p) {
        removeTemp(p);
        Menu m = new Menu();
        m.inventory = getServer().createInventory(m, 36, Component.text("HOMES"));
        for (int number = 1; number <= 5; number++) drawHome(p, m, number);
        p.openInventory(m.inventory);
    }

    private void drawHome(Player p, Menu m, int number) {
        int bedSlot = 10 + number;   // slots 11-15, centred
        int dyeSlot = bedSlot + 9;
        String name = "home" + number;
        String title = "Home " + number;
        m.actions.remove(bedSlot);
        m.actions.remove(dyeSlot);
        if (homeBed(p, name) == null) {
            button(m, bedSlot, Material.GRAY_BED, title, NamedTextColor.GRAY,
                    c -> giveTemp(p, number), "Click to set this home");
            button(m, dyeSlot, Material.GRAY_DYE, "Not set", NamedTextColor.GRAY, null);
            return;
        }
        String color = homes.getString(path(p, name) + ".color", "RED");
        button(m, bedSlot, Material.valueOf(color + "_BED"), title, NamedTextColor.GREEN,
                c -> goHome(p, name), "Click to teleport");
        button(m, dyeSlot, Material.valueOf(color + "_DYE"), "Change color", NamedTextColor.YELLOW, c -> {
            cycleColor(p, name);
            drawHome(p, m, number);
        });
        m.keepOpen.add(dyeSlot);
    }

    private void cycleColor(Player p, String name) {
        Block foot = homeBed(p, name);
        if (foot == null) return;
        List<DyeColor> colors = Arrays.stream(DyeColor.values())
                .filter(d -> d != DyeColor.GRAY && d != DyeColor.LIGHT_GRAY).toList();
        DyeColor now = DyeColor.valueOf(homes.getString(path(p, name) + ".color", "RED"));
        DyeColor next = colors.get((colors.indexOf(now) + 1) % colors.size());
        Material type = Material.valueOf(next.name() + "_BED");
        Bed old = (Bed) foot.getBlockData();
        Block head = headOf(foot);
        for (Block half : List.of(foot, head)) {
            Bed data = (Bed) type.createBlockData();
            data.setFacing(old.getFacing());
            data.setPart(half.equals(foot) ? Bed.Part.FOOT : Bed.Part.HEAD);
            half.setBlockData(data, false);
        }
        homes.set(path(p, name) + ".color", next.name());
        saveHomes();
    }

    private void confirmMenu(Player p) {
        Request r = requests.get(p.getUniqueId());
        Player from = r == null ? null : getServer().getPlayer(r.from());
        if (from == null || r.expires() < System.currentTimeMillis()) {
            msg(p, "You have no pending request.", NamedTextColor.RED);
            return;
        }
        Menu m = new Menu();
        m.inventory = getServer().createInventory(m, 27,
                Component.text("Teleport Request", NamedTextColor.GOLD, TextDecoration.BOLD));

        button(m, 10, Material.RED_STAINED_GLASS_PANE, "Cancel", NamedTextColor.RED,
                c -> answer(p, false), "Deny " + from.getName() + "'s request");

        World.Environment env = from.getWorld().getEnvironment();
        Material block = env == World.Environment.NETHER ? Material.NETHERRACK
                : env == World.Environment.THE_END ? Material.END_STONE : Material.GRASS_BLOCK;
        String dimension = env == World.Environment.NETHER ? "Nether"
                : env == World.Environment.THE_END ? "The End" : "Overworld";
        button(m, 12, block, "Dimension", NamedTextColor.GREEN, null, dimension);

        button(m, 13, Material.PLAYER_HEAD, from.getName(), NamedTextColor.AQUA, null);
        ItemStack head = m.inventory.getItem(13);
        SkullMeta skull = (SkullMeta) head.getItemMeta();
        skull.setOwningPlayer(from);
        head.setItemMeta(skull);
        m.inventory.setItem(13, head);

        button(m, 14, Material.FEATHER, "Connection", NamedTextColor.AQUA, null,
                "Region: " + getConfig().getString("region"), "Ping: " + from.getPing() + "ms");

        button(m, 16, Material.LIME_STAINED_GLASS_PANE, "Confirm", NamedTextColor.GREEN, c -> {
            // only accept the request that was shown, not a newer one
            if (requests.get(p.getUniqueId()) == r) answer(p, true);
            else msg(p, "That request changed, use /tpaccept again.", NamedTextColor.RED);
        }, r.here() ? "Confirm tp to " + from.getName() : "Confirm " + from.getName() + " tp to you");
        p.openInventory(m.inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        Consumer<ClickType> action = m.actions.get(e.getRawSlot());
        if (action == null) return;
        ClickType click = e.getClick();
        boolean stay = m.keepOpen.contains(e.getRawSlot());
        if (!stay) m.actions.clear(); // one action per opened menu
        getServer().getScheduler().runTask(this, () -> {
            if (!stay) e.getWhoClicked().closeInventory();
            action.accept(click);
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    // ---------- Combat tag ----------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        Entity source = e.getDamager();
        if (source instanceof Projectile pr && pr.getShooter() instanceof Player shooter) source = shooter;
        if (!(source instanceof Player attacker) || attacker.equals(victim)) return;
        long until = System.currentTimeMillis() + getConfig().getLong("combat-seconds") * 1000;
        for (Player p : List.of(victim, attacker)) {
            combat.put(p.getUniqueId(), until);
            cancelWarmup(p, "Teleport cancelled, you're in combat");
        }
    }

    // ---------- Countdown ----------

    private void warmup(Player p, Supplier<Location> destination, Runnable after) {
        cancelWarmup(p, null);
        UUID id = p.getUniqueId();
        if (combat.getOrDefault(id, 0L) > System.currentTimeMillis()) {
            p.sendActionBar(Component.text("You can't teleport while in combat", NamedTextColor.RED));
            return;
        }
        int[] left = {getConfig().getInt("warmup-seconds")};
        BukkitTask task = getServer().getScheduler().runTaskTimer(this, () -> {
            if (left[0] > 0) {
                p.sendActionBar(Component.text("Teleporting in " + left[0] + "... don't move", NamedTextColor.YELLOW));
                p.playSound(p, Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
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
        removeTemp(e.getPlayer());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        cancelWarmup(e.getEntity(), null);
        combat.remove(e.getEntity().getUniqueId());
        e.getDrops().removeIf(this::isTemp);
        removeTemp(e.getEntity());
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
