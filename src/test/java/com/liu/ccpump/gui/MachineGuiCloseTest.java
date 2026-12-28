package com.liu.ccpump.gui;

import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineData;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MachineGuiCloseTest {
    private final MachineGui gui = new MachineGui(null);
    private final UUID id = UUID.randomUUID();
    private final BlockKey key = new BlockKey("farm", 0, 60, 0);

    @SuppressWarnings("unchecked")
    private MachineGuiHolder open() throws Exception {
        var machine = new MachineData(key, "test", new ItemStack[1], 0, 0, true);
        var holder = new MachineGuiHolder(machine);
        var inventory = mock(Inventory.class);
        when(inventory.getSize()).thenReturn(27);
        holder.inventory(inventory);
        var field = MachineGui.class.getDeclaredField("viewers");
        field.setAccessible(true);
        ((Map<UUID, MachineGuiHolder>) field.get(gui)).put(id, holder);
        return holder;
    }

    @Test void takingLastItemBeforeBreakCannotDropItAgain() throws Exception {
        var holder = open();
        holder.machine().buffer()[0] = mock(ItemStack.class);
        try (var ignored = mockStatic(Bukkit.class)) {
            gui.closeViewers(key);
        }
        assertNull(holder.machine().buffer()[0]);
        assertFalse(gui.hasViewer(key));
    }

    @Test void finalClickIsSavedAndLateCloseCannotRemoveNewView() throws Exception {
        var old = open();
        var holder = open();
        gui.finishView(id, old);
        assertTrue(gui.hasViewer(key));
        var item = mock(ItemStack.class);
        var saved = mock(ItemStack.class);
        var type = mock(Material.class);
        when(item.getType()).thenReturn(type);
        when(item.clone()).thenReturn(saved);
        when(holder.getInventory().getItem(MachineGui.BUFFER_START)).thenReturn(item);
        gui.syncAllViews();
        assertSame(saved, holder.machine().buffer()[0]);
        assertNull(old.machine().buffer()[0]);
        try (var ignored = mockStatic(Bukkit.class)) {
            gui.closeAll();
        }
        assertFalse(gui.hasViewer(key));
        holder.machine().buffer()[0] = null;
        gui.finishView(id, holder);
        assertNull(holder.machine().buffer()[0]);
    }
}
