#!/usr/bin/env python3
"""Shared vanilla Minecraft server runner and .mca chunk counting helpers.

Eliminates duplicated inline Python heredocs across gen_vanilla_worlds.sh,
run_vanilla_upgrade.sh, and run_e2e_suite.sh. Zero external dependencies.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import struct
import subprocess
import sys
import threading
import time
from typing import Callable, Optional

SECTOR_BYTES = 4096
HEADER_ENTRIES = 1024


def count_chunks(world_dir: Path) -> dict[str, int]:
    """Count non-empty chunk slots in all .mca files grouped by parent directory."""
    counts: dict[str, int] = {}
    if not world_dir.exists():
        return counts
    for p in sorted(world_dir.rglob("*.mca")):
        rel_dir = p.parent.relative_to(world_dir).as_posix()
        data = p.read_bytes()
        if len(data) < SECTOR_BYTES:
            counts.setdefault(rel_dir, 0)
            continue
        present = sum(1 for i in range(HEADER_ENTRIES) if struct.unpack_from(">I", data, i * 4)[0] != 0)
        counts[rel_dir] = counts.get(rel_dir, 0) + present
    return counts


def _terminate_and_join(proc: subprocess.Popen[str], thread: threading.Thread) -> None:
    try:
        proc.wait(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=10)
    thread.join(timeout=5)


def _send_line(proc: subprocess.Popen[str], line: str) -> None:
    if proc.stdin is None:
        return
    try:
        proc.stdin.write(line + "\n")
        proc.stdin.flush()
    except BrokenPipeError:
        pass


def _build_forceload_cmds(profile: str, only_overworld: bool) -> list[str]:
    cmds: list[str] = []
    if profile == "standard":
        # 16x16 = 256 chunks spanning all 4 origin regions.
        cmds.append("forceload add -128 -128 127 127")
        if not only_overworld:
            cmds.append("execute in minecraft:the_nether run forceload add -64 -64 63 63")
            cmds.append("execute in minecraft:the_end run forceload add -64 -64 63 63")
    else:
        # large profile: 48x48 = 2304 chunks spanning 4 regions around origin.
        for tx in range(-384, 384, 256):
            for tz in range(-384, 384, 256):
                cmds.append(f"forceload add {tx} {tz} {tx + 255} {tz + 255}")
        if not only_overworld:
            cmds.append("execute in minecraft:the_nether run forceload add -128 -128 127 127")
            cmds.append("execute in minecraft:the_end run forceload add -128 -128 127 127")
    return cmds


def _start_server(
    cmd: list[str],
    cwd: Path,
    log_path: Path,
    on_line: Callable[[str, float], None],
) -> tuple[subprocess.Popen[str], threading.Thread, object]:
    log_f = log_path.open("w", encoding="utf-8", errors="replace")
    proc = subprocess.Popen(
        cmd,
        cwd=str(cwd),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )

    def reader() -> None:
        assert proc.stdout is not None
        for line in proc.stdout:
            now = time.monotonic()
            log_f.write(line)
            log_f.flush()
            on_line(line, now)

    th = threading.Thread(target=reader, daemon=True)
    th.start()
    return proc, th, log_f


def cmd_gen_world(args: argparse.Namespace) -> int:
    work_dir = Path(args.work_dir)
    world_dir = work_dir / "world"
    log_out = Path(args.log_out)
    meta_out = Path(args.meta_out)
    supports_fl = bool(args.supports_forceload)
    only_ow = bool(args.only_overworld)
    timeout = float(args.timeout)

    cmd = [args.java_bin, f"-Xmx{args.xmx}", f"-DbundlerRepoDir={args.bundler_dir}", "-jar", args.jar_path, "nogui"]

    t0 = time.monotonic()
    ready_ev = threading.Event()
    saved_count = 0
    saved_lock = threading.Lock()
    saved_cond = threading.Condition(saved_lock)
    done_line = ""
    log_lines: list[str] = []

    def on_line(line: str, _now: float) -> None:
        nonlocal saved_count, done_line
        log_lines.append(line)
        if "Done (" in line and ")! For help" in line:
            done_line = line.strip()
            ready_ev.set()
        if "Saved the game" in line or "Saved the world" in line:
            with saved_cond:
                saved_count += 1
                saved_cond.notify_all()

    def wait_for_save(prev_count: int, max_wait: float) -> bool:
        deadline = time.monotonic() + max_wait
        with saved_cond:
            while saved_count <= prev_count:
                rem = deadline - time.monotonic()
                if rem <= 0 or proc.poll() is not None:
                    return False
                saved_cond.wait(timeout=min(0.5, rem))
            return True

    proc, th, log_f = _start_server(cmd, work_dir, log_out, on_line)
    try:
        ok = ready_ev.wait(timeout=timeout)
        if not ok or proc.poll() is not None:
            proc.kill()
            _terminate_and_join(proc, th)
            tail = "".join(log_lines[-30:])
            print(f"ERROR: server {args.version} failed to become ready (rc={proc.returncode}):\n{tail}", file=sys.stderr)
            return 1

        ready_ms = (time.monotonic() - t0) * 1000.0
        print(f"  ready in {ready_ms:.0f} ms ({done_line})")

        if supports_fl:
            for c in _build_forceload_cmds(args.profile, only_ow):
                _send_line(proc, c)
            target_ow = 256 if args.profile == "standard" else 2304
            target_dim = 0 if only_ow else (64 if args.profile == "standard" else 256)
            last_counts: dict[str, int] = {}
            stable_rounds = 0
            for round_idx in range(40):
                if time.monotonic() - t0 > timeout:
                    print(f"  WARN: timeout reached during chunk gen at round {round_idx}", file=sys.stderr)
                    break
                time.sleep(2.0)
                with saved_lock:
                    sc = saved_count
                _send_line(proc, "save-all flush")
                wait_for_save(sc, 30.0)
                cur = count_chunks(world_dir)
                reg_cur = {k: v for k, v in cur.items() if k.endswith("region")}
                ow_key = (
                    "dimensions/minecraft/overworld/region"
                    if "dimensions/minecraft/overworld/region" in reg_cur
                    else "region"
                )
                ow_chunks = reg_cur.get(ow_key, 0)
                other_dirs = [v for k, v in reg_cur.items() if k != ow_key]
                enough_ow = ow_chunks >= target_ow
                enough_dims = only_ow or (len(other_dirs) >= 2 and all(v >= target_dim for v in other_dirs[:2]))
                if reg_cur == last_counts and ((enough_ow and enough_dims) or (round_idx >= 4 and sum(reg_cur.values()) > 0)):
                    stable_rounds += 1
                else:
                    stable_rounds = 0
                last_counts = reg_cur
                if round_idx % 2 == 0 or stable_rounds >= 2:
                    print(f"  round {round_idx}: chunks={cur}")
                if stable_rounds >= 2:
                    break
            _send_line(proc, "execute in minecraft:overworld run forceload remove all")
            if not only_ow:
                _send_line(proc, "execute in minecraft:the_nether run forceload remove all")
                _send_line(proc, "execute in minecraft:the_end run forceload remove all")
            with saved_lock:
                sc = saved_count
            _send_line(proc, "save-all flush")
            wait_for_save(sc, 30.0)
        else:
            with saved_lock:
                sc = saved_count
            _send_line(proc, "save-all")
            wait_for_save(sc, 20.0)

        _send_line(proc, "stop")
        _terminate_and_join(proc, th)
    finally:
        log_f.close()

    wall_ms = (time.monotonic() - t0) * 1000.0
    final_counts = count_chunks(world_dir)
    meta = {
        "version": args.version,
        "profile": args.profile,
        "seed": args.seed,
        "level_type": args.level_type,
        "java_bin": args.java_bin,
        "done_line": done_line,
        "ready_ms": round(ready_ms, 1),
        "wall_ms": round(wall_ms, 1),
        "exit_code": proc.returncode,
        "chunk_counts_by_dir": final_counts,
        "total_mca_chunks": sum(final_counts.values()),
        "top_level_entries": sorted(p.name for p in world_dir.iterdir()) if world_dir.exists() else [],
    }
    meta_out.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    print(f"  stopped rc={proc.returncode} wall={wall_ms:.0f} ms chunks={final_counts}")
    return int(proc.returncode or 0)


def cmd_upgrade(args: argparse.Namespace) -> int:
    run_dir = Path(args.run_dir)
    world_dir = run_dir / "world"
    log_path = Path(args.log_path)
    meta_path = Path(args.meta_path)
    timeout = float(args.timeout)

    cmd = [
        args.java_bin,
        f"-Xmx{args.xmx}",
        f"-DbundlerRepoDir={args.bundler_dir}",
        "-jar",
        args.jar_path,
        "--nogui",
        "--universe",
        str(run_dir),
        "--world",
        "world",
        "--port",
        str(args.port),
        "--forceUpgrade",
    ]
    if args.erase_cache:
        cmd.append("--eraseCache")
    if args.recreate_region_files:
        cmd.append("--recreateRegionFiles")

    t_start = time.monotonic()
    t_upgrade_start: Optional[float] = None
    t_upgrade_end: Optional[float] = None
    t_ready: Optional[float] = None
    ready_ev = threading.Event()
    upgrade_lines: list[str] = []
    log_lines: list[str] = []

    def on_line(line: str, now: float) -> None:
        nonlocal t_upgrade_start, t_upgrade_end, t_ready
        log_lines.append(line)
        s = line.strip()
        if "Forcing world upgrade!" in s or "Forcing upgrade!" in s or "Upgrading all chunks" in s:
            if t_upgrade_start is None:
                t_upgrade_start = now
            upgrade_lines.append(s)
        elif "World optimizaton finished" in s or "World optimization finished" in s:
            t_upgrade_end = now
            upgrade_lines.append(s)
        elif "Starting minecraft server version" in s or "Counting chunks" in s or "Upgrading " in s:
            upgrade_lines.append(s)
        elif "Done (" in s and ")! For help" in s:
            t_ready = now
            ready_ev.set()

    proc, th, log_f = _start_server(cmd, run_dir, log_path, on_line)
    try:
        deadline = t_start + timeout
        stop_sent = False
        while proc.poll() is None:
            if ready_ev.is_set() and not stop_sent:
                _send_line(proc, "stop")
                stop_sent = True
            if time.monotonic() > deadline:
                proc.kill()
                _terminate_and_join(proc, th)
                print(f"ERROR: timeout after {timeout}s", file=sys.stderr)
                return 1
            time.sleep(0.1)
        _terminate_and_join(proc, th)
    finally:
        log_f.close()

    t_end = time.monotonic()
    final_counts = count_chunks(world_dir)
    meta = {
        "seed_dir": args.seed_dir,
        "target_version": args.target_ver,
        "erase_cache": bool(args.erase_cache),
        "recreate_region_files": bool(args.recreate_region_files),
        "exit_code": proc.returncode,
        "total_wall_ms": round((t_end - t_start) * 1000.0, 1),
        "upgrade_phase_ms": round((t_upgrade_end - t_upgrade_start) * 1000.0, 1)
        if (t_upgrade_start is not None and t_upgrade_end is not None)
        else None,
        "ready_ms": round((t_ready - t_start) * 1000.0, 1) if t_ready is not None else None,
        "upgrade_lines": upgrade_lines,
        "chunk_counts_by_dir": final_counts,
        "total_mca_chunks": sum(final_counts.values()),
        "top_level_entries": sorted(p.name for p in world_dir.iterdir()),
    }
    meta_path.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    print(
        f"  rc={proc.returncode} total_wall={meta['total_wall_ms']:.0f} ms "
        f"upgrade_phase={meta['upgrade_phase_ms']} ms chunks={final_counts}"
    )
    if proc.returncode != 0:
        print("".join(log_lines[-30:]), file=sys.stderr)
    return int(proc.returncode or 0)


def cmd_boot_check(args: argparse.Namespace) -> int:
    bdir = Path(args.boot_dir)
    ready_ev = threading.Event()
    lines: list[str] = []

    def on_line(line: str, _now: float) -> None:
        lines.append(line)
        if "Done (" in line and ")! For help" in line:
            ready_ev.set()

    cmd = [
        args.java_bin,
        f"-Xmx{args.xmx}",
        f"-DbundlerRepoDir={args.bundler_dir}",
        "-jar",
        args.jar_path,
        "--nogui",
        "--universe",
        str(bdir),
        "--world",
        "world",
    ]
    proc, th, log_f = _start_server(cmd, bdir, bdir / "boot.log", on_line)
    try:
        ok = ready_ev.wait(timeout=float(args.timeout))
        if ok:
            _send_line(proc, "stop")
        _terminate_and_join(proc, th)
    finally:
        log_f.close()

    bad = [
        ln.strip()
        for ln in lines
        if any(k in ln for k in ("ERROR", "Exception", "Corrupt", "Failed", "FATAL"))
        and "native-access" not in ln
        and "Unsafe" not in ln
    ]
    res = {"world": args.label, "ok": ok, "rc": proc.returncode, "bad_lines": len(bad), "sample_bad": bad[:5]}
    (bdir / "boot.json").write_text(json.dumps(res, indent=2) + "\n", encoding="utf-8")
    print(f"  boot-{args.label}: ok={ok} rc={proc.returncode} bad_lines={len(bad)}")
    return 0


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Shared vanilla Minecraft server runner.")
    sub = parser.add_subparsers(dest="command", required=True)

    p_gen = sub.add_parser("gen-world")
    p_gen.add_argument("--java-bin", required=True)
    p_gen.add_argument("--xmx", required=True)
    p_gen.add_argument("--bundler-dir", required=True)
    p_gen.add_argument("--jar-path", required=True)
    p_gen.add_argument("--work-dir", required=True)
    p_gen.add_argument("--version", required=True)
    p_gen.add_argument("--profile", required=True)
    p_gen.add_argument("--supports-forceload", type=int, required=True)
    p_gen.add_argument("--only-overworld", type=int, required=True)
    p_gen.add_argument("--timeout", type=float, required=True)
    p_gen.add_argument("--log-out", required=True)
    p_gen.add_argument("--meta-out", required=True)
    p_gen.add_argument("--seed", required=True)
    p_gen.add_argument("--level-type", required=True)
    p_gen.set_defaults(func=cmd_gen_world)

    p_up = sub.add_parser("upgrade")
    p_up.add_argument("--java-bin", required=True)
    p_up.add_argument("--xmx", required=True)
    p_up.add_argument("--bundler-dir", required=True)
    p_up.add_argument("--jar-path", required=True)
    p_up.add_argument("--run-dir", required=True)
    p_up.add_argument("--target-ver", required=True)
    p_up.add_argument("--erase-cache", type=int, required=True)
    p_up.add_argument("--recreate-region-files", type=int, required=True)
    p_up.add_argument("--port", type=int, required=True)
    p_up.add_argument("--timeout", type=float, required=True)
    p_up.add_argument("--log-path", required=True)
    p_up.add_argument("--meta-path", required=True)
    p_up.add_argument("--seed-dir", required=True)
    p_up.set_defaults(func=cmd_upgrade)

    p_boot = sub.add_parser("boot-check")
    p_boot.add_argument("--java-bin", required=True)
    p_boot.add_argument("--xmx", default="3G")
    p_boot.add_argument("--bundler-dir", required=True)
    p_boot.add_argument("--jar-path", required=True)
    p_boot.add_argument("--boot-dir", required=True)
    p_boot.add_argument("--label", required=True)
    p_boot.add_argument("--timeout", type=float, default=120.0)
    p_boot.set_defaults(func=cmd_boot_check)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
