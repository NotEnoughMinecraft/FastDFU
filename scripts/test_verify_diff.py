#!/usr/bin/env python3
"""Synthetic self-tests for verify_diff.py (zero Minecraft assets required)."""

from __future__ import annotations

import gzip
from pathlib import Path
import struct
import sys
import tempfile
import unittest
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_diff as vd  # noqa: E402


# Minimal NBT binary encoder for synthetic tests
def _enc_str(raw: bytes) -> bytes:
    return struct.pack(">H", len(raw)) + raw


def enc_tag_payload(tag_type: int, value) -> bytes:
    if tag_type == vd.TAG_BYTE:
        return struct.pack(">b", value)
    if tag_type == vd.TAG_SHORT:
        return struct.pack(">h", value)
    if tag_type == vd.TAG_INT:
        return struct.pack(">i", value)
    if tag_type == vd.TAG_LONG:
        return struct.pack(">q", value)
    if tag_type == vd.TAG_FLOAT:
        if isinstance(value, bytes):
            assert len(value) == 4
            return value
        return struct.pack(">f", value)
    if tag_type == vd.TAG_DOUBLE:
        if isinstance(value, bytes):
            assert len(value) == 8
            return value
        return struct.pack(">d", value)
    if tag_type == vd.TAG_BYTE_ARRAY:
        return struct.pack(">i", len(value)) + bytes(value)
    if tag_type == vd.TAG_STRING:
        if isinstance(value, str):
            value = value.encode("utf-8")
        return _enc_str(value)
    if tag_type == vd.TAG_LIST:
        elem_type, items = value
        out = bytearray([elem_type])
        out.extend(struct.pack(">i", len(items)))
        for item in items:
            out.extend(enc_tag_payload(elem_type, item))
        return bytes(out)
    if tag_type == vd.TAG_COMPOUND:
        out = bytearray()
        for k, (tt, vv) in value.items():
            kb = k.encode("utf-8") if isinstance(k, str) else k
            out.append(tt)
            out.extend(_enc_str(kb))
            out.extend(enc_tag_payload(tt, vv))
        out.append(vd.TAG_END)
        return bytes(out)
    if tag_type == vd.TAG_INT_ARRAY:
        return struct.pack(">i", len(value)) + b"".join(struct.pack(">i", x) for x in value)
    if tag_type == vd.TAG_LONG_ARRAY:
        return struct.pack(">i", len(value)) + b"".join(struct.pack(">q", x) for x in value)
    raise ValueError(f"unsupported tag {tag_type}")


def enc_nbt_root(value: dict, root_name: bytes = b"") -> bytes:
    return bytes([vd.TAG_COMPOUND]) + _enc_str(root_name) + enc_tag_payload(vd.TAG_COMPOUND, value)


def _encode_lz4_with_match(raw: bytes) -> bytes:
    """Encode a synthetic LZ4 block containing a literal run + repeating match."""
    # Construct compressed payload manually: literal "abcd" (4 bytes), match offset=4, len=8 (4+4)
    # Wait: generic helper tests overlapping copy too!
    assert raw == b"abcdabcdabcd"
    blk = bytes([
        (4 << 4) | 4,  # lit_len=4, match_len-4=4 => match_len=8
        *b"abcd",
        4, 0,  # offset=4 LE
    ])
    chk = vd.xxhash32(raw, vd.XXHASH32_DEFAULT_SEED) & vd.XXHASH32_MASK_28
    level = 6
    out = bytearray()
    out.extend(vd.LZ4_JAVA_MAGIC)
    out.extend(struct.pack("<BIII", vd.LZ4_JAVA_METHOD_LZ4 | level, len(blk), len(raw), chk))
    out.extend(blk)
    out.extend(vd.LZ4_JAVA_MAGIC)
    out.extend(struct.pack("<BIII", vd.LZ4_JAVA_METHOD_RAW | level, 0, 0, 0))
    return bytes(out)


