# ChunkSqueeze — Fabric 1.21.1

[简体中文](README_CN.md)

**Lossless compression for Minecraft terrain chunks to reduce world save size.**

ChunkSqueeze is designed for modpacks and long-running worlds. It combines CQS v3 compact region storage, native Zstd-15 compression with region-wide immutable shared dictionaries, lossless heightmap delta encoding, and full backward compatibility with v1/v2 shared state dictionaries and exact section deduplication. It preserves block positions, all block state properties, lighting, biomes, and other mods' NBT data without relying on runtime block registry IDs.

**Version 0.7.0 · Java 21 · Fabric Loader 0.16.10+ · Fabric API 0.102.1+1.21.1**

## Features

- **Compact region storage (CQS v3)**: Uses `.cqs` files with **64-byte** payload alignment (v1/v2 remain 512-byte aligned) to reduce space wasted by vanilla MCA's 4 KiB allocation units.
- **Native Zstd-15 with 64 KiB shared immutable dictionary**: Bundles `zstd-jni:1.5.7-2` via Fabric Loom `include`. Foreground saves persist full standard NBT quickly with `zstd-3`. Once a region reaches 16 active chunks, a background worker samples outside the lock, trains an immutable 64 KiB Zstd dictionary, publishes it atomically, and upgrades remaining chunks to `codec 7` without dictionary write amplification.
- **Lossless heightmap delta encoding**: Compresses standard 9-bit `long[37]` zero-padded `Heightmaps` into `chunksqueeze:heightmaps` (`CSH1`) using ZigZag varints, with a two-stage zero-gain fallback so chunks never grow.
- **Backward compatibility**: Retains full support for legacy MCA and CQS v1/v2 shared state dictionaries and exact section deduplication via in-place decoding.
- **Automatic compaction & fast foreground saves**: Lowers the `compactIfWasteful()` threshold to `max(256 KiB, fileSize / 12)` and compacts automatically after drained background batches; reuses compression buffers, maintains incremental in-memory indexes, and defers `trimTail()` to `flush()`/`close()`.
- **Parallel migration & online upgrade**: Convert existing MCA regions with `/chunksqueeze migrate`, or safely upgrade legacy CQS v1/v2 regions to v3 with `/chunksqueeze upgrade`. Both share the maintenance lock, support progress reporting and safe cancellation, and use crash-safe journals (v1/v2) for deterministic recovery.
- **Integrity checks and failure protection**: Validates payloads, indexes, single-frame boundaries, and file identities, and runs a Zstd native startup self-check. Uses copy-on-write and mirrored commits; storage or linkage errors fail explicitly instead of silently stalling or falling back to empty terrain.
- **Offline conversion tools**: Includes Python tools to convert worlds to compact storage or restore them to standard MCA.

The mod handles terrain chunk storage; entity and POI regions keep their original formats. Actual space savings depend on world contents. Sparse regions with only a few chunks may become larger because of fixed index overhead.

## Administrative Commands

| Command | Purpose | Permission Level |
|---|---|---:|
| `/chunksqueeze status` | View storage statistics, background tasks, and the storage failure lock | 2 |
| `/chunksqueeze migrate` | Start MCA → CQS v3 migration when no players are online | 4 |
| `/chunksqueeze migrate force` | Disconnect online players and start migration maintenance | 4 |
| `/chunksqueeze migrate status` | View migration progress | 4 |
| `/chunksqueeze migrate cancel` | Request safe cancellation, keeping completed migrations | 4 |
| `/chunksqueeze upgrade` | Upgrade legacy CQS v1/v2 regions online to v3 when no players are online | 4 |
| `/chunksqueeze upgrade force` | Disconnect online players and start upgrade maintenance | 4 |
| `/chunksqueeze upgrade status` | View upgrade progress | 4 |
| `/chunksqueeze upgrade cancel` | Request safe cancellation, keeping completed upgrades | 4 |

Migration and upgrade are mutually exclusive and only process terrain regions in dimensions currently loaded by the server. The world is saved before execution. After each region is successfully verified and committed, **its original MCA/MCC files or legacy CQS backups are deleted without an automatic backup**. Keep your own backup. Migration skips regions with no net space savings; upgrade commits v1/v2 format conversions unconditionally (avoiding stuck legacy formats) and skips already up-to-date v3 regions.

In singleplayer, `force` may shut down the integrated server when it disconnects the local player. Use the offline tools to convert singleplayer saves instead.

## Configuration

Configuration file: `config/chunksqueeze.properties` (UTF-8, created on first startup).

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

All five settings are read at startup; restart after editing. `minimumSavingBytes` accepts 0–1048576, `migrationThreads` 0–16, and `backgroundThreads` 0–2. Boolean settings accept `true` or `false`. Invalid values stop startup with a configuration error. Missing keys use the defaults shown above. NeoForge TOML files are not read by this port.

The default configuration is ready to use. Automatic migration concurrency is capped at 8 workers, and background concurrency at 2; both are limited by available CPU resources and maximum JVM heap size. Changes to the background worker setting take effect after a restart. Disabling `compactRegions` only affects the creation of new regions; it does not convert existing CQS files back to MCA.

When a save returns, the complete chunk data has been persisted, but background storage optimization may still be pending. If the queue is full, a region is closed, or the server shuts down, unoptimized data remains in standard NBT form and can be retried when the region is reopened. Internal file fragmentation is reclaimed when a later flush meets the compaction thresholds, so files may not immediately reach their smallest possible size.

## Offline Conversion and Uninstallation

Stop the game or server before running the tools. Python 3.10+ is required. Standard MCA and legacy CQS v1/v2 restoration require **no third-party dependencies**; restoring **CQS v3 Zstd** regions lazily imports Python 3.14+ standard-library `compression.zstd` or the `zstandard` package (`pip install zstandard`). The destination directory must not already exist; the source directory is left unchanged.

Convert a standard MCA world to CQS:

```bash
python -I -X utf8 tools/compact_world.py "D:/original-world" "D:/compact-world"
```

Restore standard MCA files:

```bash
python -I -X utf8 tools/restore_world.py "D:/compact-world" "D:/restored-world"
```

**Export a standard world before uninstalling the mod, downgrading to a version that does not support the current format, or using map editors that only recognize MCA.** Offline conversion to CQS changes the storage layout only; state sharing and section deduplication are applied gradually during subsequent save optimization.

Do not modify world files with external programs while the server is running. If a storage failure occurs, stop the server and investigate. Do not delete owner files or migration journals to bypass protection.

## Validation and Performance

- [0.7.0 changelog and CQS v3 benchmark summary (NeoForge 1.21.1 reference, Chinese)](doc/CHANGELOG_0.7.0.md)
- [Background re-encoding and fixed-sample tests (NeoForge reference)](doc/BACKGROUND_REENCODING_0.6.0_EN.md)
- [ATM10 production server comparison (NeoForge reference)](doc/ATM_BACKGROUND_0.6.0_EN.md)
- [NBT encoding specification](doc/FORMAT.md) · [CQS region format](doc/COMPACT_FORMAT.md)

## License

This project is licensed under the [Mozilla Public License 2.0 (MPL-2.0)](LICENSE).
