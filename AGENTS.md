# AGENTS.md

给在本仓库里干活的 AI / 协作者：项目是什么、命令怎么跑、哪些约束一碰就炸。
用户文档在 [README.md](README.md)（中文，写得比代码还细），改行为时同步更新它。

## 项目一句话

Paper 插件 **CustomCropsPump**：给 CustomCrops 的洒水器自动供水的水泵 + 水管，
外加三台方块农机（收割机 / 洒水机 / 施肥机）。所有设备都是 **CraftEngine 自定义方块**
（有碰撞箱、能挡水），不是实体、也不占用 CustomCrops 的方块状态。

## 环境

- Java 21+（`pom.xml` 里 `maven.compiler.release=21`；本机 Maven 跑在 JDK 25 上也能编）
- Maven 3.9+
- 运行期：Paper / Leaf 1.21+，依赖 CustomCrops 3.6.x，CraftEngine 可选
- **不支持 Folia**：所有逻辑都假设在主线程跑，别写 `runTaskAsynchronously` 之外的线程假设

## 常用命令

| 目的 | 命令 |
| --- | --- |
| 构建（唯一的自动校验） | `mvn clean package` → `target/Liu-CustomCropsPump-<version>.jar` |
| 只编一次看产物 | `/mvn` |
| 发布（版本号末位 +1、构建、分发到各服务器） | `/mvnp` |
| 提交并推送 | `/gitp` |

- 版本号只有一个来源：`pom.xml` 的 `<version>`。`plugin.yml`、`craftengine/ccpump/pack.yml`
  里的 `${project.version}` 由 Maven filtering 替换。
- **没有单元测试**。`mvn clean package` 编译通过是提交前的最低要求；真实行为要进服务器验。
- 构建产物名由 `finalName` 决定：`Liu-${artifactId}-${version}`。
- 依赖全部来自 `~/.m2` 缓存；首次（或清过缓存）构建要从
  `repo.papermc.io` 和 `repo.momirealms.net` 下载，后者在国内很慢，**偶尔会超时导致
  BUILD FAILURE**——重跑一次即可，不是代码问题。`mvn -o` 可在缓存齐全后离线构建。

## 目录与职责

```
src/main/java/com/liu/ccpump/
  CustomCropsPumpPlugin   入口：配置 → 数据 → 管理器 → 方块 ID 注册 → 监听器 → 命令 → 资源包 → 定时任务
  block/                  CustomCrops 方块接入层，只转发事件，不含业务逻辑
    PumpPipeBlock           水泵/水管（机制名 ccpump:pump / ccpump:pipe）
    MachineBlock            三台机器（机制名 ccpump:machine_*）
  manager/PumpManager     放置/破坏/交互、抽水、BFS 管网、补水、水管外观、失效校验
  machine/                机器生命周期与调度
    MachineManager          周期调度、动力扣减、仓储、掉落捕获、校验、持久化入口
    MachineKind             机器种类枚举（harvester / sprinkler / fertilizer）
    MachineConfig           解析后的机器配置（record）
    behavior/*Behavior      每周期“干什么”：收割 / 洒水 / 施肥
  gui/                    水泵界面与机器界面（含 Holder / Listener）
  config/                 config.yml / messages.yml 读取与缓存
  data/                   BlockKey、实例对象、SQLite 持久化、仓储编解码
  listener/               右键、洒水器连接、CustomCrops 重载、掉落认领
  util/                   Messages、GuiItems、WaterSources、PackInstaller
src/main/resources/
  config.yml / messages.yml / plugin.yml
  craftengine/ccpump/     自带的 CraftEngine 资源包（pack.yml + items/categories/recipes + 模型 JSON）
tools/generate_pipe_variants.py   生成 items.yml / categories.yml / recipes.yml 与全部模型 JSON
```

## 运行时数据流

1. `onEnable`：`saveDefaultConfig` → `ConfigManager.load()`（补写缺失键）→ `DataStore.load()`
   读入内存 → `registerBlockIds()` 把 item ID 注册进 CustomCrops 的 `Registries.BLOCKS`
   → 注册监听器/命令 → `PackInstaller.install()` → 启动 tick 与 save 两个任务。