def write_region(path: Path, chunks: dict[tuple[int, int], tuple[int, bytes, int, bool]]) -> None:
    """Write a synthetic .mca file.

    chunks maps (lx, lz) -> (comp_id, compressed_payload, timestamp, external_mcc).
    """
    locs = bytearray(4096)
    tss = bytearray(4096)
    body = bytearray()
    next_sector = 2
    rc = vd._region_coords_from_filename(path.name) or (0, 0)

    path.parent.mkdir(parents=True, exist_ok=True)
    for (lx, lz), (comp_id, payload, ts, external) in sorted(chunks.items()):
        slot = lx + lz * 32
        struct.pack_into(">I", tss, slot * 4, ts)
        if external:
            cx = rc[0] * 32 + lx
            cz = rc[1] * 32 + lz
            mcc = path.parent / f"c.{cx}.{cz}.mcc"
            mcc.write_bytes(payload)
            entry = struct.pack(">IB", 1, comp_id | vd.EXTERNAL_FLAG)
        else:
            entry = struct.pack(">IB", len(payload) + 1, comp_id) + payload
        pad = (-len(entry)) % 4096
        sectors = (len(entry) + pad) // 4096
        struct.pack_into(">I", locs, slot * 4, (next_sector << 8) | sectors)
        body.extend(entry)
        body.extend(b"\x00" * pad)
        next_sector += sectors

    path.write_bytes(bytes(locs) + bytes(tss) + bytes(body))


