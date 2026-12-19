package com.liu.ccpump.util;

import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;

/**
 * 用粒子描出机器的实际工作范围：上下边框 + 四条竖边，显示 10 秒。
 *
 * <p>范围本身是长方体，但玩家真正容易看错的是“半径到底包不包括这一行”。
 * 这里只在边界上撒点，不遍历内部，避免一次预览发几百个粒子包。
 */
public final class MachineRangePreview {

    private MachineRangePreview() {
    }

    public static void show(Plugin plugin, Player player, Location center, int radius, int verticalRadius) {
        int horizontal = Math.max(1, radius);
        int vertical = Math.max(0, verticalRadius);
        int step = horizontal > 6 ? 2 : 1;
        new BukkitRunnable() {
            int frames = 0;

            @Override
            public void run() {
                if (frames++ >= 20 || !player.isOnline()) {
                    cancel();
                    return;
                }
                int cx = center.getBlockX();
                int cy = center.getBlockY();
                int cz = center.getBlockZ();
                for (int dy : new int[]{-vertical, vertical + 1}) {
                    for (int dx = -horizontal; dx <= horizontal; dx += step) {
                        edge(player, cx + dx, cy + dy, cz - horizontal);
                        edge(player, cx + dx, cy + dy, cz + horizontal);
                    }
                    for (int dz = -horizontal; dz <= horizontal; dz += step) {
                        edge(player, cx - horizontal, cy + dy, cz + dz);
                        edge(player, cx + horizontal, cy + dy, cz + dz);
                    }
                }
                for (int dy = -vertical; dy <= vertical; dy += step) {
                    edge(player, cx - horizontal, cy + dy, cz - horizontal);
                    edge(player, cx + horizontal, cy + dy, cz - horizontal);
                    edge(player, cx - horizontal, cy + dy, cz + horizontal);
                    edge(player, cx + horizontal, cy + dy, cz + horizontal);
                }
            }
        }.runTaskTimer(plugin, 0L, 10L);
    }

    private static void edge(Player player, int x, int y, int z) {
        player.spawnParticle(Particle.END_ROD, x + 0.5D, y + 0.05D, z + 0.5D, 1, 0.0D, 0.0D, 0.0D, 0.0D);
    }
}
