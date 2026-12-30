package com.liu.ccpump.gui;

import com.liu.ccpump.CustomCropsPumpPlugin;
import com.liu.ccpump.config.PumpConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.Network;
import com.liu.ccpump.data.PumpInstance;
import com.liu.ccpump.util.GuiItems;
import com.liu.ccpump.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 水泵以动力为中心，左列显示水源和水量，右列显示管网和耐久。 */
public final class PumpGui {

    private static final int SIZE = 27;
    private static final int SLOT_SOURCE = 2;
    private static final int SLOT_NETWORK = 6;
    private static final int SLOT_TOGGLE = 10;
    static final int SLOT_CHARGE = 13;
    private static final int SLOT_CLOSE = 16;
    private static final int SLOT_WATER = 20;
    private static final int SLOT_DURABILITY = 24;

    private final CustomCropsPumpPlugin plugin;
    private final Map<UUID, PumpGuiHolder> viewers = new HashMap<>();

    public PumpGui(CustomCropsPumpPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(Player player, BlockKey key) {
        PumpInstance pump = plugin.pumpManager().pumpAt(key);
        if (pump == null) {
            return;
        }
        Messages messages = plugin.configManager().messages();
        PumpGuiHolder holder = new PumpGuiHolder(key);
        Inventory inventory = Bukkit.createInventory(holder, SIZE, GuiItems.component(messages.text("gui-title")));
        holder.inventory(inventory);
        render(holder);
        viewers.put(player.getUniqueId(), holder);
        player.openInventory(inventory);
    }

    /**
     * 每秒刷新一次所有打开的界面（水量/动力会变化）。
     */
    public void refreshAll() {
        if (viewers.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<UUID, PumpGuiHolder>> iterator = viewers.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, PumpGuiHolder> entry = iterator.next();
            Player player = Bukkit.getPlayer(entry.getKey());
            PumpGuiHolder holder = entry.getValue();
            if (player == null || !player.isOnline()) {
                iterator.remove();
                continue;
            }
            if (player.getOpenInventory().getTopInventory().getHolder() != holder) {
                iterator.remove();
                continue;
            }
            if (plugin.pumpManager().pumpAt(holder.key()) == null) {
                iterator.remove();
                player.closeInventory();
                continue;
            }
            render(holder);
        }
    }

    public void handleClick(Player player, PumpGuiHolder holder, InventoryClickEvent event) {
        int slot = event.getRawSlot();
        int topSize = event.getView().getTopInventory().getSize();
        boolean backpack = slot >= topSize;
        if (backpack ? !PowerButton.shiftClick(event) : !PowerButton.ordinaryClick(event)) return;
        if (slot == SLOT_CLOSE) {
            player.closeInventory();
            return;
        }
        if (!backpack && slot != SLOT_CHARGE && slot != SLOT_TOGGLE) return;
        PumpInstance pump = plugin.pumpManager().pumpAt(holder.key());
        if (pump == null) {
            player.closeInventory();
            return;
        }
        PumpConfig pumpConfig = plugin.configManager().pump(pump.typeKey());
        if (pumpConfig == null) {
            return;
        }
        if (!player.hasPermission("customcropspump.use")) {
            plugin.configManager().messages().send(player, "no-permission");
            return;
        }
        if (backpack || slot == SLOT_CHARGE) {
            PowerButton.deposit(player, event, SLOT_CHARGE, stack -> plugin.pumpManager()
                    .chargeWithFuel(player, pump, pumpConfig, stack.getType(), stack.getAmount()));
            render(holder);
            return;
        }
        if (!pumpConfig.allowToggle()) {
            plugin.configManager().messages().send(player, "pump-toggle-disabled");
            return;
        }
        plugin.pumpManager().togglePump(player, pump);
        render(holder);
    }

    public void close(Player player) {
        viewers.remove(player.getUniqueId());
    }

    /**
     * 水泵被拆掉时关掉正在看它的界面。
     */
    public void closeViewers(BlockKey key) {
        if (viewers.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<UUID, PumpGuiHolder>> iterator = viewers.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, PumpGuiHolder> entry = iterator.next();
            if (!entry.getValue().key().equals(key)) {
                continue;
            }
            iterator.remove();
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null && player.isOnline()) {
                player.closeInventory();
            }
        }
    }

