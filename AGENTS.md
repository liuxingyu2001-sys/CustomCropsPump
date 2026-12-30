# AGENTS.md

本指南供维护插件时使用。改行为或配置时同步更新中文 [README.md](README.md) 和对应的资源文件。

## 项目一句话

Paper 插件 **CustomCropsPump**：给 CustomCrops 的洒水器自动供水的水泵 + 水管，
外加三台方块农机（收割机 / 洒水机 / 施肥机）。所有设备都是 **CraftEngine 自定义方块**
（有碰撞箱、能挡水），不是实体、也不占用 CustomCrops 的方块状态。

## 环境

- 用 `mvn -v` 确认 Maven 3.9+ 运行在 JDK 25 上。插件编译目标为 Java 21，
  当前 Paper API `26.2.build.121-stable` 使用 Java 25 字节码，JDK 21 无法读取。
- Paper / Leaf，`plugin.yml` 声明 `api-version: '1.21'`。硬依赖 CustomCrops（编译用 3.6.52），
  软依赖 CraftEngine。自带的设备 ID 需要对应的自定义方块资源。
- **不支持 Folia**。Bukkit 世界、物品、界面和管理器状态都在主线程访问，异步存档只写快照。

## 常用命令

| 目的 | 命令 |
| --- | --- |
| 运行 JUnit 5 + Mockito 测试 | `mvn test`，单类可用 `mvn "-Dtest=MachineBufferTest" test` |
| 清理、测试、打包 | `mvn clean package` → `target/Liu-CustomCropsPump-<version>.jar` |
| 重新生成 CraftEngine 资源 | `python tools/generate_pipe_variants.py`（需 PyYAML） |
| 仅构建 | `/mvn` |
| 发布（版本号末位 +1、构建、分发到各服务器） | `/mvnp` |
| 提交并推送 | `/gitp` |

- 版本号只有一个来源：`pom.xml` 的 `<version>`。`plugin.yml`、`craftengine/ccpump/pack.yml`
  里的 `${project.version}` 由 Maven filtering 替换。
- 提交前运行 `mvn clean package`，检查 `target/surefire-reports/`，游戏行为另在测试服验证。
- 依赖缓存齐全时可用 `mvn -o clean package`。首次构建需要访问 Maven Central、
  `repo.papermc.io` 和 `repo.momirealms.net`，下载超时可重试。

## 目录与职责

```
src/main/java/com/liu/ccpump/
  CustomCropsPumpPlugin   启停、重载、方块 ID 注册和任务调度
  block/                  CustomCrops 方块回调，转发放置、破坏和交互，机器拆除前检查归属
    PumpPipeBlock           水泵/水管（机制名 ccpump:pump / ccpump:pipe）
    MachineBlock            三台机器（机制名 ccpump:machine_*）
  manager/PumpManager     放置/破坏/交互、抽水、BFS 管网、补水、水管外观、失效校验
  machine/                机器生命周期与调度
    MachineManager          调度、授权、动力、仓储、掉落认领、补种、延迟清理和统计
    MachineArea             只遍历已加载区块内的工作范围
    MachineBehaviors        将 MachineKind 映射到 behavior/ 下的三个 MachineBehavior 实现
  command/PumpCommand     /ccpump 子命令、权限与 Tab 补全
  gui/                    水泵界面与机器界面（含 Holder / Listener）
  config/                 ConfigLayout 迁移模板，ConfigManager 解析配置，MachineKind 和各设备配置
  data/                   BlockKey、实例对象、SQLite 持久化、仓储编解码
  listener/               右键、洒水器连接、CustomCrops 重载、掉落认领
  util/                   Messages、GuiItems、WaterSources、PackInstaller、MachineRangePreview
src/main/resources/
  config.yml / messages.yml / plugin.yml
  craftengine/ccpump/     自带的 CraftEngine 资源包（pack.yml + items/categories/recipes + 模型 JSON）
src/test/java/com/liu/ccpump/     config/ 配置迁移、gui/ 关闭视图、machine/ 仓储与补种
tools/generate_pipe_variants.py   生成 items.yml / categories.yml / recipes.yml 与全部模型 JSON
```

## 运行时数据流

1. `onEnable` 加载配置，创建数据存储、两个管理器和界面，调用 `DataStore.load()`。
   再注册方块、监听器和命令，安装资源包，调用 `startTasks()`。
