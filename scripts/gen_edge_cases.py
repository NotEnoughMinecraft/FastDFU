#!/usr/bin/env python3
"""Generate edge-case torture saves strictly under .local/runs/edge-cases/.

Reuses real chunks and level.dat files from .local/runs/seed-worlds/<ver>/ so
every generated save stays gitignored and realistic for vanilla 26.4.1 and
FastDFU parity testing. Zero external dependencies (Python 3 stdlib only).
"""

from __future__ import annotations

import argparse
import gzip
import json
from pathlib import Path
import random
import shutil
import struct
import sys
import zipfile
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_diff as vd  # noqa: E402


# ---------------------------------------------------------------------------
# Binary NBT encoder matching verify_diff AST losslessly
# ---------------------------------------------------------------------------


def _enc_mutf8(raw: bytes) -> bytes:
    if len(raw) > 65535:
        raise ValueError(f"MUTF-8 byte length {len(raw)} exceeds uint16 max 65535")
    return struct.pack(">H", len(raw)) + raw


def encode_nbt_payload(tag_type: int, value, out: bytearray) -> None:
    if tag_type == vd.TAG_BYTE:
        out.extend(struct.pack(">b", value))
    elif tag_type == vd.TAG_SHORT:
        out.extend(struct.pack(">h", value))
    elif tag_type == vd.TAG_INT:
        out.extend(struct.pack(">i", value))
    elif tag_type == vd.TAG_LONG:
        out.extend(struct.pack(">q", value))
    elif tag_type == vd.TAG_FLOAT:
        if isinstance(value, (bytes, bytearray)):
            assert len(value) == 4
            out.extend(value)
        else:
            out.extend(struct.pack(">f", value))
    elif tag_type == vd.TAG_DOUBLE:
        if isinstance(value, (bytes, bytearray)):
            assert len(value) == 8
            out.extend(value)
        else:
            out.extend(struct.pack(">d", value))
    elif tag_type == vd.TAG_BYTE_ARRAY:
        out.extend(struct.pack(">i", value.count))
        out.extend(value.raw)
    elif tag_type == vd.TAG_STRING:
        out.extend(_enc_mutf8(value))
    elif tag_type == vd.TAG_LIST:
        out.append(value.elem_type)
        out.extend(struct.pack(">i", len(value.items)))
        for item in value.items:
            encode_nbt_payload(value.elem_type, item.value, out)
    elif tag_type == vd.TAG_COMPOUND:
        for k, tag in value.items():
            out.append(tag.tag_type)
            out.extend(_enc_mutf8(k))
            encode_nbt_payload(tag.tag_type, tag.value, out)
        out.append(vd.TAG_END)
    elif tag_type == vd.TAG_INT_ARRAY:
        out.extend(struct.pack(">i", value.count))
        out.extend(value.raw)
    elif tag_type == vd.TAG_LONG_ARRAY:
        out.extend(struct.pack(">i", value.count))
        out.extend(value.raw)
    else:
        raise ValueError(f"unsupported tag type {tag_type}")


def encode_nbt(doc: vd.NbtDocument) -> bytes:
    out = bytearray([doc.root_type])
    if doc.root_type != vd.TAG_END:
        out.extend(_enc_mutf8(doc.root_name))
        encode_nbt_payload(doc.root_type, doc.root_value, out)
    return bytes(out)


def t_byte(v: int) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_BYTE, v)


def t_short(v: int) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_SHORT, v)


def t_int(v: int) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_INT, v)


def t_long(v: int) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_LONG, v)


def t_float_bits(bits: int) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_FLOAT, struct.pack(">I", bits))


def t_double_bits(bits: int) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_DOUBLE, struct.pack(">Q", bits))


def t_str(s: str | bytes) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_STRING, s.encode("utf-8") if isinstance(s, str) else s)


def t_byte_array(raw: bytes) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_BYTE_ARRAY, vd.NbtArray(len(raw), raw))


def t_int_array(vals: list[int]) -> vd.NbtTag:
    raw = b"".join(struct.pack(">i", x) for x in vals)
    return vd.NbtTag(vd.TAG_INT_ARRAY, vd.NbtArray(len(vals), raw))


def t_long_array(vals: list[int]) -> vd.NbtTag:
    raw = b"".join(struct.pack(">q", x) for x in vals)
    return vd.NbtTag(vd.TAG_LONG_ARRAY, vd.NbtArray(len(vals), raw))


def t_list(elem_type: int, items: list[vd.NbtTag]) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_LIST, vd.NbtList(elem_type, items))


def t_comp(d: dict[bytes, vd.NbtTag]) -> vd.NbtTag:
    return vd.NbtTag(vd.TAG_COMPOUND, d)


def doc_of(d: dict[bytes, vd.NbtTag]) -> vd.NbtDocument:
    return vd.NbtDocument(vd.TAG_COMPOUND, b"", d)


