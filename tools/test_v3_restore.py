import importlib.util
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest import mock
import uuid
import zlib

TOOLS = Path(__file__).resolve().parent
sys.dont_write_bytecode = True


def load_module(name):
    spec = importlib.util.spec_from_file_location(name, TOOLS / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


compact_region = load_module("compact_region")
restore_world = load_module("restore_world")


def has_zstd():
    try:
        from compression import zstd as _  # noqa: F401
        return True
    except ImportError:
        pass
    try:
        import zstandard as _  # noqa: F401
        return True
    except ImportError:
        return False


def encode_varint(value):
    assert 0 <= value <= 0xFFFFFFFF
    out = bytearray()
    while True:
        part = value & 0x7F
        value >>= 7
        if value:
            out.append(part | 0x80)
        else:
            out.append(part)
            return bytes(out)


def encode_zigzag(value):
    return (value << 1) ^ (value >> 31)


def pack_heightmap_longs(values):
    assert len(values) == 256
    longs = [0] * 37
    for i, height in enumerate(values):
        assert 0 <= height <= 511
        longs[i // 7] |= height << ((i % 7) * 9)
    return struct.pack(">i" + "Q" * 37, 37, *longs)


def nbt_string(name_bytes):
    return struct.pack(">H", len(name_bytes)) + name_bytes


def nbt_compound(entries):
    out = bytearray()
    for kind, name, raw_value in entries:
        out.append(kind)
        out.extend(nbt_string(name))
        out.extend(raw_value)
    out.append(0)
    return bytes(out)


def nbt_root(entries, root_name=b""):
    return b"\x0a" + nbt_string(root_name) + nbt_compound(entries)


def nbt_int(value):
    return struct.pack(">i", value)


def nbt_long(value):
    return struct.pack(">q", value)


def nbt_bytes(data):
    return struct.pack(">i", len(data)) + data


def build_heightmaps_payload(maps_dict, magic=0x43534831, trailing=b""):
    keys = sorted(maps_dict.keys())
    if "WORLD_SURFACE" in keys:
        keys.remove("WORLD_SURFACE")
        keys.insert(0, "WORLD_SURFACE")
    out = bytearray(struct.pack(">I", magic))
    out.extend(encode_varint(len(keys)))
    base = None
    for key in keys:
        values = maps_dict[key]
        out.extend(nbt_string(key.encode("utf-8")))
        for i, height in enumerate(values):
            if base is None:
                delta = height if i == 0 else height - values[i - 1]
            else:
                delta = height - base[i]
            out.extend(encode_varint(encode_zigzag(delta)))
        if base is None:
            base = values
    out.extend(trailing)
    return bytes(out)


def make_heightmap_marker(payload, version=1, crc=None, extra_entries=()):
    actual_crc = zlib.crc32(payload) if crc is None else crc
    entries = [
        (3, b"version", nbt_int(version)),
        (4, b"crc32", nbt_long(actual_crc)),
        (7, b"payload", nbt_bytes(payload)),
        *extra_entries,
    ]
    return nbt_compound(entries)


def build_cqs(path, version=3, unit=None, coords=(0, 0), chunks=(), dictionary=None,
              dict_codec=0, commit_reserved_nonzero=False, generation=1,
              explicit_offsets=None, dict_offset=None):
    path = Path(path)
    if unit is None:
        unit = 64 if version == 3 else 512
    identifier = uuid.uuid4().bytes
    table = bytearray(compact_region.TABLE_SIZE)
    data = bytearray()
    cursor = compact_region.DATA_START
    dict_entry = (0, 0, 0, 0, 0, 0)
    if dictionary is not None:
        offset = dict_offset if dict_offset is not None else cursor
        if offset > cursor:
            data.extend(bytes(offset - cursor))
            cursor = offset
        dict_entry = (offset, len(dictionary), 0, dict_codec, zlib.crc32(dictionary), generation)
        data.extend(dictionary)
        pad = (-len(dictionary)) % unit
        data.extend(bytes(pad))
        cursor += len(dictionary) + pad
    for slot, payload, codec, timestamp in chunks:
        if explicit_offsets and slot in explicit_offsets:
            offset = explicit_offsets[slot]
            if offset < compact_region.DATA_START:
                raise ValueError("offset below DATA_START")
            need = offset + len(payload) - compact_region.DATA_START
            if len(data) < need:
                data.extend(bytes(need - len(data)))
            data[offset - compact_region.DATA_START:need] = payload
            cursor = max(cursor, offset + len(payload))
        else:
            offset = cursor
            data.extend(payload)
            pad = (-len(payload)) % unit
            data.extend(bytes(pad))
            cursor += len(payload) + pad
        compact_region.ENTRY.pack_into(
            table, slot * 32, offset, len(payload), timestamp, codec, zlib.crc32(payload), generation)

    header = bytearray(512)
    struct.pack_into(">8sIiiI16s", header, 0, b"CSQREG01", version, *coords, unit, identifier)
    header = compact_region.finish_page(header)

    commit_page = bytearray(512)
    struct.pack_into(">8sqII16s", commit_page, 0, b"CSQCMT01", generation, 0, zlib.crc32(table), identifier)
    if version >= 2:
        compact_region.ENTRY.pack_into(commit_page, 44, *dict_entry)
    if commit_reserved_nonzero:
        commit_page[80 if version >= 2 else 44] = 1
    commit_page = compact_region.finish_page(commit_page)

    with path.open("wb") as stream:
        stream.write(header)
        stream.write(commit_page * 2)
        stream.write(table)
        stream.write(bytes(compact_region.TABLE_SIZE))
        stream.write(data)
    path.with_name(path.name + ".owner").write_bytes(
        compact_region.identity(b"CSQOWN01", coords, identifier))
    return path


def read_mca_chunk(path, slot):
    data = Path(path).read_bytes()
    location = struct.unpack_from(">I", data, slot * 4)[0]
    offset, sectors = location >> 8, location & 255
    assert offset >= 2 and sectors > 0
    length, kind = struct.unpack_from(">IB", data, offset * 4096)
    packed = data[offset * 4096 + 5:offset * 4096 + 4 + length]
    return restore_world.decompress(packed, kind)


class V3FormatTests(unittest.TestCase):
    def test_v3_64_byte_alignment_and_compat_return(self):
        with tempfile.TemporaryDirectory() as tmp:
            payload_a = b"A" * 100
            payload_b = b"B" * 80
            path = build_cqs(Path(tmp) / "r.0.0.cqs", version=3, chunks=[
                (0, payload_a, 3, 111),
                (1, payload_b, 3, 222),
            ])
            ts, chunks = compact_region.read_region(path)
            self.assertEqual(len(chunks), 2)
            self.assertEqual(struct.unpack_from(">II", ts, 0), (111, 222))
            self.assertEqual(chunks[0][1], payload_a)
            self.assertEqual(chunks[1][1], payload_b)

            _, _, dictionary = compact_region.read_region(path, with_dictionary=True)
            self.assertIsNone(dictionary)

            _, _, dictionary, dict_codec = compact_region.read_region(
                path, with_dictionary=True, with_dictionary_codec=True)
            self.assertIsNone(dictionary)
            self.assertIsNone(dict_codec)

    def test_v3_rejects_bad_unit_and_alignment_and_overlap(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            p1 = build_cqs(base / "r.0.0.cqs", version=3, unit=512)
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p1)

            p2 = build_cqs(base / "r.1.0.cqs", version=2, unit=64, coords=(1, 0))
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p2)

            p3 = build_cqs(base / "r.2.0.cqs", version=3, coords=(2, 0),
                           chunks=[(0, b"x" * 10, 3, 0)],
                           explicit_offsets={0: compact_region.DATA_START + 32})
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p3)

            p4 = build_cqs(base / "r.3.0.cqs", version=3, coords=(3, 0),
                           chunks=[(0, b"x" * 70, 3, 0), (1, b"y" * 20, 3, 0)],
                           explicit_offsets={0: compact_region.DATA_START,
                                             1: compact_region.DATA_START + 64})
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p4)

            p5 = build_cqs(base / "r.4.0.cqs", version=3, coords=(4, 0),
                           commit_reserved_nonzero=True)
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p5)

    def test_dict_and_codec_mutual_exclusion(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            dummy_dict = zlib.compress(b"dummy")
            # v2 forbids codec 6
            p1 = build_cqs(base / "r.0.0.cqs", version=2, chunks=[(0, b"x", 6, 0)])
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p1)
            # v2 forbids dict_codec 6
            p2 = build_cqs(base / "r.1.0.cqs", version=2, coords=(1, 0),
                           dictionary=dummy_dict, dict_codec=6)
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p2)
            # v3 dict_codec 2 forbids codec 7
            p3 = build_cqs(base / "r.2.0.cqs", version=3, coords=(2, 0),
                           dictionary=dummy_dict, dict_codec=2, chunks=[(0, b"x", 7, 0)])
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p3)
            # v3 dict_codec 6 forbids codec 4/5
            p4 = build_cqs(base / "r.3.0.cqs", version=3, coords=(3, 0),
                           dictionary=dummy_dict, dict_codec=6, chunks=[(0, b"x", 4, 0)])
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p4)
            # v3 dict_codec 6 rejects > 512 KiB compressed dictionary
            p5 = build_cqs(base / "r.4.0.cqs", version=3, coords=(4, 0),
                           dictionary=b"z" * (512 * 1024 + 1), dict_codec=6)
            with self.assertRaises(compact_region.FormatError):
                compact_region.read_region(p5)
            # v3 codec 6 allowed with dict_codec 2 or 6
            p6 = build_cqs(base / "r.5.0.cqs", version=3, coords=(5, 0),
                           dictionary=dummy_dict, dict_codec=6, chunks=[(0, b"x", 6, 0)])
            _, chunks, got_dict, got_codec = compact_region.read_region(
                p6, with_dictionary=True, with_dictionary_codec=True)
            self.assertEqual(len(chunks), 1)
            self.assertEqual(got_dict, dummy_dict)
            self.assertEqual(got_codec, 6)