2. 水泵按 `tick-interval`（默认 20 tick）运行。机器独立每个服务器 tick 检查 `nextTick`，
   放置和读档时随机错开首轮，工作间隔取各自的 `cycle`。连续 3 次 `no-target` 后可退避，
   打开界面会重置。保留单机异常隔离，避免一台机器打断整轮。
3. `/ccpump reload` 重读配置和消息，重建定时任务，重新注册 ID、安装资源包、清缓存、
   校准水泵并通过 `MachineManager.applyConfig()` 关闭机器界面和调整仓储。此路径不重新读库。
4. `/cc reload` 由 `CustomCropsReloadListener` 在 `MONITOR` 重新注册方块，
   同时调用 `HarvesterBehavior.invalidateCaches()`，避免继续引用重载前的作物配置。

### 存档与线程

- 运行期以管理器的 `Map<BlockKey, ...>` 为准。`plugins/CustomCropsPump/data.db` 在启动时读入，
  保存时在一个 SQLite 事务中清表再批量写入。设备的 `type` 列存配置段名，改名会让旧记录在加载时被跳过。
- `save-interval > 0` 才安排自动保存。默认 `performance.async-save: true`，在主线程
  `takeSnapshot()` 并用 `MachineCodec` 把物品编码成字节，单独的写库线程只接触快照。
  异步模式下 `/ccpump profile` 的存档统计只含主线程抓取和提交快照的耗时。
- `/ccpump save` 调用同步 `save()`。关服先停任务，再 `syncAllViews()` → `flushAsync()` →
  同步 `save()`，避免丢失最后一次点击或被旧快照覆盖。玩家断开时不要强制关界面。
- 新增持久化字段要一起更新建表、补列、读档、同步保存、快照和异步写入。机器除水量、动力、开关和
  仓储外，还保存 `owner`、`owner_name`、`trusted`、`total_actions`、`total_fuel`。

## 方块与交互约束

1. **设备是方块、不是实体**，身份是 `BlockKey(world, x, y, z)`。
   旧版实体收割机已整体删除，`machines` 表按坐标存；检测到旧的 UUID 表会删表重建。
2. **CustomCrops 的 `Registries.BLOCKS` 只增不减**：没有注销 API，改 `item` 后必须重启服务器，
   旧 ID 会保留到重启。重载配置时重复注册要能安全跳过（`warnOccupied` 的逻辑）。
3. **读方块 ID 只用 `ExistenceForm.BLOCK`，绝不用 `ANY`**。
   `ANY` 会把脚下的草/水当成设备 ID，导致记录在 `validate-interval` 后被误删——这是 1.1.0 修过的 bug。
4. **机制名（`type()`）不能和方块 ID 同名**：方块 ID 是“放下去是什么”，机制名是“按什么逻辑处理事件”。
   混用会让重载后自检分不清“自己注册的”和“别人占了这个 ID”。本插件的机制名都在 `ccpump:` 命名空间下。
5. **水泵和农机右键必须在 `LOWEST` 拦并 `setCancelled(true)`**。CraftEngine 的交互事件在
   `HIGHEST` 且 `ignoreCancelled = true`，提前取消还能挡住原版误放置。只认主手，避免处理两次。
   水管右键走 `PumpPipeBlock.onInteract`，手持水管时按点击的面续接。
6. **充能只能走界面**。水泵和农机共用 `PowerButton`，动力图标同时显示余量和接收燃料。
   普通点击只读光标，Shift 点击只读下方背包格，不能把红石图标本身当燃料。施肥机优先接收有效肥料。
   手持红石直接右键方块会触发原版放置，别把充能移回方块交互。
7. **只结算实际工作**。水泵一轮内抽水或供水成功，扣一次动力和耐久。即使水源消失，水箱余水仍可供水。
   机器按成功动作数扣动力，受可用动力和 `max-per-cycle` 共同限制。
8. 延迟一 tick 的主线程任务用于避开放置事件重入（`schedulePipeRefresh`）或等背包操作生效（`syncLater`）。

## 机器归属、界面与仓储

