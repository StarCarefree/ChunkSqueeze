package cn.star.chunksqueeze.storage;

import cn.star.chunksqueeze.codec.ZstdDictionary;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.zip.CRC32;

public final class CompactRegion implements AutoCloseable {
    public static final int UNIT = 512;
    public static final int PAGE_BYTES = 512;
    public static final int V3_UNIT = 64;
    public static final int LATEST_VERSION = 3;
    public static final int CODEC_ZSTD = 6;
    public static final int CODEC_ZSTD_DICT = 7;
    public static final int DICT_CODEC_STATES = 2;
    public static final int DICT_CODEC_ZSTD = 6;
    public static final int TABLE_BYTES = 1024 * 32;
    public static final int DATA_START = 3 * PAGE_BYTES + 2 * TABLE_BYTES;
    public static final int MAX_PAYLOAD = 128 * 1024 * 1024;
    public static final int MAX_DICTIONARY = 16 * 1024 * 1024;
    public static final int MAX_ZSTD_DICTIONARY = ZstdDictionary.MAX_COMPRESSED_DICT_BYTES;
    private static final long PREALLOC_STEP = 256L * 1024;
    private static final byte[] ZERO_BYTE = new byte[1];
    private static final byte[] HEADER_MAGIC = ascii("CSQREG01");
    private static final byte[] OWNER_MAGIC = ascii("CSQOWN01");
    private static final byte[] COMMIT_MAGIC = ascii("CSQCMT01");

    public enum Stage { PAYLOAD_FORCED, INDEX_FORCED, FIRST_COMMIT_FORCED, MIRROR_FORCED }
    @FunctionalInterface public interface FaultInjector { void after(Stage stage) throws IOException; }
    public enum BuildStage { PAYLOAD_WRITTEN, PAYLOADS_FORCED, INDEXES_WRITTEN, COMPLETE_FORCED }
    @FunctionalInterface public interface BuildFaultInjector { void after(BuildStage stage) throws IOException; }
    public record Record(byte[] payload, int codec, int timestamp) {}
    private record Entry(long offset, int length, int timestamp, int codec, int crc, long generation) {
        static Entry empty() { return new Entry(0, 0, 0, 0, 0, 0); }
    }
    private record Commit(long generation, int slot, int tableCrc, Entry dictionary) {}

    private static final ConcurrentMap<Path, CompactRegion> OPEN_OWNERS = new ConcurrentHashMap<>();
    private final Path path;
    private Path lockKey;
    private final int regionX;
    private final int regionZ;
    private FileChannel ownerChannel;
    private FileLock ownerLock;
    private FileChannel channel;
    private boolean preferSynchronous = true;
    private boolean synchronousWrites;
    private UUID id;
    private int version = LATEST_VERSION;
    private int payloadUnit = V3_UNIT;
    private Entry[] entries;
    private byte[] indexBuffer = new byte[TABLE_BYTES];
    private ByteBuffer indexView = buffer(indexBuffer);
    private final byte[] commitBuffer = new byte[PAGE_BYTES];
    private final ByteBuffer commitView = buffer(commitBuffer);
    private final CRC32 crc32 = new CRC32();
    private final long[] spanStart = new long[1025];
    private final long[] spanEnd = new long[1025];
    private int spanCount;
    private long fileSize;
    private Commit commit;
    private boolean mirrored;
    private long repairFirstOffset;
    private boolean poisoned;
    private boolean closed;
    private FaultInjector faults = stage -> {};

    public static Path ownerPath(Path path) { return path.resolveSibling(path.getFileName() + ".owner"); }

    public static CompactRegion open(Path path, int x, int z, boolean create) throws IOException {
        return open(path, x, z, create, true, LATEST_VERSION);
    }

    static CompactRegion open(Path path, int x, int z, boolean create, boolean synchronous) throws IOException {
        return open(path, x, z, create, synchronous, LATEST_VERSION);
    }

