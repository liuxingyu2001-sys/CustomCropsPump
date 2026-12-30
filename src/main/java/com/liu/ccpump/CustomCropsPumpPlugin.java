package com.liu.ccpump;

import com.liu.ccpump.block.MachineBlock;
import com.liu.ccpump.block.PumpPipeBlock;
import com.liu.ccpump.command.PumpCommand;
import com.liu.ccpump.config.ConfigManager;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.config.PumpConfig;
import com.liu.ccpump.data.DataStore;
import com.liu.ccpump.gui.PumpGui;
import com.liu.ccpump.gui.PumpGuiListener;
import com.liu.ccpump.listener.CustomCropsReloadListener;
import com.liu.ccpump.listener.PumpInteractListener;
import com.liu.ccpump.listener.SprinklerConnectionListener;
import com.liu.ccpump.gui.MachineGuiListener;
import com.liu.ccpump.listener.MachineDropListener;
import com.liu.ccpump.listener.MachineInteractListener;
import com.liu.ccpump.manager.PumpManager;
import com.liu.ccpump.machine.MachineManager;
import com.liu.ccpump.util.PackInstaller;
import net.momirealms.customcrops.api.BukkitCustomCropsPlugin;
import net.momirealms.customcrops.api.core.Registries;
import net.momirealms.customcrops.api.core.block.CustomCropsBlock;
import net.momirealms.customcrops.common.util.Key;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.function.Supplier;

public final class CustomCropsPumpPlugin extends JavaPlugin {

    private ConfigManager configManager;
    private PumpManager pumpManager;
    private MachineManager machineManager;
    private DataStore dataStore;
    private PumpGui gui;
    private BukkitTask tickTask;
    private BukkitTask machineTickTask;
    private BukkitTask saveTask;