    private void render(PumpGuiHolder holder) {
        PumpInstance pump = plugin.pumpManager().pumpAt(holder.key());
        if (pump == null) {
            return;
        }
        PumpConfig pumpConfig = plugin.configManager().pump(pump.typeKey());
        if (pumpConfig == null) {
            return;
        }
        Messages messages = plugin.configManager().messages();
        Inventory inventory = holder.getInventory();
        if (inventory == null) {
            return;
        }

        ItemStack filler = GuiItems.item(Material.GRAY_STAINED_GLASS_PANE, " ", List.of());
        for (int slot = 0; slot < SIZE; slot++) {
            inventory.setItem(slot, filler);
        }

        ItemStack accent = GuiItems.item(Material.ORANGE_STAINED_GLASS_PANE, " ", List.of());
        inventory.setItem(SLOT_CHARGE - 1, accent);
        inventory.setItem(SLOT_CHARGE + 1, accent);

        Network network = plugin.pumpManager().networkOf(holder.key());

        inventory.setItem(SLOT_WATER, GuiItems.item(Material.WATER_BUCKET,
                messages.text("gui-water-name"),
                messages.list("gui-water-lore",
                        "water", String.valueOf(pump.water()),
                        "capacity", String.valueOf(pumpConfig.capacity()))));

        inventory.setItem(SLOT_CHARGE, PowerButton.icon(messages, pump.charge(), pumpConfig.chargeCapacity()));

        inventory.setItem(SLOT_NETWORK, GuiItems.item(Material.HOPPER,
                messages.text("gui-network-name"),
                messages.list("gui-network-lore",
                        "pipes", String.valueOf(network.pipes().size()),
                        "sprinklers", String.valueOf(network.sprinklers().size()))));

        String source = !pumpConfig.source().required()
                ? messages.text("source-infinite")
                : messages.text(pump.sourceAvailable() ? "source-yes" : "source-no");
        inventory.setItem(SLOT_SOURCE, GuiItems.item(Material.SEAGRASS,
                messages.text("gui-source-name"),
                messages.list("gui-source-lore", "source", source)));

        renderDurability(inventory, messages, pump, pumpConfig);

        boolean enabled = pump.enabled();
        inventory.setItem(SLOT_TOGGLE, GuiItems.item(enabled ? Material.LIME_DYE : Material.GRAY_DYE,
                messages.text(enabled ? "gui-state-on-name" : "gui-state-off-name"),
                messages.list("gui-toggle-lore")));

        inventory.setItem(SLOT_CLOSE, GuiItems.item(Material.BARRIER,
                messages.text("gui-close-name"),
                messages.list("gui-close-lore")));
    }

    /**
     * 耐久槽：显示剩余耐久与进度条。
     *
     * <p>耐久上限配置为 0 时表示不做限制，显示成“不限制”。
     * 低于 20% 换成裂纹铁砧提醒，避免玩家在毫无察觉的情况下报废。
     */
    private void renderDurability(Inventory inventory, Messages messages,
                                  PumpInstance pump, PumpConfig pumpConfig) {
        int max = pumpConfig.durability();
        if (max <= 0) {
            inventory.setItem(SLOT_DURABILITY, GuiItems.item(Material.ANVIL,
                    messages.text("gui-durability-name"),
                    messages.list("gui-durability-unlimited-lore")));
            return;
        }
        int remaining = pump.remainingDurability(max);
        int percent = (int) Math.round(remaining * 100.0D / max);
        boolean low = percent <= 20;
        inventory.setItem(SLOT_DURABILITY, GuiItems.item(low ? Material.DAMAGED_ANVIL : Material.ANVIL,
                messages.text("gui-durability-name"),
                messages.list("gui-durability-lore",
                        "remaining", String.valueOf(remaining),
                        "max", String.valueOf(max),
                        "percent", String.valueOf(percent),
                        "bar", GuiItems.bar(percent))));
    }

}