    static CompactRegion open(Path path, int x, int z, boolean create, boolean synchronous,
                              int createVersion) throws IOException {
        validateCreateVersion(createVersion);
        CompactRegion region = new CompactRegion(path, x, z);
        region.preferSynchronous = synchronous;
        region.version = createVersion;
        region.payloadUnit = unitForVersion(createVersion);
        try {
            region.initialize(create, false);
            return region;
        } catch (IOException | RuntimeException | Error failure) {
            try { region.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    public static PreparedBuilder createPrepared(Path path, int x, int z) throws IOException {
        return createPrepared(path, x, z, LATEST_VERSION);
    }

    static PreparedBuilder createPrepared(Path path, int x, int z, int createVersion) throws IOException {
        validateCreateVersion(createVersion);
        Path target = path.toAbsolutePath().normalize();
        Path prepared = target.getParent();
        Path transaction = prepared == null ? null : prepared.getParent();
        Path root = transaction == null ? null : transaction.getParent();
        if (root == null || root.getFileName() == null || !prepared.getFileName().toString().equals("prepared")
                || !root.getFileName().toString().equals(".chunksqueeze-migration")) {
            throw new IOException("Batch construction requires a hidden migration prepared directory");
        }
        try {
            if (!UUID.fromString(transaction.getFileName().toString()).toString().equals(transaction.getFileName().toString())) {
                throw new IllegalArgumentException("Noncanonical transaction UUID");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid migration transaction directory", invalid);
        }
        for (Path ancestor = prepared; ancestor != null; ancestor = ancestor.getParent()) {
            if (Files.isSymbolicLink(ancestor)) throw new IOException("Prepared directory must not contain symbolic links");
        }
        CompactRegion region = new CompactRegion(target, x, z);
        region.version = createVersion;
        region.payloadUnit = unitForVersion(createVersion);
        try {
            region.initialize(true, true);
            return new PreparedBuilder(region);
        } catch (IOException | RuntimeException | Error failure) {
            try { region.close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    // 仅持有索引元数据；不暴露普通 writer，未完成时磁盘上没有有效提交。
    public static final class PreparedBuilder implements AutoCloseable {
        private final CompactRegion region;
        private final boolean[] written = new boolean[1024];
        private long end = DATA_START;
        private boolean finished;
        private byte[] dictionary;
        private int dictCodec;
        private BuildFaultInjector faults = stage -> {};

        private PreparedBuilder(CompactRegion region) { this.region = region; }

        public synchronized void setFaultInjector(BuildFaultInjector injector) throws IOException {
            checkActive();
            faults = Objects.requireNonNull(injector);
        }

        public synchronized void setDictionary(byte[] dictionary) throws IOException {
            setDictionary(dictionary, DICT_CODEC_STATES);
        }

        public synchronized void setDictionary(byte[] dictionary, int dictCodec) throws IOException {
            try {
                checkActive();
                if (dictionary == null) {
                    if (Arrays.stream(region.entries).anyMatch(entry -> entry.codec == 4 || entry.codec == 5 || entry.codec == CODEC_ZSTD_DICT)) {
                        throw new IOException("Region references require a dictionary");
                    }
                    this.dictionary = null;
                    this.dictCodec = 0;
                    return;
                }
                validateDictionary(dictionary, dictCodec, region.version);
                validateExistingEntriesForDictionary(region.entries, dictCodec);
                this.dictionary = dictionary.clone();
                this.dictCodec = dictCodec;
            } catch (IOException | RuntimeException | Error failure) {
                region.poisoned = true;
                throw failure;
            }
        }

        public synchronized void write(int slot, byte[] payload, int codec, int timestamp) throws IOException {
            try {
                checkActive();
                region.check(slot);
                if (written[slot]) throw new IOException("Prepared slot already written");
                validatePayload(payload, codec, region.version, dictCodec);
                if (payload == null) {
                    region.entries[slot] = new Entry(0, 0, timestamp, 0, 0, 1);
                } else {
                    writeAt(region.channel, end, payload, 0, payload.length);
                    long span = aligned(payload.length, region.payloadUnit);
                    int padding = (int) (span - payload.length);
                    if (padding > 0) writeAt(region.channel, end + payload.length, new byte[padding], 0, padding);
                    region.entries[slot] = new Entry(end, payload.length, timestamp, codec, crc(payload), 1);
                    end += span;
                }
                written[slot] = true;
                faults.after(BuildStage.PAYLOAD_WRITTEN);
            } catch (IOException | RuntimeException | Error failure) {
                region.poisoned = true;
                throw failure;
            }
        }

        public synchronized void finish() throws IOException {
            try {
                checkActive();
                Entry dictionaryEntry = Entry.empty();
                if (dictionary != null) {
                    writeAt(region.channel, end, dictionary, 0, dictionary.length);
                    long span = aligned(dictionary.length, region.payloadUnit);
                    int padding = (int) (span - dictionary.length);
                    if (padding > 0) writeAt(region.channel, end + dictionary.length, new byte[padding], 0, padding);
                    dictionaryEntry = new Entry(end, dictionary.length, 0, dictCodec, crc(dictionary), 1);
                }
                region.channel.force(true);
                faults.after(BuildStage.PAYLOADS_FORCED);
                byte[] table = table(region.entries);
                writeAt(region.channel, tableOffset(0), table, 0, TABLE_BYTES);
                writeAt(region.channel, tableOffset(1), table, 0, TABLE_BYTES);
                faults.after(BuildStage.INDEXES_WRITTEN);
                Commit commit = new Commit(1, 0, crc(table), dictionaryEntry);
                byte[] marker = region.commitPage(commit);
                writeAt(region.channel, PAGE_BYTES, marker, 0, PAGE_BYTES);
                writeAt(region.channel, 2L * PAGE_BYTES, marker, 0, PAGE_BYTES);
                region.channel.force(true);
                faults.after(BuildStage.COMPLETE_FORCED);
                finished = true;
            } catch (IOException | RuntimeException | Error failure) {
                region.poisoned = true;
                throw failure;
            }
        }

        private void checkActive() throws IOException {
            region.check(0);
            if (finished) throw new IOException("Prepared construction already finished");
        }

        @Override
        public synchronized void close() throws IOException { region.close(); }
    }

    private CompactRegion(Path path, int x, int z) {
        this.path = path;
        this.regionX = x;
        this.regionZ = z;
    }

    private void initialize(boolean create, boolean preparedBuild) throws IOException {
        if (!path.getFileName().toString().equals("r." + regionX + "." + regionZ + ".cqs")) {
            throw new IOException("Compact region filename/coordinates disagree");
        }
        Path owner = ownerPath(path);
        boolean fileExists = Files.exists(path);
        boolean ownerExists = Files.exists(owner);
        if (preparedBuild && (Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.exists(owner, LinkOption.NOFOLLOW_LINKS))) {
            throw new FileAlreadyExistsException(path.toString());
        }
        if (fileExists != ownerExists) throw new IOException("Missing compact region or ownership file: " + path);
        if (!fileExists && !create) throw new NoSuchFileException(path.toString());
        if (!fileExists) Files.createDirectories(path.toAbsolutePath().getParent());
        if (Files.isSymbolicLink(path) || Files.isSymbolicLink(owner)) throw new IOException("Compact files must not be symbolic links");
        Path key = owner.toAbsolutePath().getParent().toRealPath().resolve(owner.getFileName());
        // 先阻止 JVM 内重复打开；部分系统关闭第二个描述符也会释放第一个描述符的文件锁。
        if (OPEN_OWNERS.putIfAbsent(key, this) != null) throw new IOException("Compact region is already open: " + path);
        lockKey = key;
        ownerChannel = fileExists
                ? FileChannel.open(owner, StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(owner, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            ownerLock = ownerChannel.tryLock();
        } catch (OverlappingFileLockException busy) {
            throw new IOException("Compact region is already open: " + path, busy);
        }
        if (ownerLock == null) throw new IOException("Compact region is locked: " + path);
        if (!fileExists) {
            id = UUID.randomUUID();
            writeAt(ownerChannel, 0, identity(OWNER_MAGIC), 0, PAGE_BYTES);
            ownerChannel.force(true);
            channel = openChannel(true, !preparedBuild && preferSynchronous);
            entries = new Entry[1024];
            Arrays.fill(entries, Entry.empty());
            Arrays.fill(indexBuffer, (byte) 0);
            spanCount = 0;
            if (preparedBuild) {
                writeAt(channel, 0, identity(HEADER_MAGIC), 0, PAGE_BYTES);
                writeAt(channel, PAGE_BYTES, new byte[2 * PAGE_BYTES], 0, 2 * PAGE_BYTES);
                writeAt(channel, DATA_START - 1L, ZERO_BYTE, 0, 1);
                fileSize = DATA_START;
                return;
            }
            commit = new Commit(0, 0, crc(indexBuffer, 0, TABLE_BYTES), Entry.empty());
            mirrored = true;
            writeAt(channel, 0, identity(HEADER_MAGIC), 0, PAGE_BYTES);
            writeAt(channel, tableOffset(0), indexBuffer, 0, TABLE_BYTES);
            writeAt(channel, tableOffset(1), indexBuffer, 0, TABLE_BYTES);
            byte[] marker = commitPage(commit);
            writeAt(channel, PAGE_BYTES, marker, 0, PAGE_BYTES);
            writeAt(channel, 2L * PAGE_BYTES, marker, 0, PAGE_BYTES);
            channel.force(true);
            fileSize = DATA_START;
        } else {
            if (ownerChannel.size() != PAGE_BYTES) throw new IOException("Invalid compact ownership file size");
            id = parseIdentity(readAt(ownerChannel, 0, PAGE_BYTES), OWNER_MAGIC);
            channel = openChannel(false, preferSynchronous);
            load();
        }
    }

    private void load() throws IOException {
        long actualSize = channel.size();
        if (actualSize < DATA_START) throw new IOException("Truncated compact region");
        UUID headerId = parseIdentity(readAt(channel, 0, PAGE_BYTES), HEADER_MAGIC);
        if (!id.equals(headerId)) throw new IOException("Compact region ownership mismatch");
        Commit first = parseCommit(readAt(channel, PAGE_BYTES, PAGE_BYTES));
        Commit second = parseCommit(readAt(channel, 2L * PAGE_BYTES, PAGE_BYTES));
        if (first == null && second == null) throw new IOException("No valid compact commit");
        if (first != null && second != null && first.generation == second.generation && !first.equals(second)) {
            throw new IOException("Conflicting same-generation compact commits");
        }
        commit = first == null ? second : second == null || first.generation >= second.generation ? first : second;
        mirrored = first != null && first.equals(second);
        repairFirstOffset = commit.equals(first) ? 2L * PAGE_BYTES : PAGE_BYTES;
        byte[] table = readAt(channel, tableOffset(commit.slot), TABLE_BYTES);
        if (crc(table) != commit.tableCrc) throw new IOException("Committed compact index checksum mismatch");
        entries = new Entry[1024];
        ByteBuffer input = buffer(table);
        spanCount = 0;
        Entry dictionary = commit.dictionary;
        if (dictionary.offset == 0) {
            if (!dictionary.equals(Entry.empty())) throw new IOException("Invalid empty compact dictionary");
        } else {
            int maxDictBytes = dictionary.codec == DICT_CODEC_ZSTD ? MAX_ZSTD_DICTIONARY : MAX_DICTIONARY;
            boolean validDictCodec = (dictionary.codec == DICT_CODEC_STATES && version >= 2)
                    || (dictionary.codec == DICT_CODEC_ZSTD && version == LATEST_VERSION);
            if (dictionary.timestamp != 0 || !validDictCodec || dictionary.generation < 0
                    || dictionary.generation > commit.generation
                    || !validAllocation(dictionary, maxDictBytes, actualSize, payloadUnit)) {
                throw new IOException("Invalid compact dictionary descriptor");
            }
            addSpanUnchecked(dictionary.offset, dictionary.offset + aligned(dictionary.length, payloadUnit));
            // 字典属于已选中的提交，损坏时不能回退到旧版本。
            byte[] dictBytes = dictionary();
            if (dictionary.codec == DICT_CODEC_ZSTD) {
                try (ZstdDictionary ignored = ZstdDictionary.fromCompressed(dictBytes)) {
                    // 验证压缩字典结构、魔数与非零 dictId。
                }
            }
        }
        for (int slot = 0; slot < entries.length; slot++) {
            Entry entry = readEntry(input);
            if (entry.generation < 0 || entry.generation > commit.generation) throw new IOException("Invalid entry generation");
            if (entry.offset == 0) {
                if (entry.length != 0 || entry.codec != 0 || entry.crc != 0) throw new IOException("Invalid empty compact entry");
            } else {
                if (!validAllocation(entry, MAX_PAYLOAD, actualSize, payloadUnit)
                        || !isCodecAllowed(entry.codec, version, dictionary.codec)) {
                    throw new IOException("Invalid compact entry at slot " + slot);
                }
                addSpanUnchecked(entry.offset, entry.offset + aligned(entry.length, payloadUnit));
            }
            entries[slot] = entry;
        }
        long end = DATA_START;
        for (int i = 0; i < spanCount; i++) {
            if (spanStart[i] < end) throw new IOException("Overlapping compact payloads");
            end = spanEnd[i];
        }
        indexBuffer = table;
        indexView = buffer(indexBuffer);
        fileSize = actualSize;
    }

    public synchronized Record read(int slot) throws IOException {
        check(slot);
        Entry entry = entries[slot];
        if (entry.offset == 0) return null;
        byte[] payload = readAt(channel, entry.offset, entry.length);
        if (crc(payload) != entry.crc) throw new IOException("Compact payload checksum mismatch at slot " + slot);
        return new Record(payload, entry.codec, entry.timestamp);
    }

    public synchronized int timestamp(int slot) throws IOException { check(slot); return entries[slot].timestamp; }
    public synchronized int version() throws IOException { check(0); return version; }
    public synchronized int payloadUnit() throws IOException { check(0); return payloadUnit; }
    public synchronized int dictionaryCodec() throws IOException { check(0); return commit.dictionary.codec; }
    public synchronized int activeChunkCount() throws IOException {
        check(0);
        int count = 0;
        for (Entry entry : entries) if (entry.offset != 0) count++;
        return count;
    }
    public synchronized long generation() throws IOException { check(0); return commit.generation; }
    synchronized long chunkGeneration(int slot) throws IOException { check(slot); return entries[slot].generation; }
    synchronized long dictionaryGeneration() throws IOException { check(0); return commit.dictionary.generation; }
    synchronized int codec(int slot) throws IOException { check(slot); return entries[slot].codec; }
    synchronized int payloadLength(int slot) throws IOException { check(slot); return entries[slot].length; }

    synchronized BitSet plainSlots() throws IOException {
        check(0);
        BitSet slots = new BitSet(1024);
        for (int i = 0; i < entries.length; i++) if (entries[i].codec == 2) slots.set(i);
        return slots;
    }

    synchronized BitSet reencodeCandidateSlots() throws IOException {
        check(0);
        boolean v3Fast = version == LATEST_VERSION && commit.dictionary.codec != DICT_CODEC_STATES;
        BitSet slots = new BitSet(1024);
        for (int i = 0; i < entries.length; i++) {
            int codec = entries[i].codec;
            if (codec == 2 || (v3Fast && codec == CODEC_ZSTD)) slots.set(i);
        }
        return slots;
    }
    public synchronized UUID identity() throws IOException { check(0); return id; }

    public synchronized byte[] dictionary() throws IOException {
        check(0);
        Entry dictionary = commit.dictionary;
        if (dictionary.offset == 0) return null;
        byte[] payload = readAt(channel, dictionary.offset, dictionary.length);
        if (crc(payload) != dictionary.crc) throw new IOException("Compact dictionary checksum mismatch");
        return payload;
    }

    public synchronized void write(int slot, byte[] payload, int codec, int timestamp) throws IOException {
        writeInternal(slot, payload, 0, payload == null ? 0 : payload.length, codec, timestamp, null, 0, false);
    }

    public synchronized void write(int slot, byte[] payload, int offset, int length,
                                   int codec, int timestamp) throws IOException {
        if (payload != null && (offset < 0 || length < 0 || offset > payload.length - length)) {
            throw new IllegalArgumentException("Invalid payload slice bounds");
        }
        writeInternal(slot, payload, offset, length, codec, timestamp, null, 0, false);
    }

    public synchronized void writeWithDictionary(int slot, byte[] payload, int codec, int timestamp,
                                                 byte[] dictionary) throws IOException {
        writeWithDictionary(slot, payload, codec, timestamp, dictionary, DICT_CODEC_STATES);
    }

    public synchronized void writeWithDictionary(int slot, byte[] payload, int codec, int timestamp,
                                                 byte[] dictionary, int dictCodec) throws IOException {
        writeInternal(slot, payload, 0, payload == null ? 0 : payload.length, codec, timestamp, dictionary, dictCodec, true);
    }

    private void writeInternal(int slot, byte[] payload, int payloadOffset, int payloadLength,
                               int codec, int timestamp, byte[] dictionary, int dictCodec,
                               boolean upgrade) throws IOException {
        check(slot);
        int targetVersion = version;
        if (dictionary != null) {
            if (upgrade && dictCodec == DICT_CODEC_STATES && targetVersion == 1) targetVersion = 2;
            validateDictionary(dictionary, dictCodec, targetVersion);
            if (commit.dictionary.offset != 0) {
                if (commit.dictionary.codec != dictCodec) {
                    throw new IOException("Cannot change compact dictionary codec");
                }
                if (commit.dictionary.codec == DICT_CODEC_ZSTD) {
                    throw new IOException("Zstd dictionary is immutable once committed");
                }
            }
            validateExistingEntriesForDictionary(entries, dictCodec);
        }
        int effectiveDictCodec = dictionary != null ? dictCodec : commit.dictionary.codec;
        validatePayloadLength(payload != null, payloadLength, codec, targetVersion, effectiveDictCodec);
        if (commit.generation == Long.MAX_VALUE) throw new IOException("Compact generation exhausted");
        try {
            // 旧文件只通过原子替换升级，不能改写唯一的 header。
            if (targetVersion != version) compact(targetVersion);
            repairCommitMirror();
            long nextGeneration = commit.generation + 1;
            Entry oldDictionary = commit.dictionary;
            Entry nextDictionary = oldDictionary;
            long resStart = 0;
            long resEnd = 0;
            if (dictionary != null) {
                long dictSpan = aligned(dictionary.length, payloadUnit);
                long position = allocate(dictSpan, 0, 0);
                nextDictionary = new Entry(position, dictionary.length, 0, dictCodec,
                        crcReuse(dictionary, 0, dictionary.length), nextGeneration);
                resStart = position;
                resEnd = position + dictSpan;
            }
            Entry oldEntry = entries[slot];
            Entry nextEntry;
            long chunkSpan = 0;
            if (payload == null) {
                nextEntry = new Entry(0, 0, timestamp, 0, 0, nextGeneration);
            } else {
                chunkSpan = aligned(payloadLength, payloadUnit);
                // 当前索引仍可能在中断后生效，其所有数据和字典都不能被覆盖。
                long position = allocate(chunkSpan, resStart, resEnd);
                nextEntry = new Entry(position, payloadLength, timestamp, codec,
                        crcReuse(payload, payloadOffset, payloadLength), nextGeneration);
            }
            long requiredEnd = Math.max(resEnd, payload == null ? 0 : nextEntry.offset + chunkSpan);
            ensureCapacity(requiredEnd);
            if (dictionary != null) {
                writeAt(channel, nextDictionary.offset, dictionary, 0, dictionary.length);
            }
            if (payload != null) {
                writeAt(channel, nextEntry.offset, payload, payloadOffset, payloadLength);
            }
            persistStage();
            faults.after(Stage.PAYLOAD_FORCED);

            indexView.position(slot * 32);
            putEntry(indexView, nextEntry);
            int tableCrc = crcReuse(indexBuffer, 0, TABLE_BYTES);
            Commit nextCommit = new Commit(nextGeneration, 1 - commit.slot, tableCrc, nextDictionary);
            writeAt(channel, tableOffset(nextCommit.slot), indexBuffer, 0, TABLE_BYTES);
            persistStage();
            faults.after(Stage.INDEX_FORCED);

            byte[] marker = commitPage(nextCommit);
            writeAt(channel, PAGE_BYTES, marker, 0, PAGE_BYTES);
            persistStage();
            faults.after(Stage.FIRST_COMMIT_FORCED);

            writeAt(channel, 2L * PAGE_BYTES, marker, 0, PAGE_BYTES);
            persistStage();
            faults.after(Stage.MIRROR_FORCED);

            entries[slot] = nextEntry;
            commit = nextCommit;
            mirrored = true;
            if (dictionary != null) {
                if (oldDictionary.offset != 0) removeSpan(oldDictionary.offset);
                addSpanUnchecked(nextDictionary.offset, nextDictionary.offset + aligned(nextDictionary.length, payloadUnit));
            }
            if (oldEntry.offset != 0) removeSpan(oldEntry.offset);
            if (nextEntry.offset != 0) addSpanUnchecked(nextEntry.offset, nextEntry.offset + chunkSpan);
        } catch (IOException | RuntimeException | Error failure) {
            poisoned = true;
            throw failure;
        }
    }

    private FileChannel openChannel(boolean create, boolean synchronous) throws IOException {
        Set<StandardOpenOption> options = EnumSet.of(StandardOpenOption.READ, StandardOpenOption.WRITE);
        if (create) options.add(StandardOpenOption.CREATE_NEW);
        if (synchronous) {
            options.add(StandardOpenOption.DSYNC);
            try {
                FileChannel opened = FileChannel.open(path, options);
                synchronousWrites = true;
                return opened;
            } catch (UnsupportedOperationException unsupported) {
                options.remove(StandardOpenOption.DSYNC);
            }
        }
        synchronousWrites = false;
        return FileChannel.open(path, options);
    }

    private void persistStage() throws IOException {
        // DSYNC 同步数据与寻址元数据，文件长度扩展已由 ensureCapacity 显式 force(true)。
        if (!synchronousWrites) channel.force(true);
    }

    synchronized boolean usesSynchronousWrites() throws IOException { check(0); return synchronousWrites; }

    private void repairCommitMirror() throws IOException {
        if (mirrored) return;
        // 恢复后先修复另一份提交，不能在下一次写入时覆盖唯一的最新提交。
        byte[] marker = commitPage(commit);
        writeAt(channel, repairFirstOffset, marker, 0, PAGE_BYTES);
        channel.force(true);
        writeAt(channel, repairFirstOffset == PAGE_BYTES ? 2L * PAGE_BYTES : PAGE_BYTES, marker, 0, PAGE_BYTES);
        channel.force(true);
        mirrored = true;
    }

    private void ensureCapacity(long requiredEnd) throws IOException {
        if (requiredEnd <= fileSize) return;
        long target = ((Math.max(requiredEnd, fileSize) + PREALLOC_STEP - 1) / PREALLOC_STEP) * PREALLOC_STEP;
        if (target < requiredEnd) target = requiredEnd;
        writeAt(channel, target - 1, ZERO_BYTE, 0, 1);
        channel.force(true);
        fileSize = target;
    }

    private void addSpanUnchecked(long start, long end) {
        int lo = 0;
        int hi = spanCount;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (spanStart[mid] < start) lo = mid + 1;
            else hi = mid;
        }
        if (lo < spanCount) {
            System.arraycopy(spanStart, lo, spanStart, lo + 1, spanCount - lo);
            System.arraycopy(spanEnd, lo, spanEnd, lo + 1, spanCount - lo);
        }
        spanStart[lo] = start;
        spanEnd[lo] = end;
        spanCount++;
    }

    private void removeSpan(long start) {
        int lo = 0;
        int hi = spanCount - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            long val = spanStart[mid];
            if (val < start) lo = mid + 1;
            else if (val > start) hi = mid - 1;
            else {
                int tail = spanCount - mid - 1;
                if (tail > 0) {
                    System.arraycopy(spanStart, mid + 1, spanStart, mid, tail);
                    System.arraycopy(spanEnd, mid + 1, spanEnd, mid, tail);
                }
                spanCount--;
                return;
            }
        }
    }

    private long allocate(long bytes, long resStart, long resEnd) {
        long position = DATA_START;
        boolean resUsed = resEnd <= resStart;
        int i = 0;
        while (i < spanCount || !resUsed) {
            long s, e;
            if (!resUsed && (i >= spanCount || resStart <= spanStart[i])) {
                s = resStart;
                e = resEnd;
                resUsed = true;
            } else {
                s = spanStart[i];
                e = spanEnd[i];
                i++;
            }
            if (s - position >= bytes) return position;
            if (e > position) position = e;
        }
        return position;
    }

    private void trimTail() throws IOException {
        long end = DATA_START;
        if (spanCount > 0) {
            long lastStart = spanStart[spanCount - 1];
            if (commit.dictionary.offset == lastStart) {
                end = Math.max(DATA_START, commit.dictionary.offset + commit.dictionary.length);
            } else {
                for (Entry entry : entries) {
                    if (entry.offset == lastStart) {
                        end = Math.max(DATA_START, entry.offset + entry.length);
                        break;
                    }
                }
            }
        }
        if (fileSize > end) {
            channel.truncate(end);
            channel.force(true);
            fileSize = end;
        }
    }

    public synchronized void flush() throws IOException {
        check(0);
        if (mirrored) trimTail();
        channel.force(true);
    }

    public synchronized boolean compactIfWasteful() throws IOException {
        check(0);
        long packedSize = DATA_START;
        for (int i = 0; i < spanCount; i++) packedSize += spanEnd[i] - spanStart[i];
        long currentSize = channel.size();
        fileSize = currentSize;
        if (currentSize - packedSize < Math.max(256L * 1024, currentSize / 12)) return false;
        compact();
        return true;
    }

    public synchronized void compact() throws IOException {
        check(0);
        compact(version);
    }

    private void compact(int targetVersion) throws IOException {
        int targetUnit = unitForVersion(targetVersion);
        Path temporary = Files.createTempFile(path.toAbsolutePath().getParent(), ".chunksqueeze-compact-", ".tmp");
        try {
            Entry[] packed = new Entry[1024];
            long offset = DATA_START;
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                writeAt(output, 0, identity(HEADER_MAGIC, targetVersion), 0, PAGE_BYTES);
                Entry packedDictionary = Entry.empty();
                byte[] dictionary = dictionary();
                if (dictionary != null) {
                    writeAt(output, offset, dictionary, 0, dictionary.length);
                    Entry old = commit.dictionary;
                    packedDictionary = new Entry(offset, old.length, 0, old.codec, old.crc, old.generation);
                    offset += aligned(old.length, targetUnit);
                }
                for (int slot = 0; slot < entries.length; slot++) {
                    Entry old = entries[slot];
                    Record record = read(slot);
                    if (record == null) {
                        packed[slot] = old;
                    } else {
                        writeAt(output, offset, record.payload, 0, record.payload.length);
                        packed[slot] = new Entry(offset, old.length, old.timestamp, old.codec, old.crc, old.generation);
                        offset += aligned(old.length, targetUnit);
                    }
                }
                if (output.size() < offset) writeAt(output, offset - 1, ZERO_BYTE, 0, 1);
                byte[] table = table(packed);
                Commit replacement = new Commit(commit.generation, 0, crc(table), packedDictionary);
                writeAt(output, tableOffset(0), table, 0, TABLE_BYTES);
                writeAt(output, tableOffset(1), table, 0, TABLE_BYTES);
                byte[] marker = commitPage(replacement);
                writeAt(output, PAGE_BYTES, marker, 0, PAGE_BYTES);
                writeAt(output, 2L * PAGE_BYTES, marker, 0, PAGE_BYTES);
                output.force(true);
            }
            // 独立 owner 锁跨越关闭、原子替换与重开，避免替换期间出现第二个写者。
            channel.close();
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                channel = openChannel(false, preferSynchronous);
            }
            load();
        } catch (IOException | RuntimeException | Error failure) {
            poisoned = true;
            throw failure;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public synchronized void setFaultInjector(FaultInjector injector) throws IOException {
        check(0);
        faults = Objects.requireNonNull(injector);
    }

    private void check(int slot) throws IOException {
        if (closed || poisoned || channel == null || !channel.isOpen()) throw new IOException("Compact writer is closed or faulted");
        if (slot < 0 || slot >= 1024) throw new IOException("Compact slot out of range");
    }

    private byte[] identity(byte[] magic) {
        return identity(magic, Arrays.equals(magic, OWNER_MAGIC) ? 1 : version);
    }

    private byte[] identity(byte[] magic, int formatVersion) {
        int unit = Arrays.equals(magic, OWNER_MAGIC) ? PAGE_BYTES : unitForVersion(formatVersion);
        byte[] page = new byte[PAGE_BYTES];
        buffer(page).put(magic).putInt(formatVersion).putInt(regionX).putInt(regionZ).putInt(unit)
                .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        stamp(page);
        return page;
    }

    private UUID parseIdentity(byte[] page, byte[] expectedMagic) throws IOException {
        if (!validPage(page, 44)) throw new IOException("Compact identity checksum mismatch");
        ByteBuffer input = buffer(page);
        byte[] magic = new byte[8]; input.get(magic);
        int formatVersion = input.getInt();
        boolean header = Arrays.equals(expectedMagic, HEADER_MAGIC);
        int parsedRegionX = input.getInt();
        int parsedRegionZ = input.getInt();
        int parsedUnit = input.getInt();
        boolean versionOk = header ? (formatVersion >= 1 && formatVersion <= LATEST_VERSION) : formatVersion == 1;
        int expectedUnit = header ? unitForVersion(formatVersion) : PAGE_BYTES;
        if (!Arrays.equals(magic, expectedMagic) || !versionOk
                || parsedRegionX != regionX || parsedRegionZ != regionZ || parsedUnit != expectedUnit) {
            throw new IOException("Unsupported or mismatched compact identity");
        }
        if (header) {
            version = formatVersion;
            payloadUnit = expectedUnit;
        }
        return new UUID(input.getLong(), input.getLong());
    }

    private byte[] commitPage(Commit value) {
        commitView.clear();
        commitView.put(COMMIT_MAGIC).putLong(value.generation).putInt(value.slot).putInt(value.tableCrc)
                .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
        putEntry(commitView.position(44), value.dictionary);
        Arrays.fill(commitBuffer, 76, PAGE_BYTES, (byte) 0);
        crc32.reset();
        crc32.update(commitBuffer, 0, 40);
        crc32.update(commitBuffer, 44, PAGE_BYTES - 44);
        commitView.putInt(40, (int) crc32.getValue());
        return commitBuffer;
    }

    private Commit parseCommit(byte[] page) {
        if (!validPage(page, version == 1 ? 44 : 76)) return null;
        ByteBuffer input = buffer(page);
        byte[] magic = new byte[8]; input.get(magic);
        long generation = input.getLong();
        int slot = input.getInt();
        int crc = input.getInt();
        UUID fileId = new UUID(input.getLong(), input.getLong());
        if (!Arrays.equals(magic, COMMIT_MAGIC) || generation < 0 || slot < 0 || slot > 1 || !id.equals(fileId)) return null;
        return new Commit(generation, slot, crc, readEntry(input.position(44)));
    }

    private int crcReuse(byte[] data, int offset, int length) {
        crc32.reset();
        crc32.update(data, offset, length);
        return (int) crc32.getValue();
    }

    private static void validateCreateVersion(int createVersion) {
        if (createVersion < 1 || createVersion > LATEST_VERSION) {
            throw new IllegalArgumentException("Unsupported compact region version: " + createVersion);
        }
    }

    private static int unitForVersion(int formatVersion) {
        return formatVersion == LATEST_VERSION ? V3_UNIT : PAGE_BYTES;
    }

    private static boolean isCodecAllowed(int codec, int formatVersion, int dictCodec) {
        return switch (codec) {
            case 1, 2, 3 -> true;
            case 4, 5 -> formatVersion >= 2 && dictCodec == DICT_CODEC_STATES;
            case CODEC_ZSTD -> formatVersion == LATEST_VERSION;
            case CODEC_ZSTD_DICT -> formatVersion == LATEST_VERSION && dictCodec == DICT_CODEC_ZSTD;
            default -> false;
        };
    }

    private static void validateExistingEntriesForDictionary(Entry[] entries, int dictCodec) throws IOException {
        for (Entry entry : entries) {
            if (entry.offset == 0) continue;
            if (dictCodec == DICT_CODEC_STATES && entry.codec == CODEC_ZSTD_DICT) {
                throw new IOException("Cannot attach state dictionary to region containing Zstd dictionary chunks");
            }
            if (dictCodec == DICT_CODEC_ZSTD && (entry.codec == 4 || entry.codec == 5)) {
                throw new IOException("Cannot attach Zstd dictionary to region containing state dictionary chunks");
            }
        }
    }

    private static void validatePayload(byte[] payload, int codec, int formatVersion, int dictCodec) throws IOException {
        validatePayloadLength(payload != null, payload == null ? 0 : payload.length, codec, formatVersion, dictCodec);
    }

    private static void validatePayloadLength(boolean present, int length, int codec,
                                              int formatVersion, int dictCodec) throws IOException {
        if (!present) return;
        if (length == 0 || length > MAX_PAYLOAD || !isCodecAllowed(codec, formatVersion, dictCodec)) {
            throw new IOException("Unsupported compact payload");
        }
    }

    private static void validateDictionary(byte[] dictionary, int dictCodec, int formatVersion) throws IOException {
        if (dictionary == null) return;
        if (dictCodec == DICT_CODEC_STATES) {
            if (formatVersion < 2 || dictionary.length == 0 || dictionary.length > MAX_DICTIONARY) {
                throw new IOException("Unsupported compact state dictionary");
            }
            return;
        }
        if (dictCodec == DICT_CODEC_ZSTD) {
            if (formatVersion != LATEST_VERSION || dictionary.length == 0 || dictionary.length > MAX_ZSTD_DICTIONARY) {
                throw new IOException("Unsupported compact Zstd dictionary");
            }
            return;
        }
        throw new IOException("Unsupported compact dictionary codec: " + dictCodec);
    }

    private static boolean validAllocation(Entry entry, int maximum, long fileSize, int unit) {
        return entry.offset >= DATA_START && entry.offset % unit == 0 && entry.length > 0
                && entry.length <= maximum && entry.offset <= fileSize - entry.length;
    }

    private static Entry readEntry(ByteBuffer input) {
        return new Entry(input.getLong(), input.getInt(), input.getInt(), input.getInt(), input.getInt(), input.getLong());
    }

    private static void putEntry(ByteBuffer output, Entry entry) {
        output.putLong(entry.offset).putInt(entry.length).putInt(entry.timestamp)
                .putInt(entry.codec).putInt(entry.crc).putLong(entry.generation);
    }

    private static byte[] table(Entry[] entries) {
        ByteBuffer bytes = ByteBuffer.allocate(TABLE_BYTES).order(ByteOrder.BIG_ENDIAN);
        for (Entry entry : entries) putEntry(bytes, entry);
        return bytes.array();
    }

    private static long tableOffset(int slot) { return 3L * PAGE_BYTES + (long) slot * TABLE_BYTES; }
    private static long aligned(int bytes, int unit) { return ((long) bytes + unit - 1) / unit * unit; }
    private static ByteBuffer buffer(byte[] data) { return ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN); }
    private static byte[] ascii(String text) { return text.getBytes(StandardCharsets.US_ASCII); }
    private static int crc(byte[] data) { return crc(data, 0, data.length); }
    private static int crc(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }
    private static int pageCrc(byte[] page) {
        CRC32 crc = new CRC32();
        crc.update(page, 0, 40);
        crc.update(page, 44, PAGE_BYTES - 44);
        return (int) crc.getValue();
    }
    private static void stamp(byte[] page) { buffer(page).putInt(40, pageCrc(page)); }
    private static boolean validPage(byte[] page, int reservedStart) {
        if (page.length != PAGE_BYTES || buffer(page).getInt(40) != pageCrc(page)) return false;
        for (int i = reservedStart; i < PAGE_BYTES; i++) if (page[i] != 0) return false;
        return true;
    }
    private static byte[] readAt(FileChannel channel, long offset, int length) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        while (bytes.hasRemaining()) {
            int read = channel.read(bytes, offset + bytes.position());
            if (read <= 0) throw new IOException("Truncated compact file");
        }
        return bytes.array();
    }
    private static void writeAt(FileChannel channel, long offset, byte[] data, int srcOffset, int length) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(data, srcOffset, length);
        while (bytes.hasRemaining()) {
            int written = channel.write(bytes, offset + (bytes.position() - srcOffset));
            if (written <= 0) throw new IOException("Compact write made no progress");
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        IOException error = null;
        if (!poisoned && mirrored && channel != null && channel.isOpen()) {
            try { trimTail(); }
            catch (IOException failure) { error = failure; }
        }
        for (AutoCloseable resource : new AutoCloseable[]{channel, ownerLock, ownerChannel}) {
            if (resource == null) continue;
            try { resource.close(); }
            catch (Exception failure) {
                if (error == null) error = new IOException("Cannot close compact region", failure);
                else error.addSuppressed(failure);
            }
        }
        if (lockKey != null) OPEN_OWNERS.remove(lockKey, this);
        if (error != null) throw error;
    }
}
