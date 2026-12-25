package me.easytp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.Block;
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

public final class EasyTP extends JavaPlugin {

    private record Request(UUID from, boolean here, long expires) {}

    private final Map<UUID, Request> requests = new HashMap<>(); // keyed by target
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Set<UUID> searching = new HashSet<>();
    private File homesFile;
    private YamlConfiguration homes;

    @Override
    public void onEnable() {
        saveDefaultConfig();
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
            case "sethome" -> setHome(p, homeName(args));
            case "home" -> goHome(p, homeName(args));
            case "delhome" -> delHome(p, homeName(args));
            case "homes" -> {
                Set<String> names = homeNames(p);
                msg(p, names.isEmpty() ? "No homes yet. Use /sethome." : "Homes: " + String.join(", ", names),
                        NamedTextColor.YELLOW);
            }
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
            p.teleportAsync(spot).thenAccept(ok -> {
                searching.remove(p.getUniqueId());
                if (!ok) return;
                cooldowns.put(p.getUniqueId(), System.currentTimeMillis()
                        + getConfig().getLong("rtp.cooldown-seconds") * 1000);
                msg(p, "Teleported to " + x + ", " + spot.getBlockY() + ", " + z, NamedTextColor.GREEN);
            });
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
        if (r.here()) target.teleportAsync(from.getLocation());
        else from.teleportAsync(target.getLocation());
        msg(from, target.getName() + " accepted your request.", NamedTextColor.GREEN);
        msg(target, "Request accepted.", NamedTextColor.GREEN);
    }

    // ---------- Homes ----------

    private String homeName(String[] args) {
        return args.length == 0 ? "home" : args[0].toLowerCase(Locale.ROOT);
    }

    private Set<String> homeNames(Player p) {
        ConfigurationSection s = homes.getConfigurationSection(p.getUniqueId().toString());
        return s == null ? Set.of() : s.getKeys(false);
    }

    private void setHome(Player p, String name) {
        if (!name.matches("[a-z0-9_-]{1,16}")) {
            msg(p, "Use up to 16 letters, numbers, - or _.", NamedTextColor.RED);
            return;
        }
        int max = getConfig().getInt("max-homes");
        if (!homeNames(p).contains(name) && homeNames(p).size() >= max) {
            msg(p, "You can only have " + max + " homes.", NamedTextColor.RED);
            return;
        }
        homes.set(p.getUniqueId() + "." + name, p.getLocation());
        saveHomes();
        msg(p, "Home '" + name + "' set.", NamedTextColor.GREEN);
    }

    private void goHome(Player p, String name) {
        Location loc = homeNames(p).contains(name) ? homes.getLocation(p.getUniqueId() + "." + name) : null;
        if (loc == null) {
            msg(p, "No home called '" + name + "'.", NamedTextColor.RED);
            return;
        }
        p.teleportAsync(loc);
        msg(p, "Teleporting to '" + name + "'.", NamedTextColor.GREEN);
    }

    private void delHome(Player p, String name) {
        if (!homeNames(p).contains(name)) {
            msg(p, "No home called '" + name + "'.", NamedTextColor.RED);
            return;
        }
        homes.set(p.getUniqueId() + "." + name, null);
        saveHomes();
        msg(p, "Home '" + name + "' deleted.", NamedTextColor.YELLOW);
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