    @Override
    public void onEnable() {
        this.configManager = new ConfigManager(this);
        if (!configManager.load()) {
            // 配置无法读取时不要按空设备表加载和保存数据库。
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.dataStore = new DataStore(this);
        this.pumpManager = new PumpManager(this, configManager);
        this.machineManager = new MachineManager(this, configManager);
        this.gui = new PumpGui(this);
        this.dataStore.load(pumpManager, machineManager);

        this.registerBlockIds();
        getServer().getPluginManager().registerEvents(new CustomCropsReloadListener(this), this);
        getServer().getPluginManager().registerEvents(new PumpGuiListener(this), this);
        getServer().getPluginManager().registerEvents(new SprinklerConnectionListener(this), this);
        getServer().getPluginManager().registerEvents(new PumpInteractListener(this), this);
        getServer().getPluginManager().registerEvents(new MachineInteractListener(this), this);
        getServer().getPluginManager().registerEvents(new MachineDropListener(this), this);
        getServer().getPluginManager().registerEvents(new MachineGuiListener(this), this);

        PumpCommand command = new PumpCommand(this);
        PluginCommand pluginCommand = getCommand("ccpump");
        if (pluginCommand != null) {
            pluginCommand.setExecutor(command);
            pluginCommand.setTabCompleter(command);
        }

        PackInstaller.install(this);
        startTasks();

        getLogger().info("已加载 " + pumpManager.pumpCount() + " 台水泵、" + pumpManager.pipeCount()
                + " 根水管、" + machineManager.machineCount() + " 台机器。");
    }

    @Override
    public void onDisable() {
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        if (machineTickTask != null) {
            machineTickTask.cancel();
            machineTickTask = null;
        }
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        // 关服时不要主动关界面：此时玩家正在断开，closeInventory 容易炸
        if (dataStore != null && pumpManager != null) {
            if (machineManager != null) machineManager.gui().syncAllViews();
            dataStore.flushAsync();
            dataStore.save(pumpManager, machineManager);
        }
    }

    /**
     * 把配置中的水泵/水管 item ID 注册到 CustomCrops 的 BLOCKS 表。
     * 注册只影响放置/破坏/交互事件的转发，不创建任何方块状态。
     */
    public void registerBlockIds() {
        if (configManager == null) {
            return;
        }
        for (PumpConfig pumpConfig : configManager.pumps()) {
            register(pumpConfig.item(), true);
        }
        // 水管只有一种方块，不需要额外的变体 ID。
        for (String pipeItem : configManager.pipeItems()) {
            register(pipeItem, false);
        }
        for (MachineConfig machineConfig : configManager.machines()) {
            registerMachine(machineConfig);
        }
    }

    private void registerMachine(MachineConfig machineConfig) {
        String itemId = machineConfig.item();
        CustomCropsBlock existing = Registries.BLOCKS.get(itemId);
        if (existing instanceof MachineBlock machineBlock
                && machineBlock.typeKey().equals(machineConfig.key())) {
            return;
        }
        if (existing != null) {
            warnOccupied(itemId, existing, "机器");
            return;
        }
        Registries.BLOCKS.register(itemId, new MachineBlock(this, itemId, machineConfig.key()));
        debug(() -> "注册" + machineConfig.kind().displayName() + " 物品 ID: " + itemId);
    }

    private void register(String itemId, boolean pump) {
        CustomCropsBlock existing = Registries.BLOCKS.get(itemId);
        if (existing instanceof PumpPipeBlock) {
            return;
        }
        if (existing != null) {
            warnOccupied(itemId, existing, pump ? "水泵" : "水管");
            return;
        }
        Registries.BLOCKS.register(itemId, new PumpPipeBlock(this, itemId, pump));
        debug(() -> "注册 " + (pump ? "水泵" : "水管") + " 物品 ID: " + itemId);
    }

    /**
     * 报“这个物品 ID 被占了”。
     *
     * <p>先看机制名：机制名是本插件自己的（{@code ccpump:pump}/{@code ccpump:pipe}/
     * {@code ccpump:machine_*}），说明条目是本插件以前注册的、只是实例对不上，
     * 这种情况属于**本插件自己的重载时序**，不是玩家配错了，不能叫人去换 item。
     */
    private void warnOccupied(String itemId, CustomCropsBlock existing, String what) {
        Key type = existing.type();
        boolean ours = type != null && "ccpump".equals(type.namespace());
        if (ours) {
            getLogger().warning("物品 ID " + itemId + " 上的" + what + "注册条目已存在（机制 "
                    + type + "），本次跳过重复注册；若刚改过配置，重启服务器后生效。");
            return;
        }
        getLogger().warning("物品 ID " + itemId + " 已被 CustomCrops 注册为 "
                + type + "，无法再注册为" + what + "，请更换配置中的 item。");
    }

    public boolean reloadPlugin() {
        if (!configManager.load()) return false;
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        if (machineTickTask != null) {
            machineTickTask.cancel();
            machineTickTask = null;
        }
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        registerBlockIds();
        PackInstaller.install(this);
        pumpManager.clearAppearanceCache();
        pumpManager.clampToConfig();
        pumpManager.invalidateNetworks();
        machineManager.applyConfig();
        startTasks();
        return true;
    }

    private void startTasks() {
        long interval = Math.max(1L, configManager.tickInterval());
        tickTask = getServer().getScheduler().runTaskTimer(this,
                () -> pumpManager.tick(), interval, interval);
        // 机器按 server tick 调度：每台机器有自己的到期时间并带随机偏移，最细可以铺到单个 tick。
        // 以前机器跟着 tick-interval 的保底循环每秒才看一次，几百台机器又都在重启后同一 tick 到期。
        machineTickTask = getServer().getScheduler().runTaskTimer(this,
                () -> {
                    long started = System.nanoTime();
                    try {
                        machineManager.tick();
                    } finally {
                        if (configManager.profiling()) {
                            machineManager.recordTick(System.nanoTime() - started);
                        }
                    }
                }, 1L, 1L);

        long saveInterval = configManager.saveInterval();
        if (saveInterval > 0L) {
            saveTask = getServer().getScheduler().runTaskTimer(this,
                    () -> {
                        long started = System.nanoTime();
                        if (configManager.asyncSave()) {
                            dataStore.saveAsync(pumpManager, machineManager);
                        } else {
                            dataStore.save(pumpManager, machineManager);
                        }
                        if (configManager.profiling()) {
                            machineManager.recordSave(System.nanoTime() - started);
                        }
                    }, saveInterval, saveInterval);
        }
    }

    public ConfigManager configManager() {
        return configManager;
    }

    public PumpManager pumpManager() {
        return pumpManager;
    }

    public MachineManager machineManager() {
        return machineManager;
    }

    public DataStore dataStore() {
        return dataStore;
    }

    public PumpGui gui() {
        return gui;
    }

    public BukkitCustomCropsPlugin customCrops() {
        return BukkitCustomCropsPlugin.getInstance();
    }

    public void debug(Supplier<String> message) {
        if (configManager != null && configManager.debug()) {
            getLogger().info("[debug] " + message.get());
        }
    }
}