class VerifyDiffTests(unittest.TestCase):
    def _diff(self, a: dict, b: dict) -> tuple[int, list[str]]:
        da = vd.parse_nbt(enc_nbt_root(a))
        db = vd.parse_nbt(enc_nbt_root(b))
        return vd.diff_nbt_documents(da, db, max_diffs=20)

    def test_identical_different_key_order(self):
        a = {"x": (vd.TAG_INT, 1), "y": (vd.TAG_STRING, b"hi")}
        b = {"y": (vd.TAG_STRING, b"hi"), "x": (vd.TAG_INT, 1)}
        cnt, diffs = self._diff(a, b)
        self.assertEqual(cnt, 0, diffs)

    def test_wrong_tag_type_int_vs_short(self):
        cnt, diffs = self._diff({"v": (vd.TAG_INT, 7)}, {"v": (vd.TAG_SHORT, 7)})
        self.assertEqual(cnt, 1)
        self.assertIn("tag type mismatch", diffs[0])

    def test_float_signed_zero(self):
        pos = struct.pack(">I", 0x00000000)
        neg = struct.pack(">I", 0x80000000)
        cnt, diffs = self._diff({"f": (vd.TAG_FLOAT, pos)}, {"f": (vd.TAG_FLOAT, neg)})
        self.assertEqual(cnt, 1)
        self.assertIn("0x00000000", diffs[0])
        self.assertIn("0x80000000", diffs[0])

    def test_double_signed_zero(self):
        pos = struct.pack(">Q", 0x0000000000000000)
        neg = struct.pack(">Q", 0x8000000000000000)
        cnt, diffs = self._diff({"d": (vd.TAG_DOUBLE, pos)}, {"d": (vd.TAG_DOUBLE, neg)})
        self.assertEqual(cnt, 1)
        self.assertIn("0x8000000000000000", diffs[0])

    def test_nan_payload_diff(self):
        nan1 = struct.pack(">I", 0x7FC00001)
        nan2 = struct.pack(">I", 0x7FC00002)
        cnt, diffs = self._diff({"n": (vd.TAG_FLOAT, nan1)}, {"n": (vd.TAG_FLOAT, nan2)})
        self.assertEqual(cnt, 1)
        self.assertIn("0x7fc00001", diffs[0])
        self.assertIn("0x7fc00002", diffs[0])

        dnan1 = struct.pack(">Q", 0x7FF8000000000001)
        dnan2 = struct.pack(">Q", 0x7FF8000000000009)
        cnt2, _ = self._diff({"dn": (vd.TAG_DOUBLE, dnan1)}, {"dn": (vd.TAG_DOUBLE, dnan2)})
        self.assertEqual(cnt2, 1)

    def test_list_order_diff(self):
        a = {"l": (vd.TAG_LIST, (vd.TAG_INT, [1, 2]))}
        b = {"l": (vd.TAG_LIST, (vd.TAG_INT, [2, 1]))}
        cnt, diffs = self._diff(a, b)
        self.assertEqual(cnt, 2)
        self.assertIn("[0]", diffs[0])

    def test_empty_list_element_type_diff(self):
        a = {"l": (vd.TAG_LIST, (vd.TAG_END, []))}
        b = {"l": (vd.TAG_LIST, (vd.TAG_COMPOUND, []))}
        cnt, diffs = self._diff(a, b)
        self.assertEqual(cnt, 1)
        self.assertIn("element type mismatch", diffs[0])

    def test_missing_and_extra_compound_key(self):
        a = {"keep": (vd.TAG_BYTE, 1), "only_a": (vd.TAG_BYTE, 2)}
        b = {"keep": (vd.TAG_BYTE, 1), "only_b": (vd.TAG_BYTE, 3)}
        cnt, diffs = self._diff(a, b)
        self.assertEqual(cnt, 2)
        joined = "\n".join(diffs)
        self.assertIn("missing in B", joined)
        self.assertIn("extra in B", joined)

    def test_mutf8_embedded_nul_and_surrogate_bytes(self):
        # MUTF-8 embedded NUL is 0xC0 0x80; distinct from raw 0x00 and empty string.
        s_mutf8_nul = b"a\xc0\x80b"
        s_raw_nul = b"a\x00b"
        s_cesu8 = b"\xed\xa0\xbd\xed\xb8\x80"  # U+1F600 in CESU-8 / MUTF-8
        s_utf8 = "😀".encode("utf-8")

        cnt1, _ = self._diff({"s": (vd.TAG_STRING, s_mutf8_nul)}, {"s": (vd.TAG_STRING, s_raw_nul)})
        self.assertEqual(cnt1, 1)
        cnt2, _ = self._diff({"s": (vd.TAG_STRING, s_cesu8)}, {"s": (vd.TAG_STRING, s_utf8)})
        self.assertEqual(cnt2, 1)
        # Round-trip identical embedded NUL key and value
        cnt3, _ = self._diff({s_mutf8_nul: (vd.TAG_STRING, s_mutf8_nul)}, {s_mutf8_nul: (vd.TAG_STRING, s_mutf8_nul)})
        self.assertEqual(cnt3, 0)

    def test_array_types_and_diff(self):
        cnt, diffs = self._diff(
            {"ia": (vd.TAG_INT_ARRAY, [1, -2, 3])},
            {"ia": (vd.TAG_INT_ARRAY, [1, -99, 3])},
        )
        self.assertEqual(cnt, 1)
        self.assertIn("index 1: -2 vs -99", diffs[0])

        cnt_t, _ = self._diff(
            {"x": (vd.TAG_BYTE_ARRAY, b"\x01\x02")},
            {"x": (vd.TAG_INT_ARRAY, [1, 2])},
        )
        self.assertEqual(cnt_t, 1)

    def test_root_name_and_trailing_bytes(self):
        ra = vd.parse_nbt(enc_nbt_root({"a": (vd.TAG_INT, 1)}, b"A"))
        rb = vd.parse_nbt(enc_nbt_root({"a": (vd.TAG_INT, 1)}, b"B"))
        cnt, _ = vd.diff_nbt_documents(ra, rb)
        self.assertEqual(cnt, 1)

        ta = vd.parse_nbt(enc_nbt_root({"a": (vd.TAG_INT, 1)}) + b"\x99")
        tb = vd.parse_nbt(enc_nbt_root({"a": (vd.TAG_INT, 1)}))
        cnt2, diffs2 = vd.diff_nbt_documents(ta, tb)
        self.assertEqual(cnt2, 1)
        self.assertIn("$trailing", diffs2[0])

    def test_lz4_stream_decoding_raw_and_match(self):
        # Raw block stream
        raw_payload = b"hello world " * 5000  # > 64 KiB -> multi-block
        stream = vd.compress_lz4_java_raw_block_stream(raw_payload, block_size=4096)
        dec, unused = vd.decompress_lz4_java_stream(stream)
        self.assertEqual(dec, raw_payload)
        self.assertEqual(unused, b"")

        # Compressed LZ4 block with overlapping copy (offset=4, match_len=8)
        rep = b"abcdabcdabcd"
        stream2 = _encode_lz4_with_match(rep)
        dec2, unused2 = vd.decompress_lz4_java_stream(stream2)
        self.assertEqual(dec2, rep)
        self.assertEqual(unused2, b"")

        # Corrupted checksum must fail
        bad = bytearray(stream2)
        bad[17] ^= 0x01
        with self.assertRaises(ValueError):
            vd.decompress_lz4_java_stream(bytes(bad))

        # Single-byte RLE overlapping copy (offset=1)
        rle_src = bytes([(1 << 4) | 10, ord("Z"), 1, 0])
        self.assertEqual(vd.decompress_lz4_block(rle_src, 15), b"Z" * 15)

        # Literal-only LZ4 block helper
        nbt_bytes = enc_nbt_root({"ok": (vd.TAG_BYTE, 1)})
        dec3, _ = vd.decompress_lz4_java_stream(vd.compress_lz4_java_lz4_block(nbt_bytes))
        self.assertEqual(dec3, nbt_bytes)

    def test_region_codecs_and_external_mcc_and_meta_separation(self):
        with tempfile.TemporaryDirectory() as td:
            root_a = Path(td) / "a"
            root_b = Path(td) / "b"
            nbt_same_1 = enc_nbt_root({"k1": (vd.TAG_INT, 1), "k2": (vd.TAG_STRING, b"v")})
            nbt_same_2 = enc_nbt_root({"k2": (vd.TAG_STRING, b"v"), "k1": (vd.TAG_INT, 1)})
            nbt_diff = enc_nbt_root({"k1": (vd.TAG_INT, 2), "k2": (vd.TAG_STRING, b"v")})

            # Slot (0,0): gzip vs lz4, different timestamp, semantically equal (key order swapped)
            # Slot (1,0): zlib vs uncompressed, semantically equal
            # Slot (2,0): external .mcc identical
            # Slot (3,0): external .mcc differing
            write_region(
                root_a / "region" / "r.-1.0.mca",
                {
                    (0, 0): (vd.COMP_GZIP, gzip.compress(nbt_same_1), 100, False),
                    (1, 0): (vd.COMP_ZLIB, zlib.compress(nbt_same_1), 200, False),
                    (2, 0): (vd.COMP_ZLIB, zlib.compress(nbt_same_1), 300, True),
                    (3, 0): (vd.COMP_LZ4, vd.compress_lz4_java_lz4_block(nbt_same_1), 400, True),
                },
            )
            write_region(
                root_b / "region" / "r.-1.0.mca",
                {
                    (0, 0): (vd.COMP_LZ4, vd.compress_lz4_java_lz4_block(nbt_same_2), 999, False),
                    (1, 0): (vd.COMP_NONE, nbt_same_2, 200, False),
                    (2, 0): (vd.COMP_ZLIB, zlib.compress(nbt_same_2), 300, True),
                    (3, 0): (vd.COMP_LZ4, vd.compress_lz4_java_lz4_block(nbt_diff), 400, True),
                },
            )

            # Matching .dat with gzip vs raw wrapper
            (root_a / "level.dat").write_bytes(gzip.compress(nbt_same_1))
            (root_b / "level.dat").write_bytes(nbt_same_2)

            rep = vd.compare_paths(root_a, root_b)
            self.assertTrue(rep.has_semantic_failures())
            self.assertEqual(rep.chunks_compared, 4)
            self.assertEqual(rep.chunks_semantic_match, 3)
            self.assertEqual(rep.chunks_mismatched, 1)
            self.assertEqual(rep.meta_timestamp_diffs, 1)
            self.assertEqual(rep.meta_compression_diffs, 2)
            self.assertEqual(rep.meta_dat_wrapper_diffs, 1)
            # Referenced .mcc files must not be double-counted as separate raw mismatches
            self.assertEqual(rep.files_compared, 2)
            # World coordinates for r.-1.0 slot (3,0) => chunk(-29, 0)
            self.assertIn("chunk(-29,0)", rep.files_mismatched[0]["diffs"][0])

    def test_duplicate_compound_key_rejected(self):
        # Craft compound with duplicate key "dup"
        bad = bytearray([vd.TAG_COMPOUND, 0, 0])
        bad.extend(bytes([vd.TAG_INT]) + _enc_str(b"dup") + struct.pack(">i", 1))
        bad.extend(bytes([vd.TAG_INT]) + _enc_str(b"dup") + struct.pack(">i", 2))
        bad.append(vd.TAG_END)
        with self.assertRaises(vd.NbtParseError):
            vd.parse_nbt(bytes(bad))

    def test_external_vs_inline_mcc_and_nested_lists(self):
        with tempfile.TemporaryDirectory() as td:
            root_a = Path(td) / "a"
            root_b = Path(td) / "b"
            nbt = enc_nbt_root({
                "grid": (
                    vd.TAG_LIST,
                    (
                        vd.TAG_LIST,
                        [
                            (vd.TAG_INT, [1, 2]),
                            (vd.TAG_INT, []),
                        ],
                    ),
                ),
                "empty_comp": (vd.TAG_LIST, (vd.TAG_COMPOUND, [])),
                "ents": (vd.TAG_LIST, (vd.TAG_COMPOUND, [{"id": (vd.TAG_STRING, b"minecraft:pig")}])),
            })
            write_region(root_a / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(nbt), 10, True)})
            write_region(root_b / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(nbt), 10, False)})
            rep = vd.compare_paths(root_a, root_b)
            self.assertFalse(rep.has_semantic_failures())
            self.assertEqual(rep.meta_external_flag_diffs, 1)
            self.assertEqual(rep.files_missing_in_b, [])

    def test_lz4_overlapping_offset_non_one(self):
        # Literal "XYZ" (3), match offset=3, match_len=10 (6+4) => "XYZXYZXYZXYZX" (len 13)
        src = bytes([(3 << 4) | 6, *b"XYZ", 3, 0])
        self.assertEqual(vd.decompress_lz4_block(src, 13), b"XYZXYZXYZXYZX")

    def test_xxhash32_known_empty_and_short(self):
        # Standard XXH32 test vectors with seed=0
        self.assertEqual(vd.xxhash32(b"", 0), 0x02CC5D05)
        self.assertEqual(vd.xxhash32(b"abc", 0), 0x32D153FF)
        self.assertEqual(vd.xxhash32(b"abcdefghijklmnopqrstuvwxyz", 0), 0x63A14D5F)

    def test_invalid_ignore_nbt_regex_raises_value_error(self):
        with tempfile.TemporaryDirectory() as td:
            root_a = Path(td) / "a"
            root_b = Path(td) / "b"
            root_a.mkdir()
            root_b.mkdir()
            with self.assertRaises(ValueError):
                vd.compare_paths(root_a, root_b, ignore_nbt_paths=["[unclosed"])

    def test_identical_corrupt_region_not_semantic_match(self):
        with tempfile.TemporaryDirectory() as td:
            root_a = Path(td) / "a"
            root_b = Path(td) / "b"
            # Construct a valid 8 KiB header pointing to offset 2 with truncated/invalid chunk length.
            buf = bytearray(8192 + 4096)
            struct.pack_into(">I", buf, 0, (2 << 8) | 1)
            struct.pack_into(">I", buf, 8192, 0)  # invalid length 0
            for root in (root_a, root_b):
                rdir = root / "region"
                rdir.mkdir(parents=True)
                (rdir / "r.0.0.mca").write_bytes(buf)
            rep = vd.compare_paths(root_a, root_b)
            self.assertTrue(rep.has_semantic_failures())
            self.assertEqual(rep.chunks_errors, 1)
            self.assertEqual(rep.chunks_semantic_match, 0)

    def test_duplicate_compound_key_allowed_last_wins(self):
        dup = bytearray([vd.TAG_COMPOUND, 0, 0])
        dup.extend(bytes([vd.TAG_INT]) + _enc_str(b"dup") + struct.pack(">i", 1))
        dup.extend(bytes([vd.TAG_INT]) + _enc_str(b"dup") + struct.pack(">i", 2))
        dup.append(vd.TAG_END)
        seen: list[str] = []
        doc = vd.parse_nbt(bytes(dup), allow_duplicate_keys=True, duplicate_keys=seen)
        self.assertEqual(doc.root_value[b"dup"].value, 2)
        self.assertEqual(len(seen), 1)

        with tempfile.TemporaryDirectory() as td:
            root_a = Path(td) / "a"
            root_b = Path(td) / "b"
            canonical = enc_nbt_root({"dup": (vd.TAG_INT, 2)})
            write_region(root_a / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(bytes(dup)), 10, False)})
            write_region(root_b / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(canonical), 10, False)})

            strict_rep = vd.compare_paths(root_a, root_b)
            self.assertTrue(strict_rep.has_semantic_failures())
            self.assertEqual(strict_rep.chunks_errors, 1)

            allow_rep = vd.compare_paths(root_a, root_b, allow_duplicate_keys=True)
            self.assertFalse(allow_rep.has_semantic_failures())
            self.assertEqual(allow_rep.chunks_semantic_match, 1)
            self.assertTrue(any("duplicate compound key" in w for w in allow_rep.warnings))

            # CLI flag path
            self.assertEqual(vd.main([str(root_a), str(root_b), "--allow-duplicate-keys", "--quiet"]), 0)


if __name__ == "__main__":
    unittest.main()
