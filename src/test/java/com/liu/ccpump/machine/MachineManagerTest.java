package com.liu.ccpump.machine;

import com.liu.ccpump.data.BlockKey;
import com.liu.ccpump.data.MachineData;
import com.liu.ccpump.machine.MachineManager.PendingReplant;
import com.liu.ccpump.machine.MachineManager.ReplantQueue;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class MachineManagerTest {
    @Test void duplicateMovesToBackAndStaleRetriesDoNotReplaceNewWork() {
        var queue = new ReplantQueue();
        var one = new BlockKey("farm", 1, 2, 3);
        var two = new BlockKey("farm", 2, 2, 3);
        var machine = new MachineData(one, "harvester", null, 0, 0, true);
        var first = new PendingReplant(machine, one, "corn", List.of(), 5, 0);
        var second = new PendingReplant(machine, two, "corn", List.of(), 5, 0);
        queue.schedule(first);
        queue.schedule(second);
        queue.schedule(first);
        assertTrue(queue.due(4).isEmpty());
        assertEquals(List.of(second, first), queue.due(5));
        assertTrue(queue.take(second));
        queue.retry(second.retry(7));
        assertEquals(List.of(first), queue.due(6));
        var next = new PendingReplant(machine, one, "rice", List.of(), 10, 0);
        queue.schedule(next);
        assertFalse(queue.take(first));
        queue.retry(first.retry(7));
        assertEquals(List.of(second.retry(7), next), queue.due(10));
    }

    @Test void replacementMachineAndIdenticalRescheduleInvalidateOldCallbacks() {
        var key = new BlockKey("farm", 1, 2, 3);
        var old = new MachineData(key, "harvester", null, 0, 0, true);
        var replacement = new MachineData(key, "harvester", null, 0, 0, true);
        var pending = new PendingReplant(old, key, "corn", List.of(), 5, 0);
        assertTrue(pending.isCurrent(java.util.Map.of(key, old)));
        assertFalse(pending.isCurrent(java.util.Map.of()));
        assertFalse(pending.retry(7).isCurrent(java.util.Map.of(key, replacement)));
        var queue = new ReplantQueue();
        queue.schedule(pending);
        var next = new PendingReplant(old, key, "corn", List.of(), 5, 0);
        queue.schedule(next);
        assertFalse(queue.take(pending));
        assertTrue(queue.take(next));
        assertFalse(queue.take(next));
    }

    @Test void emptyBufferSkipsOutput() {
        assertFalse(MachineManager.hasOutput(new ItemStack[0]));
        assertFalse(MachineManager.hasOutput(new ItemStack[54]));
    }
}
