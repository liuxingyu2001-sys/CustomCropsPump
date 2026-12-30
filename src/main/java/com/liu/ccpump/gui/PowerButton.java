package com.liu.ccpump.gui;

import com.liu.ccpump.util.GuiItems;
import com.liu.ccpump.util.Messages;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.function.ToIntFunction;

/** 水泵和农机共用同一格查看、补充动力，不在界面里存放燃料。 */
final class PowerButton {
    private PowerButton() {
    }

    static ItemStack icon(Messages messages, int current, int capacity) {
        String name = messages.text("gui-power-name");
        if (capacity <= 0) {
            return GuiItems.item(Material.REDSTONE, name, messages.list("gui-power-infinite-lore"));
        }
        int percent = (int) Math.round(current * 100.0D / capacity);
        return GuiItems.item(Material.REDSTONE, name, messages.list("gui-power-lore",
                "charge", String.valueOf(current), "capacity", String.valueOf(capacity),
                "bar", GuiItems.bar(percent), "percent", String.valueOf(percent)));
    }

    static boolean ordinaryClick(InventoryClickEvent event) {
        return event.getClick() == ClickType.LEFT || event.getClick() == ClickType.RIGHT;
    }

    static boolean shiftClick(InventoryClickEvent event) {
        return event.getClick() == ClickType.SHIFT_LEFT || event.getClick() == ClickType.SHIFT_RIGHT;
    }

    /** 点击已由调用方取消。只回写提供燃料的那一格，不能把红石图标本身当成燃料。 */
    static void deposit(Player player, InventoryClickEvent event, int button, ToIntFunction<ItemStack> convert) {
        boolean backpack = event.getRawSlot() >= event.getView().getTopInventory().getSize();
        if (backpack) {
            if (!shiftClick(event) || !(event.getClickedInventory() instanceof PlayerInventory)) return;
        } else if (event.getRawSlot() != button || !ordinaryClick(event)) {
            return;
        }
        ItemStack offered = backpack ? event.getCurrentItem() : event.getCursor();
        if (offered == null || offered.getAmount() <= 0 || offered.getType().isAir()) return;
        int used = convert.applyAsInt(offered);
        if (used <= 0 || player.getGameMode() == GameMode.CREATIVE) return;

        ItemStack left = null;
        if (used < offered.getAmount()) {
            left = offered.clone();
            left.setAmount(offered.getAmount() - used);
        }
        if (backpack) {
            player.getInventory().setItem(event.getSlot(), left);
        } else {
            player.setItemOnCursor(left);
        }
    }
}
