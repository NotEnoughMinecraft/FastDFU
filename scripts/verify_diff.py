#!/usr/bin/env python3
"""Strict, standalone Minecraft save diff verifier (Python 3 stdlib only).

Compares two Minecraft save directories (or two individual .mca/.mcr/.dat/.nbt
files) across all region, entity, poi, dat, level.dat, and other files.

Semantic NBT comparison preserves:
- exact tag type IDs (e.g., TAG_Int vs TAG_Short)
- exact IEEE-754 bit patterns for TAG_Float and TAG_Double (-0.0 vs +0.0, NaN payloads)
- exact signed integer ranges and array element bytes
- exact TAG_List element type ID (including empty lists) and element order
- exact TAG_Compound key sets (unordered) and raw Modified UTF-8 string bytes
- root tag type ID, root tag name raw bytes, and trailing bytes

Region header metadata (compression ID, external .mcc flag, timestamp, sector
offset/count) and .dat wrapper format (gzip vs raw) are tracked and reported
separately from semantic NBT equality. Optional --strict-* flags turn header
diffs into failures as well.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import fnmatch
import json
import os
from pathlib import Path
import re
import struct
import sys
from typing import Any, Optional
import zlib


# ---------------------------------------------------------------------------
# NBT tag constants
# ---------------------------------------------------------------------------

TAG_END = 0
TAG_BYTE = 1
TAG_SHORT = 2
TAG_INT = 3
TAG_LONG = 4
TAG_FLOAT = 5
TAG_DOUBLE = 6
TAG_BYTE_ARRAY = 7
TAG_STRING = 8
TAG_LIST = 9
TAG_COMPOUND = 10
TAG_INT_ARRAY = 11
TAG_LONG_ARRAY = 12

TAG_NAMES = {
    TAG_END: "End",
    TAG_BYTE: "Byte",
    TAG_SHORT: "Short",
    TAG_INT: "Int",
    TAG_LONG: "Long",
    TAG_FLOAT: "Float",
    TAG_DOUBLE: "Double",
    TAG_BYTE_ARRAY: "ByteArray",
    TAG_STRING: "String",
    TAG_LIST: "List",
    TAG_COMPOUND: "Compound",
    TAG_INT_ARRAY: "IntArray",
    TAG_LONG_ARRAY: "LongArray",
}

REGION_SECTOR_BYTES = 4096
REGION_HEADER_ENTRIES = 1024
REGION_HEADER_BYTES = 8192

COMP_GZIP = 1
COMP_ZLIB = 2
COMP_NONE = 3
COMP_LZ4 = 4
COMP_CUSTOM = 127
EXTERNAL_FLAG = 0x80

COMP_NAMES = {
    COMP_GZIP: "gzip",
    COMP_ZLIB: "zlib",
    COMP_NONE: "none",
    COMP_LZ4: "lz4",
    COMP_CUSTOM: "custom",
}

LZ4_JAVA_MAGIC = b"LZ4Block"
LZ4_JAVA_HEADER_LEN = 21  # 8 magic + 1 token + 4 compLen + 4 origLen + 4 checksum
LZ4_JAVA_METHOD_RAW = 0x10
LZ4_JAVA_METHOD_LZ4 = 0x20
XXHASH32_DEFAULT_SEED = 0x9747B28C
XXHASH32_MASK_28 = 0x0FFFFFFF

_MASK32 = 0xFFFFFFFF
_XXH_PRIME1 = 0x9E3779B1
_XXH_PRIME2 = 0x85EBCA77
_XXH_PRIME3 = 0xC2B2AE3D
_XXH_PRIME4 = 0x27D4EB2F
_XXH_PRIME5 = 0x165667B1

_U16_BE = struct.Struct(">H")
_I8 = struct.Struct(">b")
_I16 = struct.Struct(">h")
_I32 = struct.Struct(">i")
_I64 = struct.Struct(">q")
_F32 = struct.Struct(">f")
_F64 = struct.Struct(">d")
_U32_BE = struct.Struct(">I")
_LZ4_HDR = struct.Struct("<BIII")


# ---------------------------------------------------------------------------
# Pure-Python XXHash32 and LZ4BlockInputStream (lz4-java) decoder
# ---------------------------------------------------------------------------


def _rotl32(x: int, r: int) -> int:
    return ((x << r) | (x >> (32 - r))) & _MASK32


def xxhash32(data: bytes | bytearray | memoryview, seed: int = XXHASH32_DEFAULT_SEED) -> int:
    """Pure-Python XXHash32 returning unsigned 32-bit integer."""
    mv = memoryview(data)
    length = len(mv)
    pos = 0
    if length >= 16:
        v1 = (seed + _XXH_PRIME1 + _XXH_PRIME2) & _MASK32
        v2 = (seed + _XXH_PRIME2) & _MASK32
        v3 = seed & _MASK32
        v4 = (seed - _XXH_PRIME1) & _MASK32
        limit = length - 16
        while pos <= limit:
            k1, k2, k3, k4 = struct.unpack_from("<IIII", mv, pos)
            pos += 16
            v1 = (_rotl32((v1 + (k1 * _XXH_PRIME2)) & _MASK32, 13) * _XXH_PRIME1) & _MASK32
            v2 = (_rotl32((v2 + (k2 * _XXH_PRIME2)) & _MASK32, 13) * _XXH_PRIME1) & _MASK32
            v3 = (_rotl32((v3 + (k3 * _XXH_PRIME2)) & _MASK32, 13) * _XXH_PRIME1) & _MASK32
            v4 = (_rotl32((v4 + (k4 * _XXH_PRIME2)) & _MASK32, 13) * _XXH_PRIME1) & _MASK32
        h = (
            _rotl32(v1, 1) + _rotl32(v2, 7) + _rotl32(v3, 12) + _rotl32(v4, 18)
        ) & _MASK32
    else:
        h = (seed + _XXH_PRIME5) & _MASK32

    h = (h + length) & _MASK32

    while pos + 4 <= length:
        k1 = struct.unpack_from("<I", mv, pos)[0]
        pos += 4
        h = (_rotl32((h + (k1 * _XXH_PRIME3)) & _MASK32, 17) * _XXH_PRIME4) & _MASK32

    while pos < length:
        h = (_rotl32((h + (mv[pos] * _XXH_PRIME5)) & _MASK32, 11) * _XXH_PRIME1) & _MASK32
        pos += 1

    h ^= h >> 15
    h = (h * _XXH_PRIME2) & _MASK32
    h ^= h >> 13
    h = (h * _XXH_PRIME3) & _MASK32
    h ^= h >> 16
    return h


def decompress_lz4_block(src: bytes | memoryview, expected_len: int) -> bytes:
    """Decompress a single raw LZ4 block into exactly expected_len bytes."""
    mv = memoryview(src)
    src_len = len(mv)
    pos = 0
    out = bytearray(expected_len)
    out_pos = 0

    while pos < src_len:
        token = mv[pos]
        pos += 1

        lit_len = token >> 4
        if lit_len == 15:
            while True:
                if pos >= src_len:
                    raise ValueError("LZ4 block truncated in literal length")
                extra = mv[pos]
                pos += 1
                lit_len += extra
                if extra != 255:
                    break

        if pos + lit_len > src_len:
            raise ValueError("LZ4 block truncated in literal payload")
        if out_pos + lit_len > expected_len:
            raise ValueError("LZ4 block literal overflows expected output length")
        out[out_pos : out_pos + lit_len] = mv[pos : pos + lit_len]
        pos += lit_len
        out_pos += lit_len

        if pos >= src_len:
            break

        if pos + 2 > src_len:
            raise ValueError("LZ4 block truncated in match offset")
        offset = mv[pos] | (mv[pos + 1] << 8)
        pos += 2
        if offset == 0 or offset > out_pos:
            raise ValueError(f"LZ4 block invalid match offset {offset} at out_pos {out_pos}")

        match_len = token & 0x0F
        if match_len == 15:
            while True:
                if pos >= src_len:
                    raise ValueError("LZ4 block truncated in match length")
                extra = mv[pos]
                pos += 1
                match_len += extra
                if extra != 255:
                    break
        match_len += 4

        if out_pos + match_len > expected_len:
            raise ValueError("LZ4 block match overflows expected output length")

        match_pos = out_pos - offset
        if offset >= match_len:
            out[out_pos : out_pos + match_len] = out[match_pos : match_pos + match_len]
            out_pos += match_len
        elif offset == 1:
            out[out_pos : out_pos + match_len] = bytes([out[match_pos]]) * match_len
            out_pos += match_len
        else:
            copied = 0
            while copied < match_len:
                take = min(offset, match_len - copied)
                out[out_pos + copied : out_pos + copied + take] = out[
                    match_pos : match_pos + take
                ]
                copied += take
            out_pos += match_len

    if out_pos != expected_len:
        raise ValueError(
            f"LZ4 block decoded length mismatch: got {out_pos}, expected {expected_len}"
        )
    return bytes(out)


def decompress_lz4_java_stream(data: bytes, verify_checksum: bool = True) -> tuple[bytes, bytes]:
    """Decode net.jpountz.lz4.LZ4BlockInputStream bytes (stopOnEmptyBlock=True).

    Returns (decompressed_bytes, unused_trailing_bytes).
    """
    pos = 0
    total = len(data)
    chunks: list[bytes] = []

    while True:
        if pos == total:
            raise ValueError("LZ4Block stream ended without terminator block")
        if pos + LZ4_JAVA_HEADER_LEN > total:
            raise ValueError("LZ4Block stream truncated in block header")
        if data[pos : pos + 8] != LZ4_JAVA_MAGIC:
            raise ValueError(f"LZ4Block invalid magic at offset {pos}")
        token, comp_len, orig_len, check = _LZ4_HDR.unpack_from(data, pos + 8)
        pos += LZ4_JAVA_HEADER_LEN

        method = token & 0xF0
        level = 10 + (token & 0x0F)
        max_block = 1 << level
        if method not in (LZ4_JAVA_METHOD_RAW, LZ4_JAVA_METHOD_LZ4):
            raise ValueError(f"LZ4Block unknown method 0x{method:02x}")
        if orig_len > max_block:
            raise ValueError(f"LZ4Block orig_len {orig_len} exceeds block size {max_block}")
        if (orig_len == 0) != (comp_len == 0):
            raise ValueError("LZ4Block inconsistent zero-length block header")
        if pos + comp_len > total:
            raise ValueError("LZ4Block stream truncated in block payload")

        if orig_len == 0:
            if method != LZ4_JAVA_METHOD_RAW or check != 0:
                raise ValueError("LZ4Block malformed empty terminator block")
            return b"".join(chunks), data[pos:]

        payload = memoryview(data)[pos : pos + comp_len]
        pos += comp_len
        if method == LZ4_JAVA_METHOD_RAW:
            if comp_len != orig_len:
                raise ValueError("LZ4Block raw block length mismatch")
            block = payload.tobytes()
        else:
            block = decompress_lz4_block(payload, orig_len)

        if verify_checksum:
            got = xxhash32(block, XXHASH32_DEFAULT_SEED) & XXHASH32_MASK_28
            if got != check:
                raise ValueError(
                    f"LZ4Block checksum mismatch: got 0x{got:08x}, header 0x{check:08x}"
                )
        chunks.append(block)


def compress_lz4_java_raw_block_stream(data: bytes, block_size: int = 65536) -> bytes:
    """Helper producing a valid LZ4BlockOutputStream stream (raw blocks)."""
    level = 0
    size = 1 << 10
    while size < block_size and level < 15:
        size <<= 1
        level += 1
    out = bytearray()
    for off in range(0, len(data), size):
        blk = data[off : off + size]
        chk = xxhash32(blk, XXHASH32_DEFAULT_SEED) & XXHASH32_MASK_28
        token = LZ4_JAVA_METHOD_RAW | level
        out.extend(LZ4_JAVA_MAGIC)
        out.extend(_LZ4_HDR.pack(token, len(blk), len(blk), chk))
        out.extend(blk)
    out.extend(LZ4_JAVA_MAGIC)
    out.extend(_LZ4_HDR.pack(LZ4_JAVA_METHOD_RAW | level, 0, 0, 0))
    return bytes(out)


def compress_lz4_java_lz4_block(raw: bytes) -> bytes:
    """Encode a single non-empty LZ4BlockOutputStream block using literal-only LZ4 tokenizing.

    Intended for synthetic unit tests (produces method=0x20 compressed blocks).
    """
    assert len(raw) > 0 and len(raw) <= 65536
    blk = bytearray()
    lit_len = len(raw)
    if lit_len < 15:
        blk.append(lit_len << 4)
    else:
        blk.append(0xF0)
        rem = lit_len - 15
        while rem >= 255:
            blk.append(255)
            rem -= 255
        blk.append(rem)
    blk.extend(raw)
    chk = xxhash32(raw, XXHASH32_DEFAULT_SEED) & XXHASH32_MASK_28
    level = 6  # 64 KiB
    out = bytearray()
    out.extend(LZ4_JAVA_MAGIC)
    out.extend(_LZ4_HDR.pack(LZ4_JAVA_METHOD_LZ4 | level, len(blk), len(raw), chk))
    out.extend(blk)
    out.extend(LZ4_JAVA_MAGIC)
    out.extend(_LZ4_HDR.pack(LZ4_JAVA_METHOD_RAW | level, 0, 0, 0))
    return bytes(out)


# ---------------------------------------------------------------------------
# Strict NBT parser & exact comparator
# ---------------------------------------------------------------------------


@dataclass(frozen=True, slots=True)
class NbtTag:
    tag_type: int
    value: Any


@dataclass(frozen=True, slots=True)
class NbtList:
    elem_type: int
    items: list[NbtTag]


@dataclass(frozen=True, slots=True)
class NbtArray:
    count: int
    raw: bytes


@dataclass(frozen=True, slots=True)
class NbtDocument:
    root_type: int
    root_name: bytes
    root_value: Any
    trailing: bytes = b""


class NbtParseError(ValueError):
    pass


def _read_mutf8(buf: bytes, pos: int, end: int) -> tuple[bytes, int]:
    if pos + 2 > end:
        raise NbtParseError(f"truncated string length at offset {pos}")
    length = _U16_BE.unpack_from(buf, pos)[0]
    pos += 2
    if pos + length > end:
        raise NbtParseError(f"truncated string payload (len={length}) at offset {pos}")
    return buf[pos : pos + length], pos + length


def format_mutf8(raw: bytes) -> str:
    """Format raw Modified UTF-8 bytes losslessly for diagnostics."""
    # Show ASCII cleanly; escape non-ASCII, NUL, and control chars strictly as \xHH.
    out: list[str] = []
    for b in raw:
        if 0x20 <= b <= 0x7E and b not in (ord("\\"), ord('"')):
            out.append(chr(b))
        else:
            out.append(f"\\x{b:02x}")
    return '"' + "".join(out) + '"'


def format_float_bits(raw: bytes) -> str:
    bits = _U32_BE.unpack(raw)[0]
    val = _F32.unpack(raw)[0]
    return f"{val!r} (bits=0x{bits:08x})"


def format_double_bits(raw: bytes) -> str:
    bits = struct.unpack(">Q", raw)[0]
    val = _F64.unpack(raw)[0]
    return f"{val!r} (bits=0x{bits:016x})"


def parse_nbt(
    buf: bytes,
    allow_trailing: bool = True,
    allow_duplicate_keys: bool = False,
    duplicate_keys: Optional[list[str]] = None,
) -> NbtDocument:
    """Iteratively parse a binary NBT document preserving exact types and raw bytes."""
    end = len(buf)
    if end == 0:
        raise NbtParseError("empty NBT buffer")
    pos = 0
    root_type = buf[pos]
    pos += 1
    if root_type == TAG_END:
        return NbtDocument(TAG_END, b"", None, buf[pos:])
    if root_type > TAG_LONG_ARRAY:
        raise NbtParseError(f"invalid root tag type {root_type}")

    root_name, pos = _read_mutf8(buf, pos, end)

    def read_scalar(tt: int, p: int) -> tuple[Any, int]:
        if tt == TAG_BYTE:
            if p + 1 > end:
                raise NbtParseError(f"truncated TAG_Byte at {p}")
            return _I8.unpack_from(buf, p)[0], p + 1
        if tt == TAG_SHORT:
            if p + 2 > end:
                raise NbtParseError(f"truncated TAG_Short at {p}")
            return _I16.unpack_from(buf, p)[0], p + 2
        if tt == TAG_INT:
            if p + 4 > end:
                raise NbtParseError(f"truncated TAG_Int at {p}")
            return _I32.unpack_from(buf, p)[0], p + 4
        if tt == TAG_LONG:
            if p + 8 > end:
                raise NbtParseError(f"truncated TAG_Long at {p}")
            return _I64.unpack_from(buf, p)[0], p + 8
        if tt == TAG_FLOAT:
            if p + 4 > end:
                raise NbtParseError(f"truncated TAG_Float at {p}")
            return buf[p : p + 4], p + 4
        if tt == TAG_DOUBLE:
            if p + 8 > end:
                raise NbtParseError(f"truncated TAG_Double at {p}")
            return buf[p : p + 8], p + 8
        if tt == TAG_BYTE_ARRAY:
            if p + 4 > end:
                raise NbtParseError(f"truncated TAG_ByteArray length at {p}")
            count = _I32.unpack_from(buf, p)[0]
            p += 4
            if count < 0 or p + count > end:
                raise NbtParseError(f"invalid/truncated TAG_ByteArray count {count} at {p}")
            return NbtArray(count, buf[p : p + count]), p + count
        if tt == TAG_STRING:
            return _read_mutf8(buf, p, end)
        if tt == TAG_INT_ARRAY:
            if p + 4 > end:
                raise NbtParseError(f"truncated TAG_IntArray length at {p}")
            count = _I32.unpack_from(buf, p)[0]
            p += 4
            nbytes = count * 4
            if count < 0 or p + nbytes > end:
                raise NbtParseError(f"invalid/truncated TAG_IntArray count {count} at {p}")
            return NbtArray(count, buf[p : p + nbytes]), p + nbytes
        if tt == TAG_LONG_ARRAY:
            if p + 4 > end:
                raise NbtParseError(f"truncated TAG_LongArray length at {p}")
            count = _I32.unpack_from(buf, p)[0]
            p += 4
            nbytes = count * 8
            if count < 0 or p + nbytes > end:
                raise NbtParseError(f"invalid/truncated TAG_LongArray count {count} at {p}")
            return NbtArray(count, buf[p : p + nbytes]), p + nbytes
        raise NbtParseError(f"unsupported tag type {tt} at {p}")

    # Stack entries:
    # ("compound", target_dict)
    # ("list", elem_type, remaining, target_list)
    root_val: Any = None
    stack: list[Any] = []

    def push_container(tt: int, p: int) -> tuple[Any, int, bool]:
        if tt == TAG_COMPOUND:
            d: dict[bytes, NbtTag] = {}
            stack.append(("compound", d))
            return d, p, True
        if tt == TAG_LIST:
            if p + 5 > end:
                raise NbtParseError(f"truncated TAG_List header at {p}")
            elem_type = buf[p]
            count = _I32.unpack_from(buf, p + 1)[0]
            p += 5
            if elem_type > TAG_LONG_ARRAY:
                raise NbtParseError(f"invalid TAG_List element type {elem_type} at {p - 5}")
            if count < 0:
                raise NbtParseError(f"negative TAG_List length {count} at {p - 4}")
            if count == 0:
                return NbtList(elem_type, []), p, False
            if elem_type == TAG_END:
                raise NbtParseError(f"non-empty TAG_List with TAG_End element type (len={count})")
            items: list[NbtTag] = []
            lst = NbtList(elem_type, items)
            stack.append(("list", elem_type, count, items))
            return lst, p, True
        val, p = read_scalar(tt, p)
        return val, p, False

    root_val, pos, _ = push_container(root_type, pos)

    while stack:
        top = stack[-1]
        if top[0] == "compound":
            d = top[1]
            if pos >= end:
                raise NbtParseError(f"unterminated TAG_Compound at {pos}")
            tt = buf[pos]
            pos += 1
            if tt == TAG_END:
                stack.pop()
                continue
            if tt > TAG_LONG_ARRAY:
                raise NbtParseError(f"invalid tag type {tt} in TAG_Compound at {pos - 1}")
            key, pos = _read_mutf8(buf, pos, end)
            if key in d:
                if not allow_duplicate_keys:
                    raise NbtParseError(f"duplicate compound key {format_mutf8(key)} at {pos}")
                if duplicate_keys is not None:
                    duplicate_keys.append(format_mutf8(key))
            val, pos, _ = push_container(tt, pos)
            d[key] = NbtTag(tt, val)
        else:
            _, elem_type, remaining, items = top
            if remaining == 0:
                stack.pop()
                continue
            top_idx = len(stack) - 1
            stack[top_idx] = ("list", elem_type, remaining - 1, items)
            if elem_type == TAG_COMPOUND:
                d = {}
                items.append(NbtTag(TAG_COMPOUND, d))
                stack.append(("compound", d))
            elif elem_type == TAG_LIST:
                if pos + 5 > end:
                    raise NbtParseError(f"truncated nested TAG_List header at {pos}")
                sub_et = buf[pos]
                sub_cnt = _I32.unpack_from(buf, pos + 1)[0]
                pos += 5
                if sub_et > TAG_LONG_ARRAY:
                    raise NbtParseError(f"invalid nested TAG_List element type {sub_et}")
                if sub_cnt < 0:
                    raise NbtParseError(f"negative nested TAG_List length {sub_cnt}")
                if sub_cnt == 0:
                    items.append(NbtTag(TAG_LIST, NbtList(sub_et, [])))
                elif sub_et == TAG_END:
                    raise NbtParseError(
                        f"non-empty nested TAG_List with TAG_End element type (len={sub_cnt})"
                    )
                else:
                    sub_items: list[NbtTag] = []
                    items.append(NbtTag(TAG_LIST, NbtList(sub_et, sub_items)))
                    stack.append(("list", sub_et, sub_cnt, sub_items))
            else:
                val, pos = read_scalar(elem_type, pos)
                items.append(NbtTag(elem_type, val))

    trailing = buf[pos:]
    if trailing and not allow_trailing:
        raise NbtParseError(f"unexpected {len(trailing)} trailing bytes after NBT root")
    return NbtDocument(root_type, root_name, root_val, trailing)


def _format_tag_value(tag_type: int, value: Any) -> str:
    if tag_type == TAG_FLOAT:
        return format_float_bits(value)
    if tag_type == TAG_DOUBLE:
        return format_double_bits(value)
    if tag_type == TAG_STRING:
        return format_mutf8(value)
    if tag_type in (TAG_BYTE_ARRAY, TAG_INT_ARRAY, TAG_LONG_ARRAY):
        return f"{TAG_NAMES[tag_type]}[{value.count}]"
    if tag_type == TAG_LIST:
        return f"List<{TAG_NAMES.get(value.elem_type, value.elem_type)}>[{len(value.items)}]"
    if tag_type == TAG_COMPOUND:
        return f"Compound({len(value)} keys)"
    return repr(value)


def _first_array_diff_index(tag_type: int, a: NbtArray, b: NbtArray) -> str:
    if tag_type == TAG_BYTE_ARRAY:
        stride = 1
        fmt = ">b"
    elif tag_type == TAG_INT_ARRAY:
        stride = 4
        fmt = ">i"
    else:
        stride = 8
        fmt = ">q"
    common = min(a.count, b.count)
    for i in range(common):
        off = i * stride
        sa = a.raw[off : off + stride]
        sb = b.raw[off : off + stride]
        if sa != sb:
            va = struct.unpack(fmt, sa)[0]
            vb = struct.unpack(fmt, sb)[0]
            return f"index {i}: {va} vs {vb}"
    return f"length {a.count} vs {b.count}"


def _path_ignored(path: str, patterns: list[re.Pattern[str]]) -> bool:
    for pat in patterns:
        if pat.search(path):
            return True
    return False


def diff_nbt_documents(
    doc_a: NbtDocument,
    doc_b: NbtDocument,
    max_diffs: int = 20,
    ignore_nbt_patterns: Optional[list[re.Pattern[str]]] = None,
) -> tuple[int, list[str]]:
    """Strictly compare two NbtDocument objects.

    Returns (total_diff_count, sample_diff_messages).
    """
    ignores = ignore_nbt_patterns or []
    diffs: list[str] = []
    total = 0

    def record(msg: str) -> None:
        nonlocal total
        total += 1
        if len(diffs) < max_diffs:
            diffs.append(msg)

    if doc_a.root_type != doc_b.root_type:
        record(
            f"$root: tag type mismatch "
            f"{TAG_NAMES.get(doc_a.root_type, doc_a.root_type)}({doc_a.root_type}) vs "
            f"{TAG_NAMES.get(doc_b.root_type, doc_b.root_type)}({doc_b.root_type})"
        )
        return total, diffs

    if doc_a.root_name != doc_b.root_name:
        if not _path_ignored("$root.__name__", ignores):
            record(
                f"$root.__name__: {format_mutf8(doc_a.root_name)} vs {format_mutf8(doc_b.root_name)}"
            )

    if doc_a.root_type != TAG_END:
        stack: list[tuple[str, int, Any, Any]] = [
            ("$", doc_a.root_type, doc_a.root_value, doc_b.root_value)
        ]
        while stack:
            path, tt, va, vb = stack.pop()
            if ignores and _path_ignored(path, ignores):
                continue

            if tt == TAG_COMPOUND:
                keys_a = set(va.keys())
                keys_b = set(vb.keys())
                if keys_a != keys_b:
                    for k in sorted(keys_a - keys_b):
                        kp = f"{path}.{format_mutf8(k)}"
                        if not (ignores and _path_ignored(kp, ignores)):
                            record(f"{kp}: missing in B (A has {TAG_NAMES[va[k].tag_type]})")
                    for k in sorted(keys_b - keys_a):
                        kp = f"{path}.{format_mutf8(k)}"
                        if not (ignores and _path_ignored(kp, ignores)):
                            record(f"{kp}: extra in B (B has {TAG_NAMES[vb[k].tag_type]})")
                for k in sorted(keys_a & keys_b, reverse=True):
                    ta = va[k]
                    tb = vb[k]
                    kp = f"{path}.{format_mutf8(k)}"
                    if ignores and _path_ignored(kp, ignores):
                        continue
                    if ta.tag_type != tb.tag_type:
                        record(
                            f"{kp}: tag type mismatch "
                            f"{TAG_NAMES[ta.tag_type]}({ta.tag_type}) vs "
                            f"{TAG_NAMES[tb.tag_type]}({tb.tag_type}) "
                            f"[{_format_tag_value(ta.tag_type, ta.value)} vs "
                            f"{_format_tag_value(tb.tag_type, tb.value)}]"
                        )
                    else:
                        stack.append((kp, ta.tag_type, ta.value, tb.value))
            elif tt == TAG_LIST:
                if va.elem_type != vb.elem_type:
                    record(
                        f"{path}: List element type mismatch "
                        f"{TAG_NAMES.get(va.elem_type, va.elem_type)}({va.elem_type}) vs "
                        f"{TAG_NAMES.get(vb.elem_type, vb.elem_type)}({vb.elem_type}) "
                        f"(lengths {len(va.items)} vs {len(vb.items)})"
                    )
                    continue
                if len(va.items) != len(vb.items):
                    record(
                        f"{path}: List length mismatch {len(va.items)} vs {len(vb.items)} "
                        f"(elem_type={TAG_NAMES.get(va.elem_type, va.elem_type)})"
                    )
                common = min(len(va.items), len(vb.items))
                for i in range(common - 1, -1, -1):
                    ta = va.items[i]
                    tb = vb.items[i]
                    ip = f"{path}[{i}]"
                    if ta.tag_type != tb.tag_type:
                        if not (ignores and _path_ignored(ip, ignores)):
                            record(
                                f"{ip}: List item tag type mismatch "
                                f"{TAG_NAMES[ta.tag_type]} vs {TAG_NAMES[tb.tag_type]}"
                            )
                    else:
                        stack.append((ip, ta.tag_type, ta.value, tb.value))
            elif tt in (TAG_BYTE_ARRAY, TAG_INT_ARRAY, TAG_LONG_ARRAY):
                if va.count != vb.count or va.raw != vb.raw:
                    detail = _first_array_diff_index(tt, va, vb)
                    record(f"{path}: {TAG_NAMES[tt]} mismatch ({detail})")
            elif tt == TAG_FLOAT:
                if va != vb:
                    record(f"{path}: Float mismatch {format_float_bits(va)} vs {format_float_bits(vb)}")
            elif tt == TAG_DOUBLE:
                if va != vb:
                    record(
                        f"{path}: Double mismatch {format_double_bits(va)} vs {format_double_bits(vb)}"
                    )
            elif tt == TAG_STRING:
                if va != vb:
                    record(f"{path}: String mismatch {format_mutf8(va)} vs {format_mutf8(vb)}")
            else:
                if va != vb:
                    record(f"{path}: {TAG_NAMES[tt]} mismatch {va!r} vs {vb!r}")

    if doc_a.trailing != doc_b.trailing:
        if not (ignores and _path_ignored("$trailing", ignores)):
            record(
                f"$trailing: {len(doc_a.trailing)} bytes vs {len(doc_b.trailing)} bytes"
            )

    return total, diffs


# ---------------------------------------------------------------------------
# Compression & .mca / .dat decoding
# ---------------------------------------------------------------------------


def decompress_chunk_payload(comp_id: int, payload: bytes) -> tuple[bytes, bytes, bool]:
    """Decompress a chunk payload by RegionFileVersion ID.

    Returns (decompressed_bytes, trailing_bytes, is_opaque_unknown_codec).
    """
    if comp_id == COMP_GZIP:
        dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
        out = dec.decompress(payload) + dec.flush()
        if not dec.eof:
            raise ValueError("truncated gzip chunk stream")
        return out, dec.unused_data, False
    if comp_id == COMP_ZLIB:
        dec = zlib.decompressobj(zlib.MAX_WBITS)
        out = dec.decompress(payload) + dec.flush()
        if not dec.eof:
            raise ValueError("truncated zlib chunk stream")
        return out, dec.unused_data, False
    if comp_id == COMP_NONE:
        return payload, b"", False
    if comp_id == COMP_LZ4:
        out, unused = decompress_lz4_java_stream(payload)
        return out, unused, False
    return payload, b"", True


def _region_coords_from_filename(name: str) -> Optional[tuple[int, int]]:
    m = re.fullmatch(r"r\.(-?\d+)\.(-?\d+)\.(?:mca|mcr)", name)
    if not m:
        return None
    return int(m.group(1)), int(m.group(2))


def _chunk_world_coords(region_path: Path, slot_idx: int) -> tuple[int, int]:
    lx = slot_idx & 31
    lz = slot_idx >> 5
    rc = _region_coords_from_filename(region_path.name)
    if rc is None:
        return lx, lz
    return rc[0] * 32 + lx, rc[1] * 32 + lz


@dataclass(slots=True)
class ChunkSlot:
    slot: int
    offset: int
    sector_count: int
    timestamp: int
    present: bool
    comp_byte: int = 0
    comp_id: int = 0
    external: bool = False
    mcc_path: Optional[Path] = None
    payload: bytes = b""
    error: Optional[str] = None


def read_region_file(path: Path) -> tuple[dict[int, ChunkSlot], list[Path], list[str]]:
    """Read a .mca/.mcr file header and slot payloads (including external .mcc refs).

    Returns (slots_by_index, referenced_mcc_paths, warnings).
    """
    return _parse_region_bytes(path, path.read_bytes())


def _parse_region_bytes(path: Path, data: bytes) -> tuple[dict[int, ChunkSlot], list[Path], list[str]]:
    slots: dict[int, ChunkSlot] = {}
    referenced_mcc: list[Path] = []
    warnings: list[str] = []

    if len(data) == 0:
        return slots, referenced_mcc, warnings
    if len(data) < REGION_HEADER_BYTES:
        warnings.append(f"truncated region header ({len(data)} bytes < {REGION_HEADER_BYTES})")
        return slots, referenced_mcc, warnings

    rc = _region_coords_from_filename(path.name)

    for idx in range(REGION_HEADER_ENTRIES):
        loc = _U32_BE.unpack_from(data, idx * 4)[0]
        ts = _U32_BE.unpack_from(data, REGION_SECTOR_BYTES + idx * 4)[0]
        offset = loc >> 8
        sector_count = loc & 0xFF
        if offset == 0 and sector_count == 0:
            if ts != 0:
                slots[idx] = ChunkSlot(idx, 0, 0, ts, False)
            continue

        byte_off = offset * REGION_SECTOR_BYTES
        max_end = byte_off + sector_count * REGION_SECTOR_BYTES
        if offset < 2:
            slots[idx] = ChunkSlot(
                idx, offset, sector_count, ts, True, error=f"invalid sector offset {offset} (< 2)"
            )
            continue
        if byte_off + 5 > len(data):
            slots[idx] = ChunkSlot(
                idx,
                offset,
                sector_count,
                ts,
                True,
                error=f"chunk offset {byte_off} beyond EOF {len(data)}",
            )
            continue

        length = _U32_BE.unpack_from(data, byte_off)[0]
        comp_byte = data[byte_off + 4]
        if length < 1:
            slots[idx] = ChunkSlot(
                idx, offset, sector_count, ts, True, error=f"invalid chunk length {length}"
            )
            continue
        if byte_off + 4 + length > len(data):
            slots[idx] = ChunkSlot(
                idx,
                offset,
                sector_count,
                ts,
                True,
                comp_byte=comp_byte,
                comp_id=comp_byte & 0x7F,
                external=bool(comp_byte & EXTERNAL_FLAG),
                error=f"chunk payload truncated (need {length} bytes at {byte_off + 4}, file len {len(data)})",
            )
            continue
        if byte_off + 4 + length > max_end:
            warnings.append(
                f"slot {idx}: payload length {4 + length} exceeds allocated {sector_count} sectors"
            )

        external = bool(comp_byte & EXTERNAL_FLAG)
        comp_id = comp_byte & 0x7F
        if external:
            if rc is not None:
                cx = rc[0] * 32 + (idx & 31)
                cz = rc[1] * 32 + (idx >> 5)
            else:
                cx = idx & 31
                cz = idx >> 5
            mcc = path.parent / f"c.{cx}.{cz}.mcc"
            referenced_mcc.append(mcc)
            if not mcc.is_file():
                slots[idx] = ChunkSlot(
                    idx,
                    offset,
                    sector_count,
                    ts,
                    True,
                    comp_byte=comp_byte,
                    comp_id=comp_id,
                    external=True,
                    mcc_path=mcc,
                    error=f"missing external chunk file {mcc.name}",
                )
                continue
            payload = mcc.read_bytes()
            slots[idx] = ChunkSlot(
                idx,
                offset,
                sector_count,
                ts,
                True,
                comp_byte=comp_byte,
                comp_id=comp_id,
                external=True,
                mcc_path=mcc,
                payload=payload,
            )
        else:
            payload = data[byte_off + 5 : byte_off + 4 + length]
            slots[idx] = ChunkSlot(
                idx,
                offset,
                sector_count,
                ts,
                True,
                comp_byte=comp_byte,
                comp_id=comp_id,
                external=False,
                payload=payload,
            )

    return slots, referenced_mcc, warnings


def decode_dat_file(path: Path) -> tuple[str, bytes, bytes]:
    """Read a .dat/.dat_old/.nbt file, detecting gzip vs raw NBT.

    Returns (wrapper_kind, nbt_bytes, trailing_wrapper_bytes).
    """
    return decode_dat_bytes(path.read_bytes())


def decode_dat_bytes(raw: bytes) -> tuple[str, bytes, bytes]:
    """Decode raw .dat/.dat_old/.nbt bytes, detecting gzip vs raw NBT."""
    if len(raw) >= 2 and raw[0] == 0x1F and raw[1] == 0x8B:
        dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
        out = dec.decompress(raw) + dec.flush()
        if not dec.eof:
            raise ValueError("truncated gzip .dat stream")
        return "gzip", out, dec.unused_data
    return "raw", raw, b""


# ---------------------------------------------------------------------------
# Report model & comparison orchestration
# ---------------------------------------------------------------------------


@dataclass
class DiffReport:
    mode: str
    path_a: str
    path_b: str
    files_compared: int = 0
    files_identical_bytes: int = 0
    files_semantic_match: int = 0
    files_missing_in_b: list[str] = field(default_factory=list)
    files_extra_in_b: list[str] = field(default_factory=list)
    files_mismatched: list[dict[str, Any]] = field(default_factory=list)
    files_errors: list[dict[str, Any]] = field(default_factory=list)
    chunks_compared: int = 0
    chunks_identical_raw: int = 0
    chunks_semantic_match: int = 0
    chunks_missing_in_b: int = 0
    chunks_extra_in_b: int = 0
    chunks_mismatched: int = 0
    chunks_errors: int = 0
    meta_timestamp_diffs: int = 0
    meta_empty_slot_timestamp_diffs: int = 0
    meta_compression_diffs: int = 0
    meta_external_flag_diffs: int = 0
    meta_layout_diffs: int = 0
    meta_dat_wrapper_diffs: int = 0
    meta_samples: list[str] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)
    max_diffs: int = 50

    def add_meta_sample(self, msg: str) -> None:
        if len(self.meta_samples) < self.max_diffs:
            self.meta_samples.append(msg)

    def has_semantic_failures(self) -> bool:
        return bool(
            self.files_missing_in_b
            or self.files_extra_in_b
            or self.files_mismatched
            or self.files_errors
            or self.chunks_missing_in_b
            or self.chunks_extra_in_b
            or self.chunks_mismatched
            or self.chunks_errors
        )

    def has_strict_failures(
        self,
        strict_timestamps: bool = False,
        strict_compression: bool = False,
        strict_layout: bool = False,
    ) -> bool:
        if self.has_semantic_failures():
            return True
        if strict_timestamps and (self.meta_timestamp_diffs or self.meta_empty_slot_timestamp_diffs):
            return True
        if strict_compression and (
            self.meta_compression_diffs
            or self.meta_external_flag_diffs
            or self.meta_dat_wrapper_diffs
        ):
            return True
        if strict_layout and self.meta_layout_diffs:
            return True
        return False

    def to_dict(self) -> dict[str, Any]:
        return {
            "mode": self.mode,
            "path_a": self.path_a,
            "path_b": self.path_b,
            "files": {
                "compared": self.files_compared,
                "identical_bytes": self.files_identical_bytes,
                "semantic_match": self.files_semantic_match,
                "missing_in_b": self.files_missing_in_b,
                "extra_in_b": self.files_extra_in_b,
                "mismatched_count": len(self.files_mismatched),
                "mismatched": self.files_mismatched,
                "errors": self.files_errors,
            },
            "chunks": {
                "compared": self.chunks_compared,
                "identical_raw": self.chunks_identical_raw,
                "semantic_match": self.chunks_semantic_match,
                "missing_in_b": self.chunks_missing_in_b,
                "extra_in_b": self.chunks_extra_in_b,
                "mismatched": self.chunks_mismatched,
                "errors": self.chunks_errors,
            },
            "metadata_diffs": {
                "timestamp_diffs": self.meta_timestamp_diffs,
                "empty_slot_timestamp_diffs": self.meta_empty_slot_timestamp_diffs,
                "compression_diffs": self.meta_compression_diffs,
                "external_flag_diffs": self.meta_external_flag_diffs,
                "layout_diffs": self.meta_layout_diffs,
                "dat_wrapper_diffs": self.meta_dat_wrapper_diffs,
                "samples": self.meta_samples,
            },
            "warnings": self.warnings,
        }


def _comp_label(comp_id: int, external: bool) -> str:
    base = COMP_NAMES.get(comp_id, f"id={comp_id}")
    return f"{base}+external" if external else base


def _compare_region_files(
    rel: str,
    path_a: Path,
    path_b: Path,
    report: DiffReport,
    ignore_nbt_patterns: list[re.Pattern[str]],
    max_diffs_per_file: int,
    allow_duplicate_keys: bool = False,
) -> tuple[set[Path], set[Path]]:
    report.files_compared += 1
    data_a = path_a.read_bytes()
    data_b = path_b.read_bytes()
    slots_a, mcc_a, warn_a = _parse_region_bytes(path_a, data_a)
    slots_b, mcc_b, warn_b = _parse_region_bytes(path_b, data_b)
    for w in warn_a:
        report.warnings.append(f"A:{rel}: {w}")
    for w in warn_b:
        report.warnings.append(f"B:{rel}: {w}")

    ref_a = set(mcc_a)
    ref_b = set(mcc_b)

    all_slots = sorted(set(slots_a.keys()) | set(slots_b.keys()))
    file_diffs: list[str] = []
    file_errors: list[str] = []
    file_has_semantic_diff = False

    # Fast check: if raw files are identical, no external .mcc files referenced, and no slot errors,
    # both regions are guaranteed 100% identical byte-for-byte.
    if (
        not ref_a
        and not ref_b
        and data_a == data_b
        and not any(s.error for s in slots_a.values())
    ):
        report.files_identical_bytes += 1
        report.files_semantic_match += 1
        present_cnt = sum(1 for s in slots_a.values() if s.present)
        report.chunks_compared += present_cnt
        report.chunks_identical_raw += present_cnt
        report.chunks_semantic_match += present_cnt
        return ref_a, ref_b

    for idx in all_slots:
        sa = slots_a.get(idx)
        sb = slots_b.get(idx)
        cx, cz = _chunk_world_coords(path_a, idx)
        loc_tag = f"chunk({cx},{cz})[slot={idx}]"

        pa = sa.present if sa else False
        pb = sb.present if sb else False

        if not pa and not pb:
            ta = sa.timestamp if sa else 0
            tb = sb.timestamp if sb else 0
            if ta != tb:
                report.meta_empty_slot_timestamp_diffs += 1
                report.add_meta_sample(f"{rel} {loc_tag} empty-slot timestamp: {ta} vs {tb}")
            continue

        if pa and not pb:
            report.chunks_missing_in_b += 1
            file_has_semantic_diff = True
            if len(file_diffs) < max_diffs_per_file:
                file_diffs.append(f"{loc_tag}: missing in B")
            continue

        if pb and not pa:
            report.chunks_extra_in_b += 1
            file_has_semantic_diff = True
            if len(file_diffs) < max_diffs_per_file:
                file_diffs.append(f"{loc_tag}: extra in B")
            continue

        assert sa is not None and sb is not None
        report.chunks_compared += 1

        # Header metadata tracked separately
        if sa.timestamp != sb.timestamp:
            report.meta_timestamp_diffs += 1
            report.add_meta_sample(f"{rel} {loc_tag} timestamp: {sa.timestamp} vs {sb.timestamp}")
        if sa.comp_id != sb.comp_id:
            report.meta_compression_diffs += 1
            report.add_meta_sample(
                f"{rel} {loc_tag} compression: {_comp_label(sa.comp_id, sa.external)} vs {_comp_label(sb.comp_id, sb.external)}"
            )
        elif sa.external != sb.external:
            report.meta_external_flag_diffs += 1
            report.add_meta_sample(
                f"{rel} {loc_tag} external-flag: {sa.external} vs {sb.external}"
            )
        if sa.offset != sb.offset or sa.sector_count != sb.sector_count:
            report.meta_layout_diffs += 1
            report.add_meta_sample(
                f"{rel} {loc_tag} sectors: (off={sa.offset},cnt={sa.sector_count}) vs (off={sb.offset},cnt={sb.sector_count})"
            )

        if sa.error or sb.error:
            report.chunks_errors += 1
            msg = f"{loc_tag}: read error A={sa.error!r} B={sb.error!r}"
            file_errors.append(msg)
            continue

        # Fast path: identical compressed bytes + same codec => identical decoded bytes.
        if sa.comp_id == sb.comp_id and sa.payload == sb.payload:
            report.chunks_identical_raw += 1
            report.chunks_semantic_match += 1
            continue

        try:
            raw_a, trail_a, opaque_a = decompress_chunk_payload(sa.comp_id, sa.payload)
        except Exception as exc:
            report.chunks_errors += 1
            file_errors.append(f"{loc_tag}: decompress error in A ({_comp_label(sa.comp_id, sa.external)}): {exc}")
            continue
        try:
            raw_b, trail_b, opaque_b = decompress_chunk_payload(sb.comp_id, sb.payload)
        except Exception as exc:
            report.chunks_errors += 1
            file_errors.append(f"{loc_tag}: decompress error in B ({_comp_label(sb.comp_id, sb.external)}): {exc}")
            continue

        if opaque_a or opaque_b:
            report.chunks_mismatched += 1
            file_has_semantic_diff = True
            if len(file_diffs) < max_diffs_per_file:
                file_diffs.append(
                    f"{loc_tag}: opaque codec mismatch "
                    f"({_comp_label(sa.comp_id, sa.external)} vs {_comp_label(sb.comp_id, sb.external)})"
                )
            continue

        if raw_a == raw_b and trail_a == trail_b:
            report.chunks_semantic_match += 1
            continue

        dups_a: list[str] = []
        dups_b: list[str] = []
        try:
            doc_a = parse_nbt(
                raw_a,
                allow_trailing=True,
                allow_duplicate_keys=allow_duplicate_keys,
                duplicate_keys=dups_a if allow_duplicate_keys else None,
            )
        except Exception as exc:
            report.chunks_errors += 1
            file_errors.append(f"{loc_tag}: NBT parse error in A: {exc}")
            continue
        try:
            doc_b = parse_nbt(
                raw_b,
                allow_trailing=True,
                allow_duplicate_keys=allow_duplicate_keys,
                duplicate_keys=dups_b if allow_duplicate_keys else None,
            )
        except Exception as exc:
            report.chunks_errors += 1
            file_errors.append(f"{loc_tag}: NBT parse error in B: {exc}")
            continue
        if dups_a:
            report.warnings.append(
                f"A:{rel} {loc_tag}: allowed {len(dups_a)} duplicate compound key(s) (first={dups_a[0]})"
            )
        if dups_b:
            report.warnings.append(
                f"B:{rel} {loc_tag}: allowed {len(dups_b)} duplicate compound key(s) (first={dups_b[0]})"
            )

        total_d, sample_d = diff_nbt_documents(
            doc_a, doc_b, max_diffs=max(1, max_diffs_per_file), ignore_nbt_patterns=ignore_nbt_patterns
        )
        if trail_a != trail_b and not _path_ignored("$codec_trailing", ignore_nbt_patterns):
            total_d += 1
            if len(sample_d) < max_diffs_per_file:
                sample_d.append(
                    f"$codec_trailing: {len(trail_a)} bytes vs {len(trail_b)} bytes"
                )

        if total_d == 0:
            report.chunks_semantic_match += 1
        else:
            report.chunks_mismatched += 1
            file_has_semantic_diff = True
            if len(file_diffs) < max_diffs_per_file:
                first_msg = sample_d[0] if sample_d else "diff"
                file_diffs.append(f"{loc_tag} ({total_d} diffs): {first_msg}")

    if file_errors:
        report.files_errors.append({"file": rel, "errors": file_errors[:max_diffs_per_file]})
    if file_has_semantic_diff:
        report.files_mismatched.append({"file": rel, "kind": "region", "diffs": file_diffs})
    elif not file_errors:
        report.files_semantic_match += 1

    return ref_a, ref_b


def _compare_dat_files(
    rel: str,
    path_a: Path,
    path_b: Path,
    report: DiffReport,
    ignore_nbt_patterns: list[re.Pattern[str]],
    max_diffs_per_file: int,
    allow_duplicate_keys: bool = False,
) -> None:
    report.files_compared += 1
    raw_file_a = path_a.read_bytes()
    raw_file_b = path_b.read_bytes()
    if raw_file_a == raw_file_b:
        report.files_identical_bytes += 1
        report.files_semantic_match += 1
        return

    try:
        wrap_a, nbt_a, trail_a = decode_dat_bytes(raw_file_a)
    except Exception as exc:
        report.files_errors.append({"file": rel, "errors": [f"decode error in A: {exc}"]})
        return
    try:
        wrap_b, nbt_b, trail_b = decode_dat_bytes(raw_file_b)
    except Exception as exc:
        report.files_errors.append({"file": rel, "errors": [f"decode error in B: {exc}"]})
        return

    if wrap_a != wrap_b:
        report.meta_dat_wrapper_diffs += 1
        report.add_meta_sample(f"{rel} wrapper: {wrap_a} vs {wrap_b}")

    if nbt_a == nbt_b and trail_a == trail_b:
        report.files_semantic_match += 1
        return

    dups_a: list[str] = []
    dups_b: list[str] = []
    try:
        doc_a = parse_nbt(
            nbt_a,
            allow_trailing=True,
            allow_duplicate_keys=allow_duplicate_keys,
            duplicate_keys=dups_a if allow_duplicate_keys else None,
        )
    except Exception as exc:
        report.files_errors.append({"file": rel, "errors": [f"NBT parse error in A: {exc}"]})
        return
    try:
        doc_b = parse_nbt(
            nbt_b,
            allow_trailing=True,
            allow_duplicate_keys=allow_duplicate_keys,
            duplicate_keys=dups_b if allow_duplicate_keys else None,
        )
    except Exception as exc:
        report.files_errors.append({"file": rel, "errors": [f"NBT parse error in B: {exc}"]})
        return
    if dups_a:
        report.warnings.append(
            f"A:{rel}: allowed {len(dups_a)} duplicate compound key(s) (first={dups_a[0]})"
        )
    if dups_b:
        report.warnings.append(
            f"B:{rel}: allowed {len(dups_b)} duplicate compound key(s) (first={dups_b[0]})"
        )

    total_d, sample_d = diff_nbt_documents(
        doc_a, doc_b, max_diffs=max_diffs_per_file, ignore_nbt_patterns=ignore_nbt_patterns
    )
    if trail_a != trail_b and not _path_ignored("$codec_trailing", ignore_nbt_patterns):
        total_d += 1
        if len(sample_d) < max_diffs_per_file:
            sample_d.append(f"$codec_trailing: {len(trail_a)} bytes vs {len(trail_b)} bytes")

    if total_d == 0:
        report.files_semantic_match += 1
    else:
        report.files_mismatched.append(
            {"file": rel, "kind": "nbt", "total_diffs": total_d, "diffs": sample_d}
        )


def _compare_raw_files(
    rel: str,
    path_a: Path,
    path_b: Path,
    report: DiffReport,
) -> None:
    report.files_compared += 1
    a = path_a.read_bytes()
    b = path_b.read_bytes()
    if a == b:
        report.files_identical_bytes += 1
        report.files_semantic_match += 1
        return
    common = min(len(a), len(b))
    off = common
    for i in range(common):
        if a[i] != b[i]:
            off = i
            break
    if off < common:
        msg = f"byte offset {off}: 0x{a[off]:02x} vs 0x{b[off]:02x} (sizes {len(a)} vs {len(b)})"
    else:
        msg = f"size mismatch: {len(a)} vs {len(b)} (prefix identical)"
    report.files_mismatched.append({"file": rel, "kind": "raw", "diffs": [msg]})


def _should_ignore_path(rel: str, ignore_globs: list[str]) -> bool:
    for g in ignore_globs:
        if fnmatch.fnmatch(rel, g) or fnmatch.fnmatch(Path(rel).name, g):
            return True
    return False


def _collect_files(root: Path, ignore_globs: list[str]) -> dict[str, Path]:
    out: dict[str, Path] = {}
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames.sort()
        for fn in sorted(filenames):
            full = Path(dirpath) / fn
            rel = full.relative_to(root).as_posix()
            if _should_ignore_path(rel, ignore_globs):
                continue
            out[rel] = full
    return out


def _file_kind(rel: str) -> str:
    lower = rel.lower()
    if lower.endswith(".mca") or lower.endswith(".mcr"):
        return "region"
    if lower.endswith(".dat") or lower.endswith(".dat_old") or lower.endswith(".nbt"):
        return "nbt"
    if lower.endswith(".mcc"):
        return "mcc"
    return "raw"


def compare_paths(
    path_a: Path,
    path_b: Path,
    ignore_paths: Optional[list[str]] = None,
    ignore_nbt_paths: Optional[list[str]] = None,
    max_diffs: int = 50,
    max_diffs_per_file: int = 10,
    allow_duplicate_keys: bool = False,
) -> DiffReport:
    ignore_globs = ignore_paths or []
    ignore_nbt_patterns: list[re.Pattern[str]] = []
    for p in ignore_nbt_paths or []:
        try:
            ignore_nbt_patterns.append(re.compile(p))
        except re.error as exc:
            raise ValueError(f"Invalid --ignore-nbt-path regex {p!r}: {exc}") from exc

    if path_a.is_file() and path_b.is_file():
        report = DiffReport("file", str(path_a), str(path_b), max_diffs=max_diffs)
        kind = _file_kind(path_a.name)
        if kind == "region":
            _compare_region_files(
                path_a.name,
                path_a,
                path_b,
                report,
                ignore_nbt_patterns,
                max_diffs_per_file,
                allow_duplicate_keys=allow_duplicate_keys,
            )
        elif kind == "nbt":
            _compare_dat_files(
                path_a.name,
                path_a,
                path_b,
                report,
                ignore_nbt_patterns,
                max_diffs_per_file,
                allow_duplicate_keys=allow_duplicate_keys,
            )
        else:
            _compare_raw_files(path_a.name, path_a, path_b, report)
        return report

    if not path_a.is_dir() or not path_b.is_dir():
        raise FileNotFoundError(f"Both paths must be directories or both files: {path_a}, {path_b}")

    report = DiffReport("dir", str(path_a), str(path_b), max_diffs=max_diffs)
    files_a = _collect_files(path_a, ignore_globs)
    files_b = _collect_files(path_b, ignore_globs)

    referenced_mcc_a: set[Path] = set()
    referenced_mcc_b: set[Path] = set()

    common_rels = sorted(set(files_a.keys()) & set(files_b.keys()))
    # Process region files first so referenced .mcc files are recorded.
    for rel in common_rels:
        if _file_kind(rel) == "region":
            ra, rb = _compare_region_files(
                rel,
                files_a[rel],
                files_b[rel],
                report,
                ignore_nbt_patterns,
                max_diffs_per_file,
                allow_duplicate_keys=allow_duplicate_keys,
            )
            referenced_mcc_a.update(ra)
            referenced_mcc_b.update(rb)

    for rel in common_rels:
        kind = _file_kind(rel)
        if kind == "region":
            continue
        if kind == "mcc":
            # Skip .mcc files already compared through their owning .mca slot.
            if files_a[rel] in referenced_mcc_a and files_b[rel] in referenced_mcc_b:
                continue
            _compare_raw_files(rel, files_a[rel], files_b[rel], report)
        elif kind == "nbt":
            _compare_dat_files(
                rel,
                files_a[rel],
                files_b[rel],
                report,
                ignore_nbt_patterns,
                max_diffs_per_file,
                allow_duplicate_keys=allow_duplicate_keys,
            )
        else:
            _compare_raw_files(rel, files_a[rel], files_b[rel], report)

    for rel in sorted(set(files_a.keys()) - set(files_b.keys())):
        if _file_kind(rel) == "mcc" and files_a[rel] in referenced_mcc_a:
            continue
        report.files_missing_in_b.append(rel)

    for rel in sorted(set(files_b.keys()) - set(files_a.keys())):
        if _file_kind(rel) == "mcc" and files_b[rel] in referenced_mcc_b:
            continue
        report.files_extra_in_b.append(rel)

    return report


def format_report(report: DiffReport, max_diffs: int = 50) -> str:
    lines: list[str] = []
    status = "SEMANTIC_MATCH" if not report.has_semantic_failures() else "DIFF_FOUND"
    lines.append(f"[{status}] {report.path_a} vs {report.path_b}")
    lines.append(
        f"Files: compared={report.files_compared} raw_equal={report.files_identical_bytes} "
        f"semantic_match={report.files_semantic_match} mismatched={len(report.files_mismatched)} "
        f"missing_in_b={len(report.files_missing_in_b)} extra_in_b={len(report.files_extra_in_b)} "
        f"errors={len(report.files_errors)}"
    )
    if (
        report.chunks_compared
        or report.chunks_missing_in_b
        or report.chunks_extra_in_b
        or report.chunks_mismatched
        or report.chunks_errors
    ):
        lines.append(
            f"Chunks: compared={report.chunks_compared} raw_equal={report.chunks_identical_raw} "
            f"semantic_match={report.chunks_semantic_match} mismatched={report.chunks_mismatched} "
            f"missing_in_b={report.chunks_missing_in_b} extra_in_b={report.chunks_extra_in_b} "
            f"errors={report.chunks_errors}"
        )
    lines.append(
        f"Header/Wrapper meta (separate from semantic NBT): "
        f"timestamps={report.meta_timestamp_diffs} "
        f"empty_slot_timestamps={report.meta_empty_slot_timestamp_diffs} "
        f"compression={report.meta_compression_diffs} "
        f"external_flag={report.meta_external_flag_diffs} "
        f"sector_layout={report.meta_layout_diffs} "
        f"dat_wrapper={report.meta_dat_wrapper_diffs}"
    )

    if report.files_missing_in_b:
        lines.append(f"Missing in B ({len(report.files_missing_in_b)}):")
        for rel in report.files_missing_in_b[:max_diffs]:
            lines.append(f"  - {rel}")
    if report.files_extra_in_b:
        lines.append(f"Extra in B ({len(report.files_extra_in_b)}):")
        for rel in report.files_extra_in_b[:max_diffs]:
            lines.append(f"  + {rel}")
    if report.files_mismatched:
        lines.append(f"Mismatched files ({len(report.files_mismatched)}):")
        for item in report.files_mismatched[:max_diffs]:
            lines.append(f"  * {item['file']} [{item['kind']}]:")
            for d in item["diffs"][:max_diffs]:
                lines.append(f"      {d}")
    if report.files_errors:
        lines.append(f"Errors ({len(report.files_errors)}):")
        for item in report.files_errors[:max_diffs]:
            lines.append(f"  ! {item['file']}:")
            for e in item["errors"][:max_diffs]:
                lines.append(f"      {e}")
    if report.meta_samples:
        lines.append(f"Metadata diff samples ({len(report.meta_samples)} shown):")
        for s in report.meta_samples[:max_diffs]:
            lines.append(f"  ~ {s}")
    if report.warnings:
        lines.append(f"Warnings ({len(report.warnings)}):")
        for w in report.warnings[:max_diffs]:
            lines.append(f"  ? {w}")
    return "\n".join(lines)


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Strict Minecraft save diff verifier.")
    parser.add_argument("path_a", type=Path, help="Reference save directory or file (A)")
    parser.add_argument("path_b", type=Path, help="Candidate save directory or file (B)")
    parser.add_argument(
        "--ignore-path",
        action="append",
        default=[],
        help="Glob pattern (relative POSIX path or basename) to skip (repeatable)",
    )
    parser.add_argument(
        "--ignore-nbt-path",
        action="append",
        default=[],
        help="Regex matching NBT paths like '$.Data.Time' or special targets ($root.__name__, $trailing, $codec_trailing) (repeatable)",
    )
    parser.add_argument("--max-diffs", type=int, default=50, help="Max top-level diffs to print")
    parser.add_argument(
        "--max-diffs-per-file", type=int, default=10, help="Max diffs per mismatched file/chunk"
    )
    parser.add_argument("--json", type=Path, default=None, help="Write JSON report to path")
    parser.add_argument("--strict-timestamps", action="store_true")
    parser.add_argument("--strict-compression", action="store_true")
    parser.add_argument("--strict-layout", action="store_true")
    parser.add_argument("--strict-all-meta", action="store_true")
    parser.add_argument(
        "--allow-duplicate-keys",
        action="store_true",
        help="Accept duplicate compound keys with vanilla last-wins semantics (emits warnings)",
    )
    parser.add_argument("--quiet", action="store_true")
    args = parser.parse_args(argv)

    strict_ts = args.strict_timestamps or args.strict_all_meta
    strict_comp = args.strict_compression or args.strict_all_meta
    strict_layout = args.strict_layout or args.strict_all_meta

    report = compare_paths(
        args.path_a,
        args.path_b,
        ignore_paths=args.ignore_path,
        ignore_nbt_paths=args.ignore_nbt_path,
        max_diffs=args.max_diffs,
        max_diffs_per_file=args.max_diffs_per_file,
        allow_duplicate_keys=args.allow_duplicate_keys,
    )

    if args.json is not None:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(report.to_dict(), indent=2) + "\n", encoding="utf-8")

    if not args.quiet:
        print(format_report(report, max_diffs=args.max_diffs))

    if report.has_strict_failures(strict_ts, strict_comp, strict_layout):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
