# ChunkSqueeze — Fabric 1.21.1

**无损压缩 Minecraft 地形区块，减少世界存档占用。**

ChunkSqueeze 面向模组整合包和长期运行的世界，通过 CQS v3 紧凑区域存储、原生 Zstd-15 区域共享字典、高度图无损差分编码（以及对旧 v1/v2 区域共享方块状态字典与完整区段去重的完整兼容），减少重复数据与磁盘分配浪费。保留方块位置、完整属性、光照、生物群系及其他模组的 NBT 数据，不依赖运行时方块注册表编号。

**版本 0.7.0 · Java 21 · Fabric Loader 0.16.10+ · Fabric API 0.102.1+1.21.1**

## 主要功能

- **紧凑区域存储（CQS v3）**：v3 `.cqs` 文件使用 **64 字节**载荷对齐（v1/v2 保持 512 字节），进一步减少原版 MCA 4 KiB 分配单元产生的文件尾部与对齐浪费。
- **原生 Zstd-15 + 64 KiB 区域共享不可变字典**：内置 `zstd-jni:1.5.7-2`（Fabric Loom `include` 内嵌）。前台先以 `zstd-3` 快速持久化完整 NBT；活跃区块达到 16 个后，后台锁外采样训练 64 KiB 不可变 Zstd 字典并原子发布，随后异步升级其余区块为 `codec 7`（无字典写放大）。
- **高度图无损差分编码**：对符合规范且高位零填充的 `Heightmaps` 执行 `chunksqueeze:heightmaps`（`CSH1`）ZigZag 差分编码，配合两阶段零收益回退确保体积只减不增。
- **旧格式完整兼容**：保留对 CQS v1/v2 区域共享状态字典与完整区段精确去重的只读/就地解码与兼容写入，不破坏既有存档。
- **自动碎片回收与前台保存优化**：`compactIfWasteful()` 门槛下调至 `max(256 KiB, fileSize / 12)` 并在后台批次排空后自动整理；前台采用缓冲复用、增量内存索引与延迟 `trimTail()` 裁尾，单块堆分配显著降低。
- **并发迁移与在线升级**：通过 `/chunksqueeze migrate` 将已有 MCA 转换为 CQS v3，或使用 `/chunksqueeze upgrade` 将旧版 CQS v1/v2 安全无损升级为 v3；两者共用维护锁、支持进度查询与安全取消，且基于崩溃安全日志（Journal v1/v2）确保断电可恢复。
- **完整性检查与故障保护**：校验载荷、索引、单帧边界与文件身份，启动时自检 Zstd 原生库可用性；使用写时复制与镜像提交，遇到存储或链接故障时显式报错并拒绝继续写入或回退为空地形。
- **离线转换工具**：附带 Python 工具，可将世界转换为紧凑存储，或还原为标准 MCA。

模组处理地形区块存储，实体和 POI 区域保持原格式。实际空间收益取决于世界内容；只有少量区块的稀疏区域可能因固定索引开销而变大。

## 管理指令

| 指令 | 功能 | 权限等级 |
|---|---|---:|
| `/chunksqueeze status` | 查看存储统计、后台任务与故障锁状态 | 2 |
| `/chunksqueeze migrate` | 无人在线时开始 MCA → CQS v3 迁移 | 4 |
| `/chunksqueeze migrate force` | 断开在线玩家并开始迁移维护 | 4 |
| `/chunksqueeze migrate status` | 查看迁移进度 | 4 |
| `/chunksqueeze migrate cancel` | 请求安全取消，保留已完成的迁移 | 4 |
| `/chunksqueeze upgrade` | 无人在线时将旧 CQS v1/v2 在线无损升级为 v3 | 4 |
| `/chunksqueeze upgrade force` | 断开在线玩家并开始升级维护 | 4 |
| `/chunksqueeze upgrade status` | 查看升级进度 | 4 |
| `/chunksqueeze upgrade cancel` | 请求安全取消，保留已完成的升级 | 4 |

迁移与升级互斥，均只处理当前服务器已加载维度的地形区域。操作前会保存世界；每个区域校验并提交成功后，**删除该区域的原 MCA/MCC 或旧 CQS 备份，不保留自动备份**，请自行备份。迁移对无净空间收益的区域会跳过；升级对 v1/v2 格式转换会无条件提交（确保不滞留旧格式），已达标的 v3 区域直接跳过。

单人游戏中，`force` 断开本地玩家可能导致整合服务器关闭，建议使用离线工具转换单人存档。

## 配置

配置文件：`config/chunksqueeze.properties`，UTF-8，首次启动自动生成。

```properties
# Minimum compressed bytes saved per chunk.
minimumSavingBytes=128
# Only encode chunks that save an allocation unit.
requireSectorSaving=true
# Use compact files for new regions.
compactRegions=true
# Migration workers. 0 = auto; bounded by CPU and heap.
migrationThreads=0
# Background workers. 0 = auto; up to 2.
backgroundThreads=0
```

五个配置项均在启动时读取，编辑后需要重启。`minimumSavingBytes` 范围 0–1048576，`migrationThreads` 范围 0–16，`backgroundThreads` 范围 0–2；布尔项接受 `true` 或 `false`。非法值会报配置错误并阻止启动，缺少的键使用上述默认值。本版不读取 NeoForge TOML 配置。

默认配置即可使用。迁移线程自动模式最多 8 个，后台线程最多 2 个，均受 CPU 和最大堆限制。后台线程配置在重启后生效。关闭 `compactRegions` 只影响新区域的创建，不会让已有 CQS 切回 MCA。

保存返回时，完整区块数据已经落盘，但不代表后台空间优化已完成。队列饱和、区域关闭或停服时，尚未优化的数据会保持普通 NBT，之后可在区域重开时重新尝试。文件内部碎片按后续 flush 的门槛整理，不保证立即达到最紧凑体积。

## 离线转换与卸载

停止游戏或服务端，使用 Python 3.10+ 执行工具。导出标准 MCA 与旧 CQS v1/v2 区域**不需要第三方依赖**；导出 **CQS v3 Zstd** 区域时，`restore_world.py` 会按优先级懒加载 Python 3.14+ 标准库 `compression.zstd` 或第三方包 `zstandard`（`pip install zstandard`）。目标目录必须不存在，源目录保持不变。

将标准 MCA 世界转换为 CQS：

```bash
python -I -X utf8 tools/compact_world.py "D:/原世界" "D:/紧凑世界"
```

还原为标准 MCA：

```bash
python -I -X utf8 tools/restore_world.py "D:/紧凑世界" "D:/标准世界"
```

**卸载模组、降级到不支持当前格式的版本，或使用只识别 MCA 的地图编辑器前，必须先导出标准世界。** 离线转换只改变存储布局，状态共享和区段去重会在后续保存优化时逐步采用。

运行期间不要用外部程序修改世界文件。遇到存储故障时应停服排查，不要删除 owner 或迁移日志来绕过保护。

## 验证与性能

- [0.7.0 更新日志与 CQS v3 实测摘要（NeoForge 1.21.1 同源对照）](doc/CHANGELOG_0.7.0.md)
- [后台重编码与固定样本测试（NeoForge 历史数据）](doc/BACKGROUND_REENCODING_0.6.0.md)
- [ATM10 正式服务端对照（NeoForge 历史数据）](doc/ATM_BACKGROUND_0.6.0.md)
- [NBT 编码规范](doc/FORMAT.md) · [CQS 区域格式](doc/COMPACT_FORMAT.md)

## 许可证

本项目采用 [Mozilla Public License 2.0（MPL-2.0）](LICENSE)。