- 新机器记录放置者 UUID。旧记录和右键补登记的无主机器保持公开。使用及玩家拆机走
  `MachineManager.canUse`，普通玩家需 `customcropspump.use`，开启归属检查且有主人时还须是主人或受信者。
  `admin` / `bypass` 可通过归属检查，界面控制按钮另查 `use`。
- `/ccpump trust` 和 `untrust` 由主人或管理员操作。无主机在执行信任命令时归执行者，
  `bypass` 不授予管理他人信任名单的权限。
- **一台机器只允许一个玩家开界面**。开着时以界面为准，工作前 `syncFromView`，产出写入视图。
  暂停自动输出和施肥，补种稍后重试，避免仓储被下一次同步覆盖。自动输出在工作前尝试六面相邻容器。
- `MachineGuiHolder` 绑定原 `MachineData`。延迟回调须检查实例和当前视图，关闭用 `finishView`
  按 holder 身份回写。拆机先同步并关闭界面再掉仓储，晚到的关闭事件不能覆盖新视图。
- `MachineCodec.decode` 对空仓按配置建数组，读旧仓时保留超出新容量的尾部。扩容可立即进行，
  缩容等世界和原区块已加载再合并堆叠并掉落溢出物，不能强加载区块或直接截断数组。

## 农机行为

- `MachineArea` 只扫描已加载区块。行为类按距离处理目标，返回实际成功次数。
  洒水机收到管网补水后 5 秒内跳过本地抽水。施肥优先级非空时，GUI 按物品 ID 限制输入，
  `FertilizerBehavior` 按肥料配置 ID 筛选和排序。
- 收割机按最后一个带模型的阶段判熟。保留成熟作物的点数锁定和巨型变异还原逻辑。
  模拟破坏后若回读仍是同种作物且点数未回落，视为失败，不扣动力和配额。
- 收割前在 `pendingDrops` 按作物坐标登记，8 tick 内由 `MachineDropListener` 认领
  `DropItemActionEvent`，允许同坐标多次掉落。直接入仓，装不下的部分掉在机器旁，避免先落地再争抢。
- 收割后延迟 2 tick 清理生长回写，只处理没有作物状态且 ID 属于该作物阶段或变异结果的方块。
  `auto-replant` 默认关闭，仅对 CustomCrops 生效。开启后第 5 tick 起尝试补种，间隔 2 tick，
  最多尝试 6 次。`ReplantQueue` 按作物位置去重，旧任务不能覆盖新任务或从同坐标的新机器扣种子。

## 管网与水管外观

- **供水**由 `PumpManager.buildNetwork` 沿六个正交方向 BFS，只经水管延伸。上下也能找到取水点。
  CustomCrops 洒水器和洒水机共用终点配额。每周期轮换供水起点，每个终点最多拿 `push-rate`。
- **外观**由 `connectedMask` 计算，水平认水泵、水管、洒水器和用水机器，上下只认水管。
  管网变化时同步维护 `pipesByWorld`、使缓存失效并按需延迟刷新外观。
- `PipeConfig.shapeOf` 只用 4 个形态，节省 CraftEngine 视觉状态。单轴连接（含单端）按轴选
  `straight_ew` / `straight_ns` / `vertical`，无连接或多轴连接用 `cross`。
- 东西与南北必须是两个形态：方块模式没有“旋转”，`placeBlock` 只认方块 ID。
- 形态 ID 由 `variant-format`（默认 `{item}_{shape}`）生成；切换失败要恢复原 ID，别把水管弄丢。
- 掩码位顺序必须和 `PumpManager.DIRECTIONS` 一致：东、西、上、下、南、北。

## CustomCrops API 用法

- 方块注册：`Registries.BLOCKS.register(itemId, AbstractCustomCropsBlock 子类)`。
- 读位置上的方块 ID：`getItemManager().id(location, ExistenceForm.BLOCK)`（失败返回 null，要兜住）。
- 放置方块：`getItemManager().placeBlock(location, itemId)`。
- 造物品 / 探测 ID 是否存在：`getItemManager().build(null, itemId)`（返回 null = 不存在）。
- 先从 `getWorldManager().getWorld(world)` 的 Optional 取出世界，再调 `getLoadedBlockState(pos)`。
  两步都可能为空。
- 洒水器：`instanceof SprinklerBlock`，`config(state)`、`water(state)`、`addWater(...)`、
  `updateBlockAppearance(...)`；`infinite: true` 的洒水器要跳过。

