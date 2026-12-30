package com.liu.ccpump.gui;

import com.liu.ccpump.CustomCropsPumpPlugin;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;

/**
 * 水泵 GUI 的点击/关闭处理。
 */
public final class PumpGuiListener implements Listener {

    private final CustomCropsPumpPlugin plugin;

    public PumpGuiListener(CustomCropsPumpPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof PumpGuiHolder holder)) {
            return;
        }
        // 双击背包也可能跨窗口取走动力图标。
        if (event.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            event.setCancelled(true);
            return;
        }
        if (event.getRawSlot() >= event.getView().getTopInventory().getSize()
                && !PowerButton.shiftClick(event)) return;
        event.setCancelled(true);
        if (event.getWhoClicked() instanceof Player player) {
            plugin.gui().handleClick(player, holder, event);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof PumpGuiHolder)) {
            return;
        }
        int topSize = event.getView().getTopInventory().getSize();
        for (int rawSlot : event.getRawSlots()) {
            if (rawSlot < topSize) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof PumpGuiHolder
                && event.getPlayer() instanceof Player player) {
            plugin.gui().close(player);
        }
    }
}