class HeightmapTests(unittest.TestCase):
    def test_single_multi_and_merge(self):
        ws = [(i * 2) % 384 for i in range(256)]
        mb = [min(511, h + (i % 5)) for i, h in enumerate(ws)]
        payload = build_heightmaps_payload({"WORLD_SURFACE": ws, "MOTION_BLOCKING": mb})
        raw = nbt_root([
            (10, b"Heightmaps", nbt_compound([(12, b"CUSTOM_KEEP", struct.pack(">iQ", 1, 0x1234))])),
            (10, restore_world.HEIGHTMAP_KEY, make_heightmap_marker(payload)),
        ])
        restored, changed = restore_world.restore_nbt(raw)
        self.assertTrue(changed)
        _, root = restore_world.read_root(restore_world.Reader(restored))
        self.assertNotIn(restore_world.HEIGHTMAP_KEY, root.value)
        hm = root.value[b"Heightmaps"].value
        self.assertIn(b"CUSTOM_KEEP", hm)
        self.assertEqual(hm[b"WORLD_SURFACE"].value, pack_heightmap_longs(ws))
        self.assertEqual(hm[b"MOTION_BLOCKING"].value, pack_heightmap_longs(mb))

    def test_no_world_surface_uses_lex_min_base(self):
        alpha = [100 + (i % 3) for i in range(256)]
        zeta = [200 - (i % 7) for i in range(256)]
        payload = build_heightmaps_payload({"ALPHA": alpha, "ZETA": zeta})
        raw = nbt_root([(10, restore_world.HEIGHTMAP_KEY, make_heightmap_marker(payload))])
        restored, changed = restore_world.restore_nbt(raw)
        self.assertTrue(changed)
        _, root = restore_world.read_root(restore_world.Reader(restored))
        hm = root.value[b"Heightmaps"].value
        self.assertEqual(hm[b"ALPHA"].value, pack_heightmap_longs(alpha))
        self.assertEqual(hm[b"ZETA"].value, pack_heightmap_longs(zeta))

    def test_heightmap_rejections(self):
        ws = [64] * 256
        good_payload = build_heightmaps_payload({"WORLD_SURFACE": ws})
        cases = [
            ("bad_magic", make_heightmap_marker(build_heightmaps_payload({"WORLD_SURFACE": ws}, magic=0x12345678))),
            ("bad_crc", make_heightmap_marker(good_payload, crc=0)),
            ("bad_version", make_heightmap_marker(good_payload, version=2)),
            ("extra_field", make_heightmap_marker(good_payload, extra_entries=[(3, b"extra", nbt_int(1))])),
            ("trailing_bytes", make_heightmap_marker(build_heightmaps_payload({"WORLD_SURFACE": ws}, trailing=b"\x00"))),
            ("empty_name", make_heightmap_marker(build_heightmaps_payload({"": ws}))),
            ("out_of_range", make_heightmap_marker(
                struct.pack(">I", 0x43534831) + encode_varint(1) + nbt_string(b"A")
                + encode_varint(encode_zigzag(512)) + encode_varint(0) * 255)),
        ]
        for label, marker in cases:
            with self.subTest(label=label):
                raw = nbt_root([(10, restore_world.HEIGHTMAP_KEY, marker)])
                with self.assertRaises(restore_world.FormatError):
                    restore_world.restore_nbt(raw)

        # Non-compound Heightmaps
        with self.assertRaises(restore_world.FormatError):
            restore_world.restore_nbt(nbt_root([
                (3, b"Heightmaps", nbt_int(1)),
                (10, restore_world.HEIGHTMAP_KEY, make_heightmap_marker(good_payload)),
            ]))
        # Conflicting key
        with self.assertRaises(restore_world.FormatError):
            restore_world.restore_nbt(nbt_root([
                (10, b"Heightmaps", nbt_compound([(12, b"WORLD_SURFACE", pack_heightmap_longs(ws))])),
                (10, restore_world.HEIGHTMAP_KEY, make_heightmap_marker(good_payload)),
            ]))