2. tick 任务（间隔 `tick-interval`，默认 20 tick）：`pumpManager.tick()` + `machineManager.tick()`。
3. 保存任务（间隔 `save-interval`）+ `onDisable`：`dataStore.save()`。
4. 放置/破坏走 CustomCrops 回调 → `block/*` → `PumpManager` / `MachineManager`；
   右键在 `LOWEST` 由 `*InteractListener` 拦下。

运行期**内存里的 `Map<BlockKey, ...>` 才是真源**，数据库只在启动读一次、定时整体落库。

## 关键约束（都有血泪史，改动前先看原因）

1. **设备是方块、不是实体**，身份是 `BlockKey(world, x, y, z)`。
   旧版实体收割机已整体删除，`machines` 表按坐标存；检测到旧的 UUID 表会删表重建。
2. **CustomCrops 的 `Registries.BLOCKS` 只增不减**：没有注销 API，改 `item` 后必须重启服务器，
   旧 ID 会保留到重启。重载配置时重复注册要能安全跳过（`warnOccupied` 的逻辑）。
3. **读方块 ID 只用 `ExistenceForm.BLOCK`，绝不用 `ANY`**。
   `ANY` 会把脚下的草/水当成设备 ID，导致记录在 `validate-interval` 后被误删——这是 1.1.0 修过的 bug。
4. **机制名（`type()`）不能和方块 ID 同名**：方块 ID 是“放下去是什么”，机制名是“按什么逻辑处理事件”。
   混用会让重载后自检分不清“自己注册的”和“别人占了这个 ID”。本插件的机制名都在 `ccpump:` 命名空间下。
5. **右键必须在 `LOWEST` 拦并 `setCancelled(true)`**：CraftEngine 的交互事件在 `HIGHEST` 且
   `ignoreCancelled = true`，中间任何插件取消就轮不到；取消同时挡住原版“把手里的方块摆到旁边”。
   只认主手（客户端会同时发主手和副手两个包）。
6. **充能只能走界面**：水泵变成方块后，手持红石右键会被原版优先摆到相邻位置，充能分支轮不到。
7. **动力/耐久只在“真的干活”时扣**：空转、停机、没水源、目标已满都不掉。
8. **所有管理器方法都在主线程调用**，`plugin.getServer().getScheduler().runTask(...)` 只用于
   “延迟一 tick 避免在放置事件里重入”（例如 `schedulePipeRefresh`）。
9. **机器仓储格数必须按当前配置初始化**：数据库里 `buffer` 为 NULL 时要用 `bufferSlots` 长度的数组，
   否则机器永远存不进东西；配置改小后溢出物品掉在原地，不能静默丢。
10. **同一台机器只允许一个玩家开界面**（多人同时开会让仓储刷物品）；
    界面开着时以界面为准（`gui.syncFromView` 在每周期工作前把界面内容写回机器）。
11. **收割掉落不落地**：收割前用 `pendingDrops` 按作物坐标登记归属，`DropItemActionEvent`
    在 8 tick 内按坐标认领；别改成“先掉地上再吸”，会有竞态、一地掉落物、多台机器抢。
12. 循环里对单台设备 `try/catch`，一台机器炸掉不能拖垮整轮 tick。

## 管网与水管外观

- 连接规则：6 方向（上下左右前后），斜角不算。
- 水平方向（东西南北）：水泵、水管、CustomCrops 洒水器、本插件洒水机互相连通。
- 垂直方向（上下）：**只认水管**，因此竖管自成一路，不会和平面管网串起来。
- 洒水器是终点，不能继续延伸；洒水机是取水点也是终点；收割机/施肥机不参与管网。
- 外观只区分 4 种形态（不是 64 种组合，避免耗尽 CraftEngine 的视觉状态槽位）：
  `straight_ew` / `straight_ns` / `vertical` / `cross`。端点、拐角、T 形、十字都用 `cross`。
- 东西与南北必须是两个形态：方块模式没有“旋转”，`placeBlock` 只认方块 ID。
- 形态 ID 由 `variant-format`（默认 `{item}_{shape}`）生成；切换失败要恢复原 ID，别把水管弄丢。
- 掩码位顺序必须和 `PumpManager.DIRECTIONS` 一致：东、西、上、下、南、北。

