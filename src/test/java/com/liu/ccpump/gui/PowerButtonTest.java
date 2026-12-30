package com.liu.ccpump.gui;

import com.liu.ccpump.CustomCropsPumpPlugin;
import com.liu.ccpump.config.ConfigManager;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.config.PumpConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineData;
import com.liu.ccpump.data.PumpInstance;
import com.liu.ccpump.machine.MachineManager;
import com.liu.ccpump.manager.PumpManager;
import com.liu.ccpump.util.Messages;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PowerButtonTest {
    private final BlockKey key = new BlockKey("farm", 1, 64, 1);
    private final Player player = mock(Player.class);
    private final Material fuel = mock(Material.class);

    private InventoryClickEvent click(int raw, ClickType type) {
        var event = mock(InventoryClickEvent.class);
        var view = mock(InventoryView.class);
        var top = mock(Inventory.class);
        when(event.getView()).thenReturn(view);
        when(view.getTopInventory()).thenReturn(top);
        when(top.getSize()).thenReturn(27);
        when(event.getRawSlot()).thenReturn(raw);
        when(event.getClick()).thenReturn(type);
        return event;
    }

    private ItemStack stack(int amount) {
        var stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(fuel);
        when(stack.getAmount()).thenReturn(amount);
        return stack;
    }

    @Test void controlRowAndStorageAreDisjointForEverySupportedCapacity() {
        assertEquals(13, PumpGui.SLOT_CHARGE);
        assertArrayEquals(new int[]{0, 2, 4, 6, 8}, new int[]{MachineGui.SLOT_TOGGLE, MachineGui.SLOT_STATUS,
                MachineGui.SLOT_CHARGE, MachineGui.SLOT_INFO, MachineGui.SLOT_CLOSE});
        for (int slots = 0; slots <= 45; slots++) {
            var machine = new MachineData(key, "sample", new ItemStack[slots], 0, 0, true);
            assertEquals(9 + 9 * ((slots + 8) / 9), MachineGui.size(machine));
        }
    }

    @Test void redstoneIconCannotChargeItselfOrSwapWithHotbar() {
        for (var type : ClickType.values()) {
            var event = click(13, type);
            ItemStack icon = stack(1);
            when(event.getCurrentItem()).thenReturn(icon);
            if (type != ClickType.LEFT && type != ClickType.RIGHT) when(event.getCursor()).thenReturn(icon);
            PowerButton.deposit(player, event, 13, item -> fail("不应使用图标或快捷键充能 " + type));
        }
        verifyNoInteractions(player);
    }

    @Test void cursorChargesPumpImmediatelyAndLeavesUnusedFuel() {
        var config = mock(ConfigManager.class);
        var pumpType = mock(PumpConfig.class);
        when(config.messages()).thenReturn(mock(Messages.class));
        when(config.fuelValue(fuel)).thenReturn(5);
        when(pumpType.chargeCapacity()).thenReturn(100);
        var manager = new PumpManager(null, config);
        var pump = new PumpInstance(key, "water_pump");
        pump.charge(93);
        var event = click(13, ClickType.RIGHT);
        var offered = stack(8);
        var left = stack(8);
        when(offered.clone()).thenReturn(left);
        when(event.getCursor()).thenReturn(offered);
        PowerButton.deposit(player, event, 13, item -> manager.chargeWithFuel(
                player, pump, pumpType, item.getType(), item.getAmount()));
        assertEquals(100, pump.charge());
        verify(left).setAmount(6);
        verify(player).setItemOnCursor(left);
        verify(player, never()).getInventory();
        assertEquals(0, manager.chargeWithFuel(player, pump, pumpType, fuel, 8));
    }

    @Test void shiftClickOnlyConsumesClickedBackpackSlotAndNeverTheCursor() {
        var event = click(30, ClickType.SHIFT_LEFT);
        var inventory = mock(PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        when(event.getClickedInventory()).thenReturn(inventory);
        when(event.getSlot()).thenReturn(12);
        var offered = stack(2);
        var cursor = stack(9);
        when(event.getCurrentItem()).thenReturn(offered);
        when(event.getCursor()).thenReturn(cursor);
        PowerButton.deposit(player, event, 4, item -> {
            assertSame(offered, item);
            return 2;
        });
        verify(inventory).setItem(12, (ItemStack) null);
        verify(player, never()).setItemOnCursor(any());
    }

    @Test void creativeAndRejectedDepositsDoNotTakeItemsAndLargeValuesCannotOverflow() {
        var config = mock(ConfigManager.class);
        var machineType = mock(MachineConfig.class);
        var manager = new MachineManager(null, config);
        var machine = new MachineData(key, "sample", new ItemStack[0], 0, 0, true);
        when(fuel.name()).thenReturn("REDSTONE");
        when(config.messages()).thenReturn(mock(Messages.class));
        when(config.fuelValue(fuel)).thenReturn(1_500_000_000);
        when(machineType.chargeCapacity()).thenReturn(Integer.MAX_VALUE);
        when(machineType.infiniteCharge()).thenReturn(true, false);
        when(config.isBlockedFuel(fuel)).thenReturn(true, false);
        assertEquals(0, manager.chargeWithFuel(player, machine, machineType, fuel, 2));
        assertEquals(0, manager.chargeWithFuel(player, machine, machineType, fuel, 2));
        assertEquals(0, machine.charge());
        when(player.getGameMode()).thenReturn(GameMode.CREATIVE);
        var event = click(4, ClickType.LEFT);
        ItemStack offered = stack(2);
        when(event.getCursor()).thenReturn(offered);
        PowerButton.deposit(player, event, 4, item -> manager.chargeWithFuel(
                player, machine, machineType, item.getType(), item.getAmount()));
        assertEquals(Integer.MAX_VALUE, machine.charge());
        verify(player, never()).setItemOnCursor(any());
    }

    @Test void upgradedLanguageFileShowsNewButtonOnFirstLoad(@TempDir Path dir) throws Exception {
        var plugin = mock(CustomCropsPumpPlugin.class);
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getResource("messages.yml")).thenReturn(getClass().getResourceAsStream("/messages.yml"));
        Files.writeString(dir.resolve("messages.yml"), """
                gui-machine-charge-lore: ["把燃料放进左边的投放槽充能"]
                gui-title: "自定义水泵"
                """);
        var messages = Messages.load(plugin);
        assertEquals("自定义水泵", messages.text("gui-title"));
        assertTrue(messages.text("gui-power-name").contains("动力"));
        var lore = messages.list("gui-power-lore");
        assertEquals("放入红石可补充动力", lore.getLast().replaceAll("&[0-9a-f]", ""));
        assertTrue(lore.stream().noneMatch(line -> line.contains("Shift") || line.contains("立即")));
    }
}