class MissingZstdTests(unittest.TestCase):
    def test_missing_zstd_raises_clear_error_but_v1_still_works(self):
        with mock.patch.dict(sys.modules, {"compression": None, "compression.zstd": None, "zstandard": None}):
            with self.assertRaises(restore_world.FormatError) as ctx:
                restore_world.restore_compact_chunk(b"anything", 6, None)
            self.assertIn("compression.zstd", str(ctx.exception))
            self.assertIn("zstandard", str(ctx.exception))

            with self.assertRaises(restore_world.FormatError):
                restore_world.read_dictionary(b"anything", dict_codec=6)

            # v1 chunk restore continues to work with zero third-party deps
            sample_nbt = nbt_root([(3, b"DataVersion", nbt_int(3955))])
            out, changed = restore_world.restore_compact_chunk(zlib.compress(sample_nbt), 2, None)
            self.assertEqual(out, sample_nbt)
            self.assertFalse(changed)


@unittest.skipUnless(has_zstd(), "zstandard/compression.zstd not available in current PYTHONPATH")
class ZstdV3RestoreTests(unittest.TestCase):
    def setUp(self):
        import zstandard
        self.zstd = zstandard
        self.samples = [
            nbt_root([
                (3, b"DataVersion", nbt_int(3955)),
                (8, b"Status", nbt_string(b"minecraft:full")),
                (8, b"biome", nbt_string(f"minecraft:plains_variant_{i % 3}".encode("ascii"))),
                (7, b"pad", nbt_bytes(b"minecraft:stone:" * 64 + bytes([i % 256]) * 16)),
            ])
            for i in range(24)
        ]
        self.dict_obj = zstandard.train_dictionary(16384, self.samples)
        self.raw_dict = self.dict_obj.as_bytes()
        c_plain = zstandard.ZstdCompressor(level=15, write_content_size=True, write_checksum=True)
        self.packed_dict = c_plain.compress(self.raw_dict)
        self.c_plain = c_plain
        self.c_dict = zstandard.ZstdCompressor(
            level=15, dict_data=self.dict_obj, write_content_size=True, write_checksum=True)

    def test_v3_roundtrip_codec_6_and_7_with_heightmaps(self):
        ws = [60 + (i % 17) for i in range(256)]
        hm_payload = build_heightmaps_payload({"WORLD_SURFACE": ws})
        chunk6_nbt = nbt_root([
            (3, b"DataVersion", nbt_int(3955)),
            (10, restore_world.HEIGHTMAP_KEY, make_heightmap_marker(hm_payload)),
        ])
        expected6 = nbt_root([
            (3, b"DataVersion", nbt_int(3955)),
            (10, b"Heightmaps", nbt_compound([(12, b"WORLD_SURFACE", pack_heightmap_longs(ws))])),
        ])
        chunk7_nbt = self.samples[0]

        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            src = base / "world"
            (src / "region").mkdir(parents=True)
            build_cqs(src / "region" / "r.0.0.cqs", version=3,
                      dictionary=self.packed_dict, dict_codec=6,
                      chunks=[
                          (0, self.c_plain.compress(chunk6_nbt), 6, 100),
                          (1, self.c_dict.compress(chunk7_nbt), 7, 200),
                      ])
            dst = base / "restored"
            changed = restore_world.restore_world(src, dst)
            self.assertEqual(changed, 1)
            self.assertEqual(read_mca_chunk(dst / "region" / "r.0.0.mca", 0), expected6)
            self.assertEqual(read_mca_chunk(dst / "region" / "r.0.0.mca", 1), chunk7_nbt)

            compact_dst = base / "compacted"
            restore_world.restore_world(src, compact_dst, compact=True)
            marker = (compact_dst / "region" / restore_world.MARKER).read_text(encoding="utf-8")
            self.assertIn("1/2/3", marker)
            self.assertTrue((compact_dst / "region" / "r.0.0.cqs").exists())

    def test_zstd_rejections(self):
        sample = self.samples[0]
        frame = self.c_plain.compress(sample)
        dict_frame = self.c_dict.compress(sample)
        # Trailing bytes & concatenated frames
        with self.assertRaises(restore_world.FormatError):
            restore_world.decompress_zstd(frame + b"\x00", None)
        with self.assertRaises(restore_world.FormatError):
            restore_world.decompress_zstd(frame + frame, None)
        # Unknown content size
        no_size = self.zstd.ZstdCompressor(level=3, write_content_size=False).compress(sample)
        with self.assertRaises(restore_world.FormatError):
            restore_world.decompress_zstd(no_size, None)
        # Over maximum
        with self.assertRaises(restore_world.FormatError):
            restore_world.decompress_zstd(frame, None, maximum=len(sample) - 1)
        # Dict ID mismatch / unexpected dict ID
        with self.assertRaises(restore_world.FormatError):
            restore_world.decompress_zstd(dict_frame, None)
        other_dict = self.zstd.train_dictionary(16384, [b"other" * 200 + bytes([i]) for i in range(24)]).as_bytes()
        with self.assertRaises(restore_world.FormatError):
            restore_world.decompress_zstd(dict_frame, other_dict)
        # Bad dictionary magic
        bad_dict_raw = b"\x00\x00\x00\x00" + self.raw_dict[4:]
        with self.assertRaises(restore_world.FormatError):
            restore_world.read_dictionary(self.c_plain.compress(bad_dict_raw), dict_codec=6)
        # Undersized raw dictionary (< 1024 bytes)
        tiny_dict_raw = b"\x37\xa4\x30\xec" + struct.pack("<I", 42) + b"\x00" * 16
        with self.assertRaises(restore_world.FormatError):
            restore_world.read_dictionary(self.c_plain.compress(tiny_dict_raw), dict_codec=6)
        # Zero-length Zstd frame decodes cleanly instead of ValueError
        empty_frame = self.c_plain.compress(b"")
        self.assertEqual(restore_world.decompress_zstd(empty_frame, None), b"")
        # Forbid v2 markers inside codec 6/7
        v2_marker_nbt = nbt_root([(10, restore_world.KEY, nbt_compound([]))])
        with self.assertRaises(restore_world.FormatError):
            restore_world.restore_compact_chunk(self.c_plain.compress(v2_marker_nbt), 6, None)
        with self.assertRaises(restore_world.FormatError):
            restore_world.restore_compact_chunk(self.c_dict.compress(v2_marker_nbt), 7, self.raw_dict)


