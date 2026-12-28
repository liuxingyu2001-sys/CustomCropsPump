package com.liu.ccpump.machine;

import com.liu.ccpump.config.ConfigManager;
import com.liu.ccpump.config.MachineConfig;
import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineCodec;
import com.liu.ccpump.data.MachineData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MachineBufferTest {
    static ItemStack stack(int count) {
        ItemStack item = mock(ItemStack.class);
        AtomicInteger amount = new AtomicInteger(count);
        Material material = mock(Material.class);
        when(item.getType()).thenReturn(material);
        when(item.getMaxStackSize()).thenReturn(64);
        when(item.isSimilar(any(ItemStack.class))).thenReturn(true);
        when(item.getAmount()).thenAnswer(call -> amount.get());
        doAnswer(call -> { amount.set(call.getArgument(0)); return null; }).when(item).setAmount(anyInt());
        when(item.clone()).thenAnswer(call -> stack(amount.get()));
        return item;
    }

    @Test void restartDoesNotTruncateTailBeforeResizing() {
        var extra = stack(17);
        when(extra.serializeAsBytes()).thenReturn(new byte[]{42});
        byte[] bytes = MachineCodec.encode(new ItemStack[]{null, extra}, 2);
        try (var codec = mockStatic(ItemStack.class)) {
            codec.when(() -> ItemStack.deserializeBytes(any(byte[].class))).thenReturn(extra);
            var restored = MachineCodec.decode(bytes, 1);
            assertEquals(2, restored.length);
            assertEquals(17, restored[1].getAmount());
            assertEquals(5, MachineCodec.decode(bytes, 5).length);
            assertEquals(5, MachineCodec.decode(null, 5).length);
        }
    }

    @Test void unloadedWorldKeepsAllItemsUntilTheDropCanBeMade() {
        var cfg = mock(ConfigManager.class);
        var type = mock(MachineConfig.class);
        when(cfg.machine("test")).thenReturn(type);
        when(type.bufferSlots()).thenReturn(2);
        var manager = new MachineManager(null, cfg);
        var key = new BlockKey("farm", 32, 70, 48);
        var data = new MachineData(key, "test", new ItemStack[]{stack(60), stack(17)}, 0, 0, true);
        data.nextTick(10);
        manager.addLoaded(data);
        when(type.bufferSlots()).thenReturn(1);
        try (var bukkit = mockStatic(Bukkit.class)) {
            manager.applyConfig();
            assertEquals(2, data.bufferSlots());
            var world = mock(World.class);
            bukkit.when(() -> Bukkit.getWorld("farm")).thenReturn(world);
            manager.applyConfig();
            assertEquals(2, data.bufferSlots());
            when(world.isChunkLoaded(2, 3)).thenReturn(true);
            manager.applyConfig();
            manager.applyConfig();
            assertEquals(1, data.bufferSlots());
            assertEquals(64, data.buffer()[0].getAmount());
            verify(world).dropItemNaturally(any(Location.class), argThat(item -> item.getAmount() == 13));
        }
    }
}
