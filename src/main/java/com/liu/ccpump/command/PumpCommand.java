package com.liu.ccpump.command;

import com.liu.ccpump.CustomCropsPumpPlugin;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.config.MachineKind;
import com.liu.ccpump.config.PipeConfig;
import com.liu.ccpump.config.PumpConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineData;
import com.liu.ccpump.util.MachineRangePreview;
import net.momirealms.customcrops.api.core.ExistenceForm;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class PumpCommand implements CommandExecutor, TabCompleter {

    private final CustomCropsPumpPlugin plugin;

    public PumpCommand(CustomCropsPumpPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            sendUsage(sender);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "reload" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                boolean loaded = plugin.reloadPlugin();
                plugin.configManager().messages().send(sender, loaded ? "reload-success" : "reload-failed");
                return true;
            }
            case "save" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                plugin.dataStore().save(plugin.pumpManager(), plugin.machineManager());
                plugin.configManager().messages().send(sender, "save-success");
                return true;
            }
            case "info" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                plugin.configManager().messages().send(sender, "info",
                        "pumps", String.valueOf(plugin.pumpManager().pumpCount()),
                        "pipes", String.valueOf(plugin.pumpManager().pipeCount()),
                        "machines", String.valueOf(plugin.machineManager().machineCount()),
                        "worlds", String.valueOf(plugin.pumpManager().worldCount()));
                return true;
            }
            case "give" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                return give(sender, args);
            }
            case "trust", "untrust" -> {
                return trust(sender, args, sub.equals("trust"));
            }
            case "inspect" -> {
                return inspect(sender);
            }
            case "list" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                return listMachines(sender, args);
            }
            case "stats" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                return machineStats(sender, args);
            }
            case "tp" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                return teleport(sender, args);
            }
            case "resetprofile" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                plugin.machineManager().resetProfile();
                plugin.configManager().messages().send(sender, "profile-reset");
                return true;
            }
            case "profile" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                return profile(sender);
            }
            case "preview" -> {
                return preview(sender);
            }
            case "remove" -> {
                if (!requireAdmin(sender)) {
                    return true;
                }
                return removeMachine(sender, args);
            }
            default -> {
                sendUsage(sender);
                return true;
            }
        }
    }

    private MachineData targetMachine(Player player) {
        Block block = player.getTargetBlockExact(8);
        return block == null ? null : plugin.machineManager().machineAt(block.getLocation());
    }

    private boolean trust(CommandSender sender, String[] args, boolean add) {
        if (!(sender instanceof Player player)) {
            plugin.configManager().messages().send(sender, "player-only");
            return true;
        }
        if (!player.hasPermission("customcropspump.use")
                && !player.hasPermission("customcropspump.admin")) {
            plugin.configManager().messages().send(sender, "no-permission");
            return true;
        }
        if (args.length < 2) {
            sendUsage(sender);
            return true;
        }
        MachineData machine = targetMachine(player);
        if (machine == null) {
            plugin.configManager().messages().send(sender, "machine-target-missing");
            return true;
        }
        boolean allowed = sizeTrailing(player.hasPermission("customcropspump.admin"),
                player.getUniqueId(), machine.owner());
        if (!allowed) {
            plugin.configManager().messages().send(sender, "machine-not-owner");
            return true;
        }
        if (machine.owner() == null) {
            machine.owner(player.getUniqueId(), player.getName());
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            plugin.configManager().messages().send(sender, "machine-trust-missing", "player", args[1]);
            return true;
        }
        if (target.getUniqueId().equals(machine.owner())) {
            plugin.configManager().messages().send(sender, "machine-trust-self");
            return true;
        }
        if (add) {
            machine.trust(target.getUniqueId());
        } else {
            machine.untrust(target.getUniqueId());
        }
        plugin.configManager().messages().send(sender,
                add ? "machine-trust-success" : "machine-untrust-success",
                "player", target.getName());
        return true;
    }

    private static boolean sizeTrailing(boolean admin, java.util.UUID player, java.util.UUID owner) {
        return admin || owner == null || owner.equals(player);
    }

    private boolean inspect(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            plugin.configManager().messages().send(sender, "player-only");
            return true;
        }
        if (!player.hasPermission("customcropspump.use")
                && !player.hasPermission("customcropspump.admin")) {
            plugin.configManager().messages().send(sender, "no-permission");
            return true;
        }
        MachineData machine = targetMachine(player);
        if (machine == null) {
            plugin.configManager().messages().send(sender, "machine-target-missing");
            return true;
        }
        MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
        if (machineConfig == null) {
            return true;
        }
        var messages = plugin.configManager().messages();
        BlockKey key = machine.key();
        String owner = machine.owner() == null ? messages.text("machine-owner-none")
                : (machine.ownerName() == null ? machine.owner().toString() : machine.ownerName());
        String last = machine.lastWorkAt() <= 0 ? messages.text("machine-never-worked")
                : formatAgo(System.currentTimeMillis() - machine.lastWorkAt());
        messages.send(sender, "machine-inspect",
                "world", key.world(),
                "x", String.valueOf(key.x()),
                "y", String.valueOf(key.y()),
                "z", String.valueOf(key.z()),
                "type", machineConfig.kind().displayName(),
                "enabled", messages.text(machine.enabled() ? "machine-inspect-enabled" : "machine-inspect-disabled"),
                "status", messages.text("machine-status-" + machine.statusReason()),
                "owner", owner,
                "trusted", String.valueOf(machine.trusted().size()),
                "charge", String.valueOf(machine.charge()),
                "water", String.valueOf(machine.water()),
                "used", String.valueOf(machine.usedSlots()),
                "slots", String.valueOf(machine.bufferSlots()),
                "total", String.valueOf(machine.totalActions()),
                "fuel", String.valueOf(machine.totalFuelUsed()),
                "last", last);
        return true;
    }

    private boolean listMachines(CommandSender sender, String[] args) {
        String typeFilter = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "all";
        String worldFilter = args.length >= 3 ? args[2].toLowerCase(Locale.ROOT) : "all";
        int page = 1;
        if (args.length >= 4) {
            try {
                page = Math.max(1, Integer.parseInt(args[3]));
            } catch (NumberFormatException ignored) {
                page = 1;
            }
        }
        List<MachineData> matched = new ArrayList<>();
        for (MachineData machine : plugin.machineManager().machines()) {
            MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
            if (machineConfig == null) {
                continue;
            }
            if (!"all".equals(typeFilter)
                    && !machineConfig.kind().id().equalsIgnoreCase(typeFilter)
                    && !machineConfig.key().equalsIgnoreCase(typeFilter)) {
                continue;
            }
            if (!"all".equals(worldFilter)
                    && !machine.key().world().equalsIgnoreCase(worldFilter)) {
                continue;
            }
            matched.add(machine);
        }
        matched.sort(Comparator.comparing((MachineData machine) -> machine.key().world())
                .thenComparingInt(machine -> machine.key().x())
                .thenComparingInt(machine -> machine.key().y())
                .thenComparingInt(machine -> machine.key().z()));
        var messages = plugin.configManager().messages();
        int pageSize = 10;
        int pages = Math.max(1, (matched.size() + pageSize - 1) / pageSize);
        page = Math.min(page, pages);
        messages.send(sender, "machine-list-header",
                "page", String.valueOf(page),
                "pages", String.valueOf(pages),
                "total", String.valueOf(matched.size()));
        if (matched.isEmpty()) {
            messages.send(sender, "machine-list-empty");
            return true;
        }
        int from = (page - 1) * pageSize;
        int to = Math.min(matched.size(), from + pageSize);
        for (int index = from; index < to; index++) {
            MachineData machine = matched.get(index);
            MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
            BlockKey key = machine.key();
            String owner = machine.ownerName() == null ? messages.text("machine-owner-none") : machine.ownerName();
            messages.send(sender, "machine-list-entry",
                    "world", key.world(),
                    "x", String.valueOf(key.x()),
                    "y", String.valueOf(key.y()),
                    "z", String.valueOf(key.z()),
                    "type", machineConfig == null ? machine.typeKey() : machineConfig.kind().id(),
                    "status", messages.text("machine-status-" + machine.statusReason()),
                    "owner", owner);
        }
        return true;
    }

    private boolean machineStats(CommandSender sender, String[] args) {
        String worldFilter = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "all";
        Map<MachineKind, int[]> stats = new LinkedHashMap<>();
        for (MachineKind kind : MachineKind.values()) {
            stats.put(kind, new int[]{0, 0, 0, 0}); // total, enabled, working, problem
        }
        int total = 0;
        for (MachineData machine : plugin.machineManager().machines()) {
            MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
            if (machineConfig == null
                    || (!"all".equals(worldFilter) && !machine.key().world().equalsIgnoreCase(worldFilter))) {
                continue;
            }
            int[] values = stats.get(machineConfig.kind());
            if (values == null) {
                continue;
            }
            values[0]++;
            if (machine.enabled()) {
                values[1]++;
            }
            if ("working".equals(machine.statusReason())) {
                values[2]++;
            } else if (!"disabled".equals(machine.statusReason())) {
                values[3]++;
            }
            total++;
        }
        var messages = plugin.configManager().messages();
        messages.send(sender, "machine-stats-header", "total", String.valueOf(total),
                "world", "all".equals(worldFilter) ? messages.text("machine-stats-all-worlds") : worldFilter);
        for (MachineKind kind : MachineKind.values()) {
            int[] values = stats.get(kind);
            messages.send(sender, "machine-stats-type",
                    "type", kind.displayName(),
                    "total", String.valueOf(values[0]),
                    "enabled", String.valueOf(values[1]),
                    "working", String.valueOf(values[2]),
                    "other", String.valueOf(values[3]));
        }
        return true;
    }

    private boolean teleport(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.configManager().messages().send(sender, "player-only");
            return true;
        }
        if (args.length < 4) {
            plugin.configManager().messages().send(sender, "machine-tp-usage");
            return true;
        }
        try {
            double x = Double.parseDouble(args[1]);
            double y = Double.parseDouble(args[2]);
            double z = Double.parseDouble(args[3]);
            World world = args.length >= 5 ? Bukkit.getWorld(args[4]) : player.getWorld();
            if (world == null) {
                plugin.configManager().messages().send(sender, "machine-tp-world-missing", "world", args[4]);
                return true;
            }
            player.teleport(new Location(world, x + 0.5D, y + 1.0D, z + 0.5D));
            plugin.configManager().messages().send(sender, "machine-teleported",
                    "world", world.getName(),
                    "x", String.valueOf(x),
                    "y", String.valueOf(y),
                    "z", String.valueOf(z));
        } catch (NumberFormatException exception) {
            plugin.configManager().messages().send(sender, "machine-tp-usage");
        }
        return true;
    }

    private boolean preview(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            plugin.configManager().messages().send(sender, "player-only");
            return true;
        }
        if (!player.hasPermission("customcropspump.use")
                && !player.hasPermission("customcropspump.admin")) {
            plugin.configManager().messages().send(sender, "no-permission");
            return true;
        }
        MachineData machine = targetMachine(player);
        if (machine == null) {
            plugin.configManager().messages().send(sender, "machine-target-missing");
            return true;
        }
        MachineConfig machineConfig = plugin.configManager().machine(machine.typeKey());
        World world = Bukkit.getWorld(machine.key().world());
        if (machineConfig == null || world == null) {
            return true;
        }
        MachineRangePreview.show(plugin, player, machine.key().toLocation(world),
                machineConfig.radius(), machineConfig.verticalRadius());
        plugin.configManager().messages().send(sender, "machine-preview-start");
        return true;
    }

    private boolean removeMachine(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            plugin.configManager().messages().send(sender, "player-only");
            return true;
        }
        MachineData machine = targetMachine(player);
        if (machine == null) {
            plugin.configManager().messages().send(sender, "machine-target-missing");
            return true;
        }
        BlockKey key = machine.key();
        if (args.length < 2 || !args[1].equalsIgnoreCase("confirm")) {
            plugin.configManager().messages().send(sender, "machine-remove-confirm",
                    "world", key.world(),
                    "x", String.valueOf(key.x()),
                    "y", String.valueOf(key.y()),
                    "z", String.valueOf(key.z()));
            return true;
        }
        World world = Bukkit.getWorld(key.world());
        if (world != null) {
            Location location = key.toLocation(world);
            if (world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) {
                try {
                    plugin.customCrops().getItemManager().remove(location, ExistenceForm.ANY);
                } catch (Throwable throwable) {
                    plugin.getLogger().warning("管理员移除机器方块失败: " + throwable);
                }
            }
        }
        plugin.machineManager().breakAt(key);
        plugin.configManager().messages().send(sender, "machine-removed",
                "world", key.world(),
                "x", String.valueOf(key.x()),
                "y", String.valueOf(key.y()),
                "z", String.valueOf(key.z()));
        return true;
    }

    private boolean profile(CommandSender sender) {
        var messages = plugin.configManager().messages();
        messages.send(sender, "profile-summary",
                "enabled", messages.text(plugin.configManager().profiling() ? "profile-on" : "profile-off"),
                "avg", String.format(Locale.ROOT, "%.2f", plugin.machineManager().profileTickAverageMicros()),
                "max", String.format(Locale.ROOT, "%.2f", plugin.machineManager().profileTickMaxMicros()),
                "saves", String.valueOf(plugin.machineManager().profileSaveCount()),
                "save", String.format(Locale.ROOT, "%.2f", plugin.machineManager().profileSaveAverageMillis()),
                "samples", String.valueOf(plugin.machineManager().profileSamples()));
        return true;
    }

    private static String formatAgo(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        if (seconds < 60) {
            return seconds + " 秒前";
        }
        long minutes = seconds / 60;
        if (minutes < 60) {
            return minutes + " 分钟前";
        }
        long hours = minutes / 60;
        if (hours < 24) {
            return hours + " 小时前";
        }
        return hours / 24 + " 天前";
    }

    private boolean give(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sendUsage(sender);
            return true;
        }

        String type = args[1];
        String itemId = null;
        PumpConfig pumpConfig = plugin.configManager().pump(type);
        PipeConfig pipeConfig = plugin.configManager().pipe(type);
        MachineConfig machineConfig = plugin.configManager().machine(type);

        if (pumpConfig != null) {
            itemId = pumpConfig.item();
        } else if (pipeConfig != null) {
            itemId = pipeConfig.item();
        } else if (machineConfig != null) {
            itemId = machineConfig.item();
        } else if (type.equalsIgnoreCase("pump") && plugin.configManager().pumps().size() == 1) {
            itemId = plugin.configManager().pumps().iterator().next().item();
        } else if (type.equalsIgnoreCase("pipe") && plugin.configManager().pipes().size() == 1) {
            itemId = plugin.configManager().pipes().iterator().next().item();
        }

        if (itemId == null) {
            Set<String> types = new LinkedHashSet<>();
            for (PumpConfig config : plugin.configManager().pumps()) {
                types.add(config.key());
            }
            for (PipeConfig config : plugin.configManager().pipes()) {
                types.add(config.key());
            }
            for (MachineConfig config : plugin.configManager().machines()) {
                types.add(config.key());
            }
            plugin.configManager().messages().send(sender, "unknown-type",
                    "type", type,
                    "types", String.join(", ", types));
            return true;
        }

        Player target;
        if (args.length >= 3) {
            target = Bukkit.getPlayerExact(args[2]);
            if (target == null) {
                plugin.configManager().messages().send(sender, "player-not-found", "player", args[2]);
                return true;
            }
        } else if (sender instanceof Player player) {
            target = player;
        } else {
            plugin.configManager().messages().send(sender, "player-only");
            return true;
        }

        int amount = 1;
        if (args.length >= 4) {
            try {
                amount = Math.max(1, Math.min(2304, Integer.parseInt(args[3])));
            } catch (NumberFormatException exception) {
                amount = 1;
            }
        }

        ItemStack item;
        try {
            item = plugin.customCrops().getItemManager().build(target, itemId);
        } catch (Throwable throwable) {
            plugin.getLogger().warning("生成物品 " + itemId + " 失败: " + throwable.getMessage());
            item = null;
        }
        if (item == null || item.getType().isAir()) {
            plugin.configManager().messages().send(sender, "item-not-found", "item", itemId);
            return true;
        }

        int remaining = amount;
        int maxStack = Math.max(1, item.getMaxStackSize());
        while (remaining > 0) {
            int stackSize = Math.min(remaining, maxStack);
            ItemStack stack = item.clone();
            stack.setAmount(stackSize);
            Map<Integer, ItemStack> leftover = target.getInventory().addItem(stack);
            for (ItemStack drop : leftover.values()) {
                target.getWorld().dropItemNaturally(target.getLocation(), drop);
            }
            remaining -= stackSize;
        }

        if (sender == target) {
            plugin.configManager().messages().send(sender, "give-self",
                    "item", itemId, "amount", String.valueOf(amount));
        } else {
            plugin.configManager().messages().send(sender, "give-success",
                    "player", target.getName(), "item", itemId, "amount", String.valueOf(amount));
        }
        return true;
    }

    private boolean requireAdmin(CommandSender sender) {
        if (!sender.hasPermission("customcropspump.admin")) {
            plugin.configManager().messages().send(sender, "no-permission");
            return false;
        }
        return true;
    }

    private void sendUsage(CommandSender sender) {
        plugin.configManager().messages().send(sender, "usage");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return filter(List.of("help", "reload", "save", "info", "give", "trust", "untrust",
                    "inspect", "list", "stats", "tp", "profile", "resetprofile", "preview", "remove"), args[0]);
        }
        if (args.length == 2 && (args[0].equalsIgnoreCase("trust")
                || args[0].equalsIgnoreCase("untrust"))) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                names.add(player.getName());
            }
            return filter(names, args[1]);
        }
        if (args[0].equalsIgnoreCase("list")) {
            if (args.length == 2) {
                List<String> types = new ArrayList<>(List.of("all"));
                for (MachineKind kind : MachineKind.values()) {
                    types.add(kind.id());
                }
                return filter(types, args[1]);
            }
            if (args.length == 3) {
                List<String> worlds = new ArrayList<>(List.of("all"));
                for (World world : Bukkit.getWorlds()) {
                    worlds.add(world.getName());
                }
                return filter(worlds, args[2]);
            }
        }
        if (args[0].equalsIgnoreCase("stats") && args.length == 2) {
            List<String> worlds = new ArrayList<>(List.of("all"));
            for (World world : Bukkit.getWorlds()) {
                worlds.add(world.getName());
            }
            return filter(worlds, args[1]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("give")) {
            List<String> types = new ArrayList<>();
            for (PumpConfig config : plugin.configManager().pumps()) {
                types.add(config.key());
            }
            for (PipeConfig config : plugin.configManager().pipes()) {
                types.add(config.key());
            }
            for (MachineConfig config : plugin.configManager().machines()) {
                types.add(config.key());
            }
            types.add("pump");
            types.add("pipe");
            return filter(types, args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("give")) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) {
                names.add(player.getName());
            }
            return filter(names, args[2]);
        }
        if (args.length == 4 && args[0].equalsIgnoreCase("give")) {
            return filter(List.of("1", "8", "16", "32", "64"), args[3]);
        }
        return List.of();
    }

    private List<String> filter(List<String> values, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String value : values) {
            if (value.toLowerCase(Locale.ROOT).startsWith(lower)) {
                result.add(value);
            }
        }
        return result;
    }
}