def build_journal_v2(tx_id, target_id, source_id, rx, rz, fingerprint):
    body = struct.pack(">8sI16s16s16sii32s",
                       b"CSQMIG01", 2, tx_id, target_id, source_id, rx, rz, fingerprint)
    assert len(body) == 100
    return body + struct.pack(">I", zlib.crc32(body))


class PendingUpgradeJournalTests(unittest.TestCase):
    def test_journal_v2_blocks_restore_and_compact(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            src = base / "world"
            (src / "region").mkdir(parents=True)
            build_cqs(src / "region" / "r.0.0.cqs", version=3)
            journal = build_journal_v2(
                uuid.uuid4().bytes,
                uuid.uuid4().bytes,
                uuid.uuid4().bytes,
                0, 0, b"\xab" * 32,
            )
            self.assertEqual(len(journal), 104)
            (src / "region" / "r.0.0.cqs.migrating").write_bytes(journal)

            with self.assertRaises(restore_world.FormatError) as restore_ctx:
                restore_world.restore_world(src, base / "restored")
            self.assertIn("migration/upgrade", str(restore_ctx.exception))
            self.assertIn("0.7.0+", str(restore_ctx.exception))

            with self.assertRaises(restore_world.FormatError) as compact_ctx:
                restore_world.restore_world(src, base / "compacted", compact=True)
            self.assertIn("migration/upgrade", str(compact_ctx.exception))


if __name__ == "__main__":
    unittest.main()