## 资源包与生成脚本

- `tools/generate_pipe_variants.py` 是 **items.yml / categories.yml / recipes.yml 和全部模型 JSON 的源**。
  改模型或配方要改脚本再跑，别手改产物（README 已明确说明）。
- 生成产物是**签入仓库**的，脚本改动后要一起提交重跑后的产物。
- `PackInstaller` 把 jar 内 `craftengine/ccpump/` 复制到 `plugins/CraftEngine/resources/ccpump/`：
  - 先比对插件版本戳 `.ccpump-pack-version`，再检查 `pack.yml` 版本。过期时即使 `overwrite: false` 也会覆盖同名资源。
  - 按清单（`.ccpump-pack-files`）只清理自己写过的陈旧文件，玩家自加的文件不碰；
  - 新增/改名资源文件时，开发环境兜底清单 `listResources()` 也要同步，否则跑源码调试时会漏装。
- `plugin.yml` 与 `pack.yml` 是 filtering 资源，其余资源不过滤。

## 配置约定

- 启动和重载先走 `ConfigManager.updateLayout()` → `ConfigLayout.update()`。模板提供顺序、中文说明和
  缺失的默认项，已有值和未知字段保留。自定义设备只借用同类字段顺序与说明，不能注入基础款的数值。
  旧 `harvesters` 段按扩展字段保留，实际农机配置仍读 `machines`。
- 严格解析并回读核对旧值，首次改写前备份 `config.yml.bak`，同目录临时文件原子替换。重载失败时保留
  原管理器状态。启动失败须在加载数据库前停用，避免用空映射覆盖存档。配置未变时不重写。
- 列表说明写在键上方，Paper 保存会丢列表行末注释。`messages.yml` 仍由 `Messages.load()` 独立补缺键。
- 配置按运行、资源包、燃料、供水、水管、归属、农机分区。新增选项时同步配置解析、默认值、中文注释和 README。
  仅整理布局时保留完整键路径、值类型和默认值，尤其别改已有设备的配置段名。
- 同行为加等级可复制配置并提供独立方块 ID。新增行为需扩展 `config/MachineKind`、实现 `MachineBehavior`、
  在 `MachineBehaviors` 登记，并核对 `ConfigManager` 的解析与兜底、`MachineManager.idleReason` 和 GUI 分支。
- 所有玩家可见文本放 `messages.yml`，代码里只出现 key；占位符是成对的 varargs
  （`send(player, key, "water", "3", "capacity", "12")`）。
- 默认值陷阱：配置里的 `0` 常表示“关闭”（`charge-capacity: 0` = 无限动力，`durability: 0` = 不限）。

## 代码风格

- 注释是**中文、解释“为什么”**（尤其是踩过的坑），这是本仓库最重要的资产；改逻辑时顺手维护。
- Java 21：`record` 配置对象、switch 表达式、text block 建表 SQL。
- 类基本是 `final class` + 构造注入 `plugin` / `config`；不用静态单例。
- Paper API、CustomCrops、sqlite-jdbc 用 `provided`，驱动由 Paper 按 `plugin.yml` 的 `libraries` 下载。
  JUnit 和 Mockito 仅限 `test`。**不要新增会打进 jar 的依赖**。

## 改动后的自检清单

1. `mvn clean package` 通过。现有测试覆盖配置迁移、仓储编解码与缩容、关闭视图、补种队列和空仓输出。
2. 改过 `plugin.yml` / `pack.yml` 时确认 jar 里 `${project.version}` 已替换；
3. 新增方块 ID 时确认 CraftEngine 包里真有，且 `PackInstaller` 兜底清单同步；
4. 改配置项时同步 `config.yml` 注释与 README 的配置表；
5. 碰 CustomCrops 注册/事件时，确认 `/cc reload` 后仍能自愈（重载后重新注册、右键自愈登记）。

## 已知限制

- 爆炸、WorldEdit 等绕过拆机流程后，已加载区块内的失效记录会被定期清理，**仓储物品会一起丢失**。
- 缺世界时机器跳过校验。泵管按世界名累计查询失败，每满 5 次清理当前记录并重置，单轮可能累计多次。
- 拆机器时仓储会掉落，但**动力和水量不保留**（与水泵一致）。
