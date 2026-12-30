package com.liu.ccpump.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConfigLayoutTest {
    @TempDir Path directory;
    private Path file;
    private String template;

    @BeforeEach void loadTemplate() throws IOException {
        file = directory.resolve("config.yml");
        try (var resource = getClass().getResourceAsStream("/config.yml")) {
            assertNotNull(resource);
            template = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void redstoneDefaultsToOneButCustomRatesSurviveMigration() throws Exception {
        String key = "charge.fuels.redstone.amount";
        assertEquals(1, parse(template).getInt(key));
        String migrated = migrate("charge:\n  fuels:\n    redstone:\n      amount: 7\n");
        assertEquals(7, parse(migrated).getInt(key));
    }

    @Test void migratesValuesInTemplateOrderAndReplacesObsoleteComments() throws Exception {
        String result = migrate("""
                # 旧版标题
                tick-interval: 13
                server-extra:
                  label: '生存服 #1: 农场'
                pumps:
                  water_pump:
                    effects:
                      sound: ''
                      volume: 0.75
                    # 旧版容量说明
                    capacity: 87  # 旧版行末说明
                    item: farm:small_pump
                    extra: '007'
                charge:
                  blocked-items:
                    - minecraft:copper_ingot
                    - minecraft:coal
                  fuels:
                    diamond:
                      amount: 777
                performance:
                  async-save: false
                save-interval: 0
                """);
        assertFalse(result.contains("旧版"));
        assertEquals(template.lines().findFirst(), result.lines().findFirst());
        assertTrue(result.contains("# 01  运行与存档"));
        assertTrue(result.contains("# 水泵工作间隔"));
        assertTrue(result.lines().anyMatch(line -> line.contains("capacity: 87") && line.contains("# 水箱容量")));
    }

    @Test void keepsCustomTiersWithoutInjectingFieldsAndRespectsEmptyBlockList() throws Exception {
        String result = migrate("""
                charge:
                  blocked-items: []
                  fuels:
                    extra_fuel: {item: minecraft:coal, amount: 17}
                pumps:
                  pump_2:
                    item: farm:pump_2
                    network:
                      max-pipes: 96
                  pump_3: {item: farm:pump_3, capacity: 400}
                pipes:
                  pipe_2: {item: farm:pipe_2, connections: false}
                  pipe_3:
                    item: farm:pipe_3
                    variant-format: '{item}-{shape}'
                machines:
                  harvester:
                    auto-replant: true
                    crop-blacklist: [farm:corn, farm:rice]
                  harvester_2: {radius: 8, type: harvester, item: farm:harvester_2}
                  sprinkler_2:
                    type: sprinkler
                    item: farm:sprinkler_2
                    water:
                      source:
                        required: false
                """);
        String tier = result.substring(result.indexOf("harvester_2:"), result.indexOf("sprinkler_2:"));
        assertTrue(tier.indexOf("type: harvester") < tier.indexOf("radius: 8"));
        assertTrue(tier.contains("水平半径"));
        assertFalse(tier.contains("cycle:"));
    }

    private String migrate(String original) throws Exception {
        Files.writeString(file, original);
        assertTrue(ConfigLayout.update(file, template));
        assertEquals(original, Files.readString(directory.resolve("config.yml.bak")));
        byte[] first = Files.readAllBytes(file);
        assertFalse(ConfigLayout.update(file, template));
        assertArrayEquals(first, Files.readAllBytes(file));

        String result = new String(first, StandardCharsets.UTF_8);
        var defaults = parse(template);
        var actual = parse(result);
        // 比较完整路径，防止迁移时给自定义等级套用基础设备的字段，改变运行时回退值。
        var expected = values(defaults);
        expected.putAll(values(parse(original)));
        assertEquals(expected, values(actual));
        assertEquals(defaults.getKeys(true).stream().toList(),
                actual.getKeys(true).stream().filter(defaults::contains).toList());
        return result;
    }

    private static Map<String, Object> values(YamlConfiguration config) {
        var values = new LinkedHashMap<>(config.getValues(true));
        values.values().removeIf(ConfigurationSection.class::isInstance);
        return values;
    }

    private static YamlConfiguration parse(String source) throws InvalidConfigurationException {
        var config = new YamlConfiguration();
        config.loadFromString(source);
        return config;
    }

    @Test void invalidYamlNeverOverwritesTheOriginal() throws Exception {
        String broken = "tick-interval: 17\ncharge:\n  blocked-items: [minecraft:coal\n";
        Files.writeString(file, broken);
        assertThrows(InvalidConfigurationException.class, () -> ConfigLayout.update(file, template));
        assertEquals(broken, Files.readString(file));
        assertFalse(Files.exists(directory.resolve("config.yml.bak")));
    }

    @Test void aNewTemplateUpdatesCommentsButKeepsTheFirstBackup() throws Exception {
        String original = "save-interval: 1800\nextra.key: '原样保留'\n";
        Files.writeString(file, original);
        assertTrue(ConfigLayout.update(file, template));
        String next = template.replace("自动保存间隔", "保存周期");
        assertTrue(ConfigLayout.update(file, next));
        String migrated = Files.readString(file);
        assertTrue(migrated.contains("# 保存周期"));
        assertTrue(migrated.contains("extra.key: 原样保留"));
        assertEquals(1800, parse(migrated).getInt("save-interval"));
        assertEquals(original, Files.readString(directory.resolve("config.yml.bak")));
        assertFalse(ConfigLayout.update(file, next));
    }

    @Test void noRewriteForNewInstallOrOnSectionConflict() throws Exception {
        Files.writeString(file, template);
        assertFalse(ConfigLayout.update(file, template));
        for (String invalid : new String[]{"machines: false\n", "pumps:\n  water_pump:\n    capacity: {foo: 3}\n"}) {
            Files.writeString(file, invalid);
            assertThrows(InvalidConfigurationException.class, () -> ConfigLayout.update(file, template));
            assertEquals(invalid, Files.readString(file));
        }
        assertFalse(Files.exists(directory.resolve("config.yml.bak")));
    }
}