## CustomCrops API 用法

- 方块注册：`Registries.BLOCKS.register(itemId, AbstractCustomCropsBlock 子类)`。
- 读位置上的方块 ID：`getItemManager().id(location, ExistenceForm.BLOCK)`（失败返回 null，要兜住）。
- 放置方块：`getItemManager().placeBlock(location, itemId)`。
- 造物品 / 探测 ID 是否存在：`getItemManager().build(null, itemId)`（返回 null = 不存在）。
- 读 CustomCrops 方块状态：`getWorldManager().getWorld(world).getLoadedBlockState(Pos3)`。
- 洒水器：`instanceof SprinklerBlock`，`config(state)`、`water(state)`、`addWater(...)`、
  `updateBlockAppearance(...)`；`infinite: true` 的洒水器要跳过。
- `/cc reload` 会清空注册表：`CustomCropsReloadListener` 在 `MONITOR` 重新注册。

## 资源包与生成脚本

- `tools/generate_pipe_variants.py` 是 **items.yml / categories.yml / recipes.yml 和全部模型 JSON 的源**。
  改模型或配方要改脚本再跑，别手改产物（README 已明确说明）。
- 生成产物是**签入仓库**的，脚本改动后要一起提交重跑后的产物。
- `PackInstaller` 把 jar 内 `craftengine/ccpump/` 复制到 `plugins/CraftEngine/resources/ccpump/`：
  - 判定过期看**插件版本**戳（`.ccpump-pack-version`），不是 `pack.yml` 的 `version`；
  - 按清单（`.ccpump-pack-files`）只清理自己写过的陈旧文件，玩家自加的文件不碰；
  - 新增/改名资源文件时，开发环境兜底清单 `listResources()` 也要同步，否则跑源码调试时会漏装。
- `plugin.yml` 与 `pack.yml` 是 filtering 资源，其余资源不过滤。

## 配置约定

- `config.yml` 缺键会被 `mergeDefaults()` 自动补写到磁盘（以 jar 内文件为默认值，已有值保留）。
  新增配置项只需改 `src/main/resources/config.yml`，老服务器升级后自然获得。
- 加一台新机器：`MachineKind` 加枚举 + 一个 `MachineBehavior` 实现 + 配置里复制一段，
  其余（方块、界面、持久化、充能）自动复用。只要行为不变，加等级/换皮不需要改代码。
- 所有玩家可见文本放 `messages.yml`，代码里只出现 key；占位符是成对的 varargs
  （`send(player, key, "water", "3", "capacity", "12")`）。
- 默认值陷阱：配置里的 `0` 常表示“关闭”（`charge-capacity: 0` = 无限动力，`durability: 0` = 不限）。

## 代码风格

- 注释是**中文、解释“为什么”**（尤其是踩过的坑），这是本仓库最重要的资产；改逻辑时顺手维护。
- Java 21：`record` 配置对象、switch 表达式、text block 建表 SQL。
- 类基本是 `final class` + 构造注入 `plugin` / `config`；不用静态单例。
- 依赖全部 `provided`，只允许 Paper API + CustomCrops API（+ 由 Paper 运行期下载的 sqlite-jdbc），
   **不要新增会打进 jar 的依赖**。

## 改动后的自检清单

1. `mvn clean package` 通过；
2. 改过 `plugin.yml` / `pack.yml` 时确认 jar 里 `${project.version}` 已替换；
3. 新增方块 ID 时确认 CraftEngine 包里真有，且 `PackInstaller` 兜底清单同步；
4. 改配置项时同步 `config.yml` 注释与 README 的配置表；
5. 碰 CustomCrops 注册/事件时，确认 `/cc reload` 后仍能自愈（重载后重新注册、右键自愈登记）。

## 已知限制

- 非玩家方式（爆炸、WorldEdit）移除的设备，记录会在 `validate-interval` 内被清理，
  **机器仓储里的物品会一起丢**——已知限制，不是新 bug。
- 世界连续 5 次校验都取不到才认定“世界已删”并清记录，避免临时未加载的世界被误清。
- 拆机器时仓储会掉落，但**动力和水量不保留**（与水泵一致）。
- 收割机不自动补种：作物收走即从田里消失，种子在掉落里，由玩家决定。