def write_dat_gz(path: Path, d: dict[bytes, vd.NbtTag]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(gzip.compress(encode_nbt(doc_of(d))))


def read_dat_doc(path: Path) -> vd.NbtDocument:
    _, raw, _ = vd.decode_dat_file(path)
    return vd.parse_nbt(raw)


def _compress_lz4_block(src: bytes) -> bytes:
    """Minimal pure-Python LZ4 block compressor (4-byte hash table, greedy matches)."""
    n = len(src)
    if n == 0:
        return b""
    out = bytearray()
    ht: dict[bytes, int] = {}
    anchor = 0
    pos = 0
    limit = n - 12  # reserve trailing literals safely

    def emit_literals(lit: bytes, match_extra_len: int | None) -> None:
        lit_len = len(lit)
        tok_lit = lit_len if lit_len < 15 else 15
        tok_mat = 0 if match_extra_len is None else (match_extra_len if match_extra_len < 15 else 15)
        out.append((tok_lit << 4) | tok_mat)
        if lit_len >= 15:
            rem = lit_len - 15
            while rem >= 255:
                out.append(255)
                rem -= 255
            out.append(rem)
        out.extend(lit)

    while pos < limit:
        key = src[pos : pos + 4]
        ref = ht.get(key)
        ht[key] = pos
        if ref is not None and 0 < pos - ref <= 65535 and src[ref : ref + 4] == key:
            ml = 4
            max_ml = n - 5 - pos
            while ml < max_ml and src[ref + ml] == src[pos + ml]:
                ml += 1
            emit_literals(src[anchor:pos], ml - 4)
            off = pos - ref
            out.append(off & 0xFF)
            out.append((off >> 8) & 0xFF)
            if ml - 4 >= 15:
                rem = (ml - 4) - 15
                while rem >= 255:
                    out.append(255)
                    rem -= 255
                out.append(rem)
            pos += ml
            anchor = pos
        else:
            pos += 1

    emit_literals(src[anchor:n], None)
    return bytes(out)


def compress_lz4_java_stream(data: bytes, block_size: int = 65536, force_raw: bool = False) -> bytes:
    """Encode bytes using exact net.jpountz.lz4.LZ4BlockOutputStream framing."""
    level = 0
    size = 1 << 10
    while size < block_size and level < 15:
        size <<= 1
        level += 1
    out = bytearray()
    for off in range(0, len(data), size):
        blk = data[off : off + size]
        chk = vd.xxhash32(blk, vd.XXHASH32_DEFAULT_SEED) & vd.XXHASH32_MASK_28
        if not force_raw:
            comp = _compress_lz4_block(blk)
            if len(comp) < len(blk):
                out.extend(vd.LZ4_JAVA_MAGIC)
                out.extend(struct.pack("<BIII", vd.LZ4_JAVA_METHOD_LZ4 | level, len(comp), len(blk), chk))
                out.extend(comp)
                continue
        out.extend(vd.LZ4_JAVA_MAGIC)
        out.extend(struct.pack("<BIII", vd.LZ4_JAVA_METHOD_RAW | level, len(blk), len(blk), chk))
        out.extend(blk)
    out.extend(vd.LZ4_JAVA_MAGIC)
    out.extend(struct.pack("<BIII", vd.LZ4_JAVA_METHOD_RAW | level, 0, 0, 0))
    return bytes(out)


def compress_chunk(comp_id: int, raw_nbt: bytes) -> bytes:
    if comp_id == vd.COMP_GZIP:
        return gzip.compress(raw_nbt)
    if comp_id == vd.COMP_ZLIB:
        return zlib.compress(raw_nbt)
    if comp_id == vd.COMP_NONE:
        return raw_nbt
    if comp_id == vd.COMP_LZ4:
        return compress_lz4_java_stream(raw_nbt, block_size=65536, force_raw=False)
    raise ValueError(f"unsupported codec {comp_id}")


def write_mca(
    path: Path,
    entries: dict[tuple[int, int], tuple[int, bytes, int, bool]],
    corrupt_slots: dict[tuple[int, int], tuple[int, int]] | None = None,
) -> None:
    """Write an .mca file.

    entries: (lx, lz) -> (comp_id, compressed_payload, timestamp, external_mcc)
    corrupt_slots: optional (lx, lz) -> (raw_loc_u32, timestamp) injected in header.
    """
    locs = bytearray(4096)
    tss = bytearray(4096)
    body = bytearray()
    next_sector = 2
    rc = vd._region_coords_from_filename(path.name) or (0, 0)
    path.parent.mkdir(parents=True, exist_ok=True)

    for (lx, lz), (comp_id, payload, ts, external) in sorted(entries.items()):
        slot = lx + lz * 32
        struct.pack_into(">I", tss, slot * 4, ts)
        if external:
            cx = rc[0] * 32 + lx
            cz = rc[1] * 32 + lz
            (path.parent / f"c.{cx}.{cz}.mcc").write_bytes(payload)
            entry = struct.pack(">IB", 1, comp_id | vd.EXTERNAL_FLAG)
        else:
            entry = struct.pack(">IB", len(payload) + 1, comp_id) + payload
        pad = (-len(entry)) % 4096
        sectors = (len(entry) + pad) // 4096
        if sectors >= 256:
            raise ValueError(
                f"inline chunk ({lx},{lz}) needs {sectors} sectors (>=256); mark external=True"
            )
        struct.pack_into(">I", locs, slot * 4, (next_sector << 8) | sectors)
        body.extend(entry)
        body.extend(b"\x00" * pad)
        next_sector += sectors

    if corrupt_slots:
        for (lx, lz), (raw_loc, ts) in corrupt_slots.items():
            slot = lx + lz * 32
            struct.pack_into(">I", locs, slot * 4, raw_loc)
            struct.pack_into(">I", tss, slot * 4, ts)

    path.write_bytes(bytes(locs) + bytes(tss) + bytes(body))


def load_real_chunks(mca_path: Path, count: int) -> list[tuple[int, int, vd.NbtDocument, int]]:
    """Read up to `count` real chunks from a seed world .mca file."""
    slots, _, _ = vd.read_region_file(mca_path)
    out: list[tuple[int, int, vd.NbtDocument, int]] = []
    for idx in sorted(slots.keys()):
        s = slots[idx]
        if not s.present or s.error:
            continue
        raw, _, opaque = vd.decompress_chunk_payload(s.comp_id, s.payload)
        if opaque:
            continue
        doc = vd.parse_nbt(raw)
        out.append((idx & 31, idx >> 5, doc, s.timestamp))
        if len(out) >= count:
            break
    return out


def find_chunk_by_key(mca_path: Path, required_keys: list[bytes]) -> tuple[int, int, vd.NbtDocument, int] | None:
    slots, _, _ = vd.read_region_file(mca_path)
    for idx in sorted(slots.keys()):
        s = slots[idx]
        if not s.present or s.error:
            continue
        raw, _, opaque = vd.decompress_chunk_payload(s.comp_id, s.payload)
        if opaque:
            continue
        doc = vd.parse_nbt(raw)
        if all(k in doc.root_value for k in required_keys):
            return idx & 31, idx >> 5, doc, s.timestamp
    return None


def clone_doc(doc: vd.NbtDocument) -> vd.NbtDocument:
    return vd.parse_nbt(encode_nbt(doc))


def set_chunk_pos(doc: vd.NbtDocument, cx: int, cz: int) -> None:
    root = doc.root_value
    if b"Level" in root and root[b"Level"].tag_type == vd.TAG_COMPOUND:
        lvl = root[b"Level"].value
        lvl[b"xPos"] = t_int(cx)
        lvl[b"zPos"] = t_int(cz)
    else:
        root[b"xPos"] = t_int(cx)
        root[b"zPos"] = t_int(cz)


def init_base_from_seed(seed_dir: Path, out_dir: Path, copy_data: bool = True) -> None:
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    shutil.copy2(seed_dir / "level.dat", out_dir / "level.dat")
    if copy_data and (seed_dir / "data").is_dir():
        shutil.copytree(seed_dir / "data", out_dir / "data")


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate edge-case test saves under .local/runs/edge-cases/")
    parser.add_argument(
        "--seed-root",
        type=Path,
        default=Path(__file__).resolve().parent.parent / ".local" / "runs" / "seed-worlds",
    )
    parser.add_argument(
        "--out-root",
        type=Path,
        default=Path(__file__).resolve().parent.parent / ".local" / "runs" / "edge-cases",
    )
    args = parser.parse_args()

    sr = args.seed_root
    out = args.out_root
    out.mkdir(parents=True, exist_ok=True)

    s12 = sr / "1.12.2"
    s16 = sr / "1.16.5"
    s204 = sr / "1.20.4"
    s206 = sr / "1.20.6"
    s2111 = sr / "1.21.11"
    s2641 = sr / "26.4.1"

    for p in (s12, s16, s204, s206, s2111, s2641):
        if not p.is_dir():
            print(f"ERROR: missing seed world {p}", file=sys.stderr)
            return 1

    rng = random.Random(20260401)
    manifest: dict[str, dict] = {}

    # Helper chunks (only fetch counts actually indexed below).
    chunks_2111 = load_real_chunks(s2111 / "region" / "r.0.0.mca", 5)
    chunks_2641 = load_real_chunks(s2641 / "dimensions" / "minecraft" / "overworld" / "region" / "r.0.0.mca", 1)
    chunks_206 = load_real_chunks(s206 / "region" / "r.0.0.mca", 1)
    chunks_204 = load_real_chunks(s204 / "region" / "r.0.0.mca", 1)
    chunks_16 = load_real_chunks(s16 / "region" / "r.0.0.mca", 2)
    chunks_12 = load_real_chunks(s12 / "region" / "r.0.0.mca", 4)

    # 1. codecs: all 4 compression codecs (1 gzip, 2 zlib, 3 none, 4 lz4 [both 0x20 compressed & 0x10 raw])
    d_codecs = out / "codecs"
    init_base_from_seed(s2111, d_codecs)
    entries = {}
    codec_specs = [
        (0, 0, vd.COMP_GZIP, False, "gzip"),
        (1, 0, vd.COMP_ZLIB, False, "zlib"),
        (2, 0, vd.COMP_NONE, False, "none"),
        (3, 0, vd.COMP_LZ4, False, "lz4_block_0x20"),
        (4, 0, vd.COMP_LZ4, True, "lz4_raw_0x10"),
    ]
    for i, (lx, lz, cid, force_raw_lz4, _) in enumerate(codec_specs):
        doc = clone_doc(chunks_2111[i][2])
        set_chunk_pos(doc, lx, lz)
        raw = encode_nbt(doc)
        if force_raw_lz4:
            payload = vd.compress_lz4_java_raw_block_stream(raw, block_size=65536)
        else:
            payload = compress_chunk(cid, raw)
        entries[(lx, lz)] = (cid, payload, 1700000001 + i, False)
    write_mca(d_codecs / "region" / "r.0.0.mca", entries)
    manifest["codecs"] = {"base": "1.21.11", "chunks": 5, "codecs": [s[4] for s in codec_specs]}

    # 2. external-mcc: oversized external chunk + boundary 255-sector vs 256-sector + compressible shrink-back
    external_limit = 255 * vd.REGION_SECTOR_BYTES
    d_mcc = out / "external-mcc"
    init_base_from_seed(s2111, d_mcc)
    mcc_entries = {}
    # (0,0): incompressible > 1,044,480 B deflate payload -> stays external .mcc
    doc_big_incomp = clone_doc(chunks_2111[0][2])
    set_chunk_pos(doc_big_incomp, 0, 0)
    doc_big_incomp.root_value[b"fastdfu_big_incomp"] = t_byte_array(rng.randbytes(1_120_000))
    big_incomp_z = zlib.compress(encode_nbt(doc_big_incomp), level=1)
    if 5 + len(big_incomp_z) <= external_limit:
        raise RuntimeError("expected incompressible payload to exceed 255 sectors")
    mcc_entries[(0, 0)] = (vd.COMP_ZLIB, big_incomp_z, 1700000100, True)

    # (1,0): compressible zeros stored as COMP_NONE > 1,044,480 B -> external now, shrinks inline when deflated
    doc_shrink = clone_doc(chunks_2111[1][2])
    set_chunk_pos(doc_shrink, 1, 0)
    doc_shrink.root_value[b"fastdfu_shrink_zeros"] = t_byte_array(b"\x00" * 1_100_000)
    shrink_raw = encode_nbt(doc_shrink)
    if 5 + len(shrink_raw) <= external_limit:
        raise RuntimeError("expected uncompressed shrink payload to exceed 255 sectors")
    mcc_entries[(1, 0)] = (vd.COMP_NONE, shrink_raw, 1700000101, True)

    # (2,0): exact inline boundary: 5 + payload == 255 * REGION_SECTOR_BYTES (255 sectors exact)
    doc_b_in = clone_doc(chunks_2111[2][2])
    set_chunk_pos(doc_b_in, 2, 0)
    base_len_in = len(encode_nbt(doc_b_in))
    pad_key = b"fastdfu_boundary_pad"
    # Adding key + TAG_BYTE_ARRAY header (1 + 2 + len(key) + 4) + N bytes
    hdr_cost = 1 + 2 + len(pad_key) + 4
    need_in = (external_limit - 5) - base_len_in - hdr_cost
    if need_in <= 0:
        raise RuntimeError(f"base chunk too large for inline boundary padding: {need_in}")
    doc_b_in.root_value[pad_key] = t_byte_array(b"\x5a" * need_in)
    raw_b_in = encode_nbt(doc_b_in)
    if 5 + len(raw_b_in) != external_limit:
        raise RuntimeError(f"inline boundary size mismatch: {5 + len(raw_b_in)} != {external_limit}")
    mcc_entries[(2, 0)] = (vd.COMP_NONE, raw_b_in, 1700000102, False)

    # (3,0): exact external boundary: 5 + payload == 255 * REGION_SECTOR_BYTES + 1 (256 sectors -> external)
    doc_b_ext = clone_doc(chunks_2111[3][2])
    set_chunk_pos(doc_b_ext, 3, 0)
    base_len_ext = len(encode_nbt(doc_b_ext))
    need_ext = (external_limit - 5 + 1) - base_len_ext - hdr_cost
    if need_ext <= 0:
        raise RuntimeError(f"base chunk too large for external boundary padding: {need_ext}")
    doc_b_ext.root_value[pad_key] = t_byte_array(b"\xa5" * need_ext)
    raw_b_ext = encode_nbt(doc_b_ext)
    if 5 + len(raw_b_ext) != external_limit + 1:
        raise RuntimeError(f"external boundary size mismatch: {5 + len(raw_b_ext)} != {external_limit + 1}")
    mcc_entries[(3, 0)] = (vd.COMP_NONE, raw_b_ext, 1700000103, True)

    write_mca(d_mcc / "region" / "r.0.0.mca", mcc_entries)
    manifest["external-mcc"] = {
        "base": "1.21.11",
        "chunks": 4,
        "external_slots": ["(0,0) incomp zlib", "(1,0) shrink none", "(3,0) boundary+1 none"],
        "inline_boundary": "(2,0) exact 1044480 B",
    }

    # 3. mixed-dv: absent(-1), 1343, 1945, 2586, 3700, 3839, 4671, 5141 in one .mca
    d_mixed = out / "mixed-dv"
    init_base_from_seed(s204, d_mixed)
    doc_absent = clone_doc(chunks_12[0][2])
    doc_absent.root_value.pop(b"DataVersion", None)
    doc_1945 = clone_doc(chunks_16[0][2])
    doc_1945.root_value[b"DataVersion"] = t_int(1945)
    mixed_specs = [
        (0, 0, doc_absent, "absent(-1)"),
        (1, 0, clone_doc(chunks_12[1][2]), "1343"),
        (2, 0, doc_1945, "1945"),
        (3, 0, clone_doc(chunks_16[1][2]), "2586"),
        (4, 0, clone_doc(chunks_204[0][2]), "3700"),
        (5, 0, clone_doc(chunks_206[0][2]), "3839"),
        (6, 0, clone_doc(chunks_2111[0][2]), "4671"),
        (7, 0, clone_doc(chunks_2641[0][2]), "5141"),
    ]
    mixed_entries = {}
    for i, (lx, lz, doc, _) in enumerate(mixed_specs):
        set_chunk_pos(doc, lx, lz)
        mixed_entries[(lx, lz)] = (vd.COMP_ZLIB, zlib.compress(encode_nbt(doc)), 1700000200 + i, False)
    write_mca(d_mixed / "region" / "r.0.0.mca", mixed_entries)
    manifest["mixed-dv"] = {"base": "1.20.4", "versions": [s[3] for s in mixed_specs]}

    # 4. poi-edge: missing DataVersion, 3700, 4671, 5141 in poi/r.0.0.mca
    d_poi = out / "poi-edge"
    init_base_from_seed(s204, d_poi)
    real_poi = None
    for cand in sorted((s204 / "poi").glob("*.mca")):
        real_poi = load_real_chunks(cand, 1)
        if real_poi:
            break
    assert real_poi is not None
    base_poi_doc = real_poi[0][2]
    poi_entries = {}
    for i, dv in enumerate([None, 3700, 4671, 5141]):
        pdoc = clone_doc(base_poi_doc)
        if dv is None:
            pdoc.root_value.pop(b"DataVersion", None)
        else:
            pdoc.root_value[b"DataVersion"] = t_int(dv)
        poi_entries[(i, 0)] = (vd.COMP_ZLIB, zlib.compress(encode_nbt(pdoc)), 1700000300 + i, False)
    write_mca(d_poi / "poi" / "r.0.0.mca", poi_entries)
    # Also include 1 region chunk so world isn't region-empty
    rdoc = clone_doc(chunks_204[0][2])
    set_chunk_pos(rdoc, 0, 0)
    write_mca(d_poi / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(rdoc)), 1700000310, False)})
    manifest["poi-edge"] = {"base": "1.20.4", "poi_dvs": ["absent(-1)->1945", "3700", "4671", "5141"]}

    # 5. sparse-corrupt: sparse (31,31), 0-byte .mca, corrupt header slots alongside valid chunks
    d_sc = out / "sparse-corrupt"
    init_base_from_seed(s2111, d_sc)
    sp_doc = clone_doc(chunks_2111[0][2])
    set_chunk_pos(sp_doc, 5 * 32 + 31, 5 * 32 + 31)
    write_mca(
        d_sc / "region" / "r.5.5.mca",
        {(31, 31): (vd.COMP_ZLIB, zlib.compress(encode_nbt(sp_doc)), 1700000400, False)},
    )
    (d_sc / "region" / "r.6.6.mca").write_bytes(b"")
    v0 = clone_doc(chunks_2111[1][2])
    set_chunk_pos(v0, 7 * 32 + 0, 7 * 32 + 0)
    v2 = clone_doc(chunks_2111[2][2])
    set_chunk_pos(v2, 7 * 32 + 2, 7 * 32 + 2)
    corrupt = {
        (1, 0): ((1 << 8) | 1, 1700000410),       # invalid sector offset < 2
        (0, 1): ((9999 << 8) | 1, 1700000411),    # beyond EOF
        (1, 1): ((2 << 8) | 0, 1700000412),       # zero sector count
        (3, 0): ((500 << 8) | 1, 1700000413),     # out-of-bounds offset
    }
    write_mca(
        d_sc / "region" / "r.7.7.mca",
        {
            (0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(v0)), 1700000401, False),
            (2, 2): (vd.COMP_ZLIB, zlib.compress(encode_nbt(v2)), 1700000402, False),
        },
        corrupt_slots=corrupt,
    )
    manifest["sparse-corrupt"] = {
        "base": "1.21.11",
        "files": ["region/r.5.5.mca (31,31)", "region/r.6.6.mca (0B)", "region/r.7.7.mca (2 valid + 4 corrupt slots)"],
    }

    # 6. nbt-edge: IEEE-754 specials, MUTF-8/CESU-8, empty lists 0..12, hetero wrapper list, >16 keys, 65535B string, bad xPos/zPos
    d_nbt = out / "nbt-edge"
    init_base_from_seed(s2111, d_nbt)
    edge_doc = clone_doc(chunks_2111[0][2])
    set_chunk_pos(edge_doc, 0, 0)
    empty_lists = {f"empty_{tt}".encode("ascii"): t_list(tt, []) for tt in range(13)}
    big_comp = {f"k_{i:02d}".encode("ascii"): t_int(i) for i in range(24)}
    edge_payload = {
        b"neg_zero_f": t_float_bits(0x80000000),
        b"pos_zero_f": t_float_bits(0x00000000),
        b"neg_zero_d": t_double_bits(0x8000000000000000),
        b"pos_zero_d": t_double_bits(0x0000000000000000),
        b"nan_f": t_float_bits(0x7FC00042),
        b"nan_d": t_double_bits(0x7FF8000000000042),
        b"pos_inf_f": t_float_bits(0x7F800000),
        b"neg_inf_d": t_double_bits(0xFFF0000000000000),
        b"mutf8_nul": t_str(b"pre\xc0\x80post"),
        b"cjk": t_str("中文测试".encode("utf-8")),
        b"cesu8_emoji": t_str(b"\xed\xa0\xbd\xed\xb8\x80"),  # U+1F600 surrogate pair
        b"max_str_65535": t_str(b"A" * 65535),
        b"empty_compound": t_comp({}),
        b"empty_lists": t_comp(empty_lists),
        b"hetero_list": t_list(
            vd.TAG_COMPOUND,
            [
                t_comp({b"": t_int(42)}),
                t_comp({b"": t_str("hello")}),
                t_comp({b"": t_comp({b"nested": t_byte(1)})}),
            ],
        ),
        b"big_compound_24": t_comp(big_comp),
    }
    edge_doc.root_value[b"fastdfu_nbt_edge"] = t_comp(edge_payload)

    badpos_doc = clone_doc(chunks_2111[1][2])
    set_chunk_pos(badpos_doc, 99, -77)  # mismatch against slot (1,0)
    write_mca(
        d_nbt / "region" / "r.0.0.mca",
        {
            (0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(edge_doc)), 1700000500, False),
            (1, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(badpos_doc)), 1700000501, False),
        },
    )
    manifest["nbt-edge"] = {
        "base": "1.21.11",
        "note": "string >65535 bytes cannot exist in valid on-disk binary NBT (uint16 length); includes exact 65535B boundary",
    }

    # 7a. filefixer-torture: 1.12.2 base (DV=1343) exercising 1493, 4772, 4773, 4899
    d_ff = out / "filefixer-torture"
    init_base_from_seed(s12, d_ff, copy_data=True)
    lvl12 = read_dat_doc(d_ff / "level.dat")
    data12 = lvl12.root_value[b"Data"].value
    data12[b"hardcore"] = t_byte(1)
    data12[b"GameType"] = t_int(0)
    data12[b"BorderCenterX"] = t_double_bits(struct.unpack(">Q", struct.pack(">d", 160.0))[0])
    data12[b"BorderCenterZ"] = t_double_bits(struct.unpack(">Q", struct.pack(">d", 80.0))[0])
    data12[b"BorderSize"] = t_double_bits(struct.unpack(">Q", struct.pack(">d", 1000.0))[0])
    data12[b"GameRules"].value[b"spectatorsGenerateChunks"] = t_str("false")
    data12[b"Player"] = t_comp({
        b"Dimension": t_int(0),
        b"Pos": t_list(vd.TAG_DOUBLE, [t_double_bits(0), t_double_bits(0x4050000000000000), t_double_bits(0)]),
        b"Health": t_float_bits(struct.unpack(">I", struct.pack(">f", 20.0))[0]),
        b"Inventory": t_list(vd.TAG_END, []),
    })
    data12[b"CustomBossEvents"] = t_comp({
        b"minecraft:test_boss": t_comp({
            b"Name": t_str('{"text":"Torture"}'),
            b"Value": t_int(50),
            b"Max": t_int(100),
            b"Color": t_str("red"),
            b"Overlay": t_str("progress"),
            b"Visible": t_byte(1),
            b"Players": t_list(vd.TAG_END, []),
        })
    })
    write_dat_gz(d_ff / "level.dat", lvl12.root_value)

    # Copy minimal real 1.12.2 region chunks at (0,0), (1,0), (2,0), (3,0) so Temple.dat starts hit real chunks!
    ff_reg_entries = {}
    for i in range(4):
        c = clone_doc(chunks_12[i][2])
        set_chunk_pos(c, i, 0)
        ff_reg_entries[(i, 0)] = (vd.COMP_ZLIB, zlib.compress(encode_nbt(c)), 1700000600 + i, False)
    write_mca(d_ff / "region" / "r.0.0.mca", ff_reg_entries)

    # Also add DIM-1 and DIM1 region chunks so Fortress.dat / EndCity.dat & world_border/dim moves execute
    ne_c = clone_doc(chunks_12[0][2])
    set_chunk_pos(ne_c, 0, 0)
    write_mca(d_ff / "DIM-1" / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(ne_c)), 1700000610, False)})
    end_c = clone_doc(chunks_12[1][2])
    set_chunk_pos(end_c, 0, 0)
    write_mca(d_ff / "DIM1" / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(end_c)), 1700000611, False)})

    def make_feature(cx: int, cz: int, feat_id: str, child_id: str) -> vd.NbtTag:
        bb = [cx * 16, 64, cz * 16, cx * 16 + 15, 80, cz * 16 + 15]
        return t_comp({
            b"id": t_str(feat_id),
            b"ChunkX": t_int(cx),
            b"ChunkZ": t_int(cz),
            b"BB": t_int_array(bb),
            b"Children": t_list(vd.TAG_COMPOUND, [t_comp({b"id": t_str(child_id), b"BB": t_int_array(bb), b"O": t_int(0), b"GD": t_int(0)})]),
        })

    # Temple.dat with Iglu, TeDP, TeJP, TeSH
    temple_feats = {
        b"[0,0]": make_feature(0, 0, "Temple", "Iglu"),
        b"[1,0]": make_feature(1, 0, "Temple", "TeDP"),
        b"[2,0]": make_feature(2, 0, "Temple", "TeJP"),
        b"[3,0]": make_feature(3, 0, "Temple", "TeSH"),
    }
    write_dat_gz(d_ff / "data" / "Temple.dat", {b"data": t_comp({b"Features": t_comp(temple_feats)})})
    write_dat_gz(d_ff / "data" / "Fortress.dat", {b"data": t_comp({b"Features": t_comp({b"[0,0]": make_feature(0, 0, "Fortress", "NeStart")})})})
    write_dat_gz(d_ff / "DIM-1" / "data" / "Fortress.dat", {b"data": t_comp({b"Features": t_comp({b"[0,0]": make_feature(0, 0, "Fortress", "NeStart")})})})
    write_dat_gz(d_ff / "data" / "EndCity.dat", {b"data": t_comp({b"Features": t_comp({b"[0,0]": make_feature(0, 0, "EndCity", "ECP")})})})
    write_dat_gz(d_ff / "DIM1" / "data" / "EndCity.dat", {b"data": t_comp({b"Features": t_comp({b"[0,0]": make_feature(0, 0, "EndCity", "ECP")})})})

    # 4772 files
    write_dat_gz(d_ff / "data" / "command_storage_custom.dat", {
        b"DataVersion": t_int(1343),
        b"data": t_comp({b"contents": t_comp({b"ns_key": t_comp({b"flag": t_byte(1)})})}),
    })
    write_dat_gz(d_ff / "data" / "map_0.dat", {
        b"DataVersion": t_int(1343),
        b"data": t_comp({
            b"scale": t_byte(0),
            b"dimension": t_byte(0),
            b"xCenter": t_int(0),
            b"zCenter": t_int(0),
            b"colors": t_byte_array(b"\x00" * 16384),
        }),
    })
    write_dat_gz(d_ff / "data" / "idcounts.dat", {b"map": t_short(0)})
    write_dat_gz(d_ff / "data" / "raids_end.dat", {
        b"DataVersion": t_int(1343),
        b"data": t_comp({b"NextAvailableID": t_int(1), b"Tick": t_int(0), b"Raids": t_list(vd.TAG_END, [])}),
    })
    write_dat_gz(d_ff / "data" / "chunks.dat", {
        b"DataVersion": t_int(1343),
        b"data": t_comp({b"Forced": t_long_array([])}),
    })
    # resources.zip (minimal valid resource pack zip with pack.mcmeta)
    with zipfile.ZipFile(d_ff / "resources.zip", "w") as zf:
        zf.writestr("pack.mcmeta", json.dumps({"pack": {"pack_format": 3, "description": "test"}}))
    # 4773 generated/minecraft/structures/
    gen_struct = d_ff / "generated" / "minecraft" / "structures" / "test.nbt"
    write_dat_gz(gen_struct, {b"DataVersion": t_int(1343), b"size": t_list(vd.TAG_INT, [t_int(1), t_int(1), t_int(1)])})
    # Ensure obsolete dirs exist
    (d_ff / "data" / "advancements").mkdir(parents=True, exist_ok=True)
    (d_ff / "data" / "advancements" / "dummy.json").write_text("{}\n", encoding="utf-8")
    (d_ff / "data" / "functions").mkdir(parents=True, exist_ok=True)
    (d_ff / "data" / "functions" / "dummy.mcfunction").write_text("say hi\n", encoding="utf-8")
    manifest["filefixer-torture"] = {
        "base": "1.12.2",
        "fixes": ["1493 (Temple Iglu/TeDP/TeJP/TeSH, Fortress, EndCity)", "4772 (all moves + Player w/o UUID + world_border)", "4773 (generated structures)", "4899 (hardcore spectators_generate_chunks)"],
    }

    # 7b. filefixer-player-uuid: 1.20.4 base with Player.UUID present, hardcore=0
    d_ffu = out / "filefixer-player-uuid"
    init_base_from_seed(s204, d_ffu, copy_data=True)
    lvl204 = read_dat_doc(d_ffu / "level.dat")
    data204 = lvl204.root_value[b"Data"].value
    data204[b"hardcore"] = t_byte(0)
    data204[b"BorderCenterX"] = t_double_bits(struct.unpack(">Q", struct.pack(">d", 80.0))[0])
    data204[b"BorderCenterZ"] = t_double_bits(struct.unpack(">Q", struct.pack(">d", -160.0))[0])
    data204[b"Player"] = t_comp({
        b"UUID": t_int_array([0x12345678, 0x11112222, 0x33334444, 0x55667788]),
        b"Dimension": t_str("minecraft:overworld"),
        b"Pos": t_list(vd.TAG_DOUBLE, [t_double_bits(0), t_double_bits(0x4050000000000000), t_double_bits(0)]),
        b"Health": t_float_bits(struct.unpack(">I", struct.pack(">f", 20.0))[0]),
    })
    write_dat_gz(d_ffu / "level.dat", lvl204.root_value)
    c204 = clone_doc(chunks_204[0][2])
    set_chunk_pos(c204, 0, 0)
    write_mca(d_ffu / "region" / "r.0.0.mca", {(0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(c204)), 1700000650, False)})
    write_dat_gz(d_ffu / "data" / "command_storage_custom.dat", {
        b"DataVersion": t_int(3700),
        b"data": t_comp({b"contents": t_comp({b"k": t_comp({b"v": t_int(7)})})}),
    })
    write_dat_gz(d_ffu / "data" / "map_0.dat", {
        b"DataVersion": t_int(3700),
        b"data": t_comp({b"scale": t_byte(0), b"dimension": t_str("minecraft:overworld"), b"xCenter": t_int(0), b"zCenter": t_int(0), b"colors": t_byte_array(b"\x01" * 16384)}),
    })
    write_dat_gz(d_ffu / "data" / "idcounts.dat", {b"DataVersion": t_int(3700), b"data": t_comp({b"map": t_int(0)})})
    manifest["filefixer-player-uuid"] = {"base": "1.20.4", "player_uuid": "12345678-1111-2222-3333-444455667788"}

    # 8. erase-cache: DV=4671 and DV=5141 chunks with Heightmaps, isLightOn, BlockLight/SkyLight
    d_ec = out / "erase-cache"
    init_base_from_seed(s2111, d_ec)
    ec_c4671 = find_chunk_by_key(s2111 / "region" / "r.0.0.mca", [b"Heightmaps", b"isLightOn", b"sections"])
    ec_c5141 = find_chunk_by_key(
        s2641 / "dimensions" / "minecraft" / "overworld" / "region" / "r.0.0.mca",
        [b"Heightmaps", b"sections"],
    )
    assert ec_c4671 is not None and ec_c5141 is not None
    doc_ec_4671 = clone_doc(ec_c4671[2])
    set_chunk_pos(doc_ec_4671, 0, 0)
    doc_ec_5141 = clone_doc(ec_c5141[2])
    set_chunk_pos(doc_ec_5141, 1, 0)
    # Guarantee BlockLight & SkyLight exist in section 0 of both for strict eraseCache check
    for d_ec_doc in (doc_ec_4671, doc_ec_5141):
        secs = d_ec_doc.root_value[b"sections"].value.items
        if secs:
            secs[0].value[b"BlockLight"] = t_byte_array(b"\x11" * 2048)
            secs[0].value[b"SkyLight"] = t_byte_array(b"\xff" * 2048)
        d_ec_doc.root_value[b"isLightOn"] = t_byte(1)
    write_mca(
        d_ec / "region" / "r.0.0.mca",
        {
            (0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(doc_ec_4671)), 1700000700, False),
            (1, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(doc_ec_5141)), 1700000701, False),
        },
    )
    manifest["erase-cache"] = {"base": "1.21.11", "chunks": ["(0,0) DV=4671 w/ lights+heightmaps", "(1,0) DV=5141 w/ lights+heightmaps"]}

    # 9. custom-dim: custom namespace dimension dimensions/testns/custom_dim/region/r.0.0.mca
    d_cd = out / "custom-dim"
    init_base_from_seed(s2111, d_cd)
    cd0 = clone_doc(chunks_2111[0][2])
    set_chunk_pos(cd0, 0, 0)
    cd1 = clone_doc(chunks_2111[1][2])
    set_chunk_pos(cd1, 1, 0)
    write_mca(
        d_cd / "region" / "r.0.0.mca",
        {(0, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(cd0)), 1700000800, False)},
    )
    write_mca(
        d_cd / "dimensions" / "testns" / "custom_dim" / "region" / "r.0.0.mca",
        {(1, 0): (vd.COMP_ZLIB, zlib.compress(encode_nbt(cd1)), 1700000801, False)},
    )
    manifest["custom-dim"] = {"base": "1.21.11", "custom_dim": "dimensions/testns/custom_dim/region/r.0.0.mca"}

    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Generated {len(manifest)} edge-case saves in {out}:")
    for k, v in manifest.items():
        print(f"  - {k}: {v}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
