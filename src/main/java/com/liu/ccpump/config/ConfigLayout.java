package com.liu.ccpump.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.Objects;

/** 用随包模板决定顺序和说明，磁盘配置决定已有值。仅处理 config.yml。 */
final class ConfigLayout {
    private ConfigLayout() {
    }

    static boolean update(Path file, String template) throws IOException, InvalidConfigurationException {
        String original = Files.readString(file);
        // 静态 loadConfiguration 遇到语法错误会返回空配置，再保存就会把服主的配置整份覆盖。
        YamlConfiguration current = parse(original);
        if (original.equals(template)) {
            return false;
        }
        YamlConfiguration defaults = parse(template);
        YamlConfiguration result = newConfig();
        result.options().setHeader(defaults.options().getHeader());
        result.options().setFooter(current.options().getFooter());
        merge(result, defaults, current, true);

        String updated = result.saveToString();
        // Paper 会重新缩进列表、收紧注释间距。忽略纯排版差异，避免重载时反复改写文件。
        if (updated.equals(original) || updated.equals(current.saveToString())) {
            return false;
        }
        YamlConfiguration verified = parse(updated);
        for (var entry : current.getValues(true).entrySet()) {
            Object value = entry.getValue();
            String key = entry.getKey();
            if (value instanceof ConfigurationSection ? !verified.isConfigurationSection(key)
                    : !Objects.equals(value, verified.get(key))) {
                throw new InvalidConfigurationException("迁移后配置值不一致，已停止写入：" + key.replace('\0', '.'));
            }
        }

        // 首次迁移保留原文，方便取回自写注释。先完整写好同目录临时文件，再原子替换。
        Path backup = file.resolveSibling("config.yml.bak");
        if (Files.notExists(backup)) {
            Files.copy(file, backup);
        } else if (!Files.isRegularFile(backup)) {
            throw new IOException("无法使用备份文件 " + backup);
        }
        Path destination = file.toRealPath();
        Path temp = Files.createTempFile(destination.getParent(), "ccpump-", ".tmp");
        try {
            // 保持原配置的访问权限，便于服务器管理员继续用原账号维护。
            Files.copy(destination, temp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            Files.writeString(temp, updated);
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        return true;
    }

    private static YamlConfiguration newConfig() {
        YamlConfiguration config = new YamlConfiguration();
        // 迁移只按层遍历。自定义键中的点号必须原样保留，不能展开成多级路径。
        config.options().pathSeparator('\0');
        return config;
    }

    private static YamlConfiguration parse(String text) throws InvalidConfigurationException {
        YamlConfiguration config = newConfig();
        config.loadFromString(text);
        return config;
    }

    private static void merge(ConfigurationSection out, ConfigurationSection layout,
                              ConfigurationSection old, boolean fillDefaults) throws InvalidConfigurationException {
        var keys = new LinkedHashSet<String>();
        if (layout != null) keys.addAll(layout.getKeys(false));
        if (old != null) keys.addAll(old.getKeys(false));
        for (String key : keys) {
            boolean known = layout != null && layout.contains(key);
            boolean present = old != null && old.contains(key);
            if (!present && !fillDefaults) continue;

            Object value = present ? old.get(key) : layout.get(key);
            if (known && present && layout.isConfigurationSection(key) != old.isConfigurationSection(key)) {
                String path = old == old.getRoot() ? key : old.getCurrentPath().replace('\0', '.') + "." + key;
                throw new InvalidConfigurationException("配置段与单项类型冲突：" + path);
            }
            if (value instanceof ConfigurationSection) {
                ConfigurationSection previous = present ? old.getConfigurationSection(key) : null;
                ConfigurationSection model = known ? layout.getConfigurationSection(key)
                        : deviceLayout(layout, previous);
                // 自定义设备只借用同类型的字段顺序和中文说明。补入基础款的数值会改变它的运行时默认值。
                merge(out.createSection(key), model, previous, fillDefaults && known);
            } else {
                out.set(key, value);
            }
            ConfigurationSection comments = known ? layout : old;
            out.setComments(key, comments.getComments(key));
            out.setInlineComments(key, comments.getInlineComments(key));
        }
    }

    private static ConfigurationSection deviceLayout(ConfigurationSection group, ConfigurationSection device) {
        if (group == null || group.getParent() != group.getRoot()) return null;
        if ("pumps".equals(group.getName())) return group.getConfigurationSection("water_pump");
        if ("pipes".equals(group.getName())) return group.getConfigurationSection("water_pipe");
        if ("machines".equals(group.getName())) {
            String type = device.getString("type", "").trim();
            for (String key : group.getKeys(false)) {
                ConfigurationSection model = group.getConfigurationSection(key);
                if (model != null && type.equalsIgnoreCase(model.getString("type"))) return model;
            }
        }
        return null;
    }
}
