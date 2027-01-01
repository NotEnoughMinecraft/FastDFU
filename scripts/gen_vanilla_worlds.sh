#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MC_DIR="${FASTDFU_MC_DIR:-$ROOT_DIR/.local/mc}"
OUT_DIR="${FASTDFU_SEED_DIR:-$ROOT_DIR/.local/runs/seed-worlds}"
WORK_ROOT="${FASTDFU_WORK_DIR:-$ROOT_DIR/.local/runs/gen-work}"
SEED="1234567890"
LEVEL_TYPE=""
PROFILE="standard"
XMX="2G"
BASE_PORT=25580
TIMEOUT_SEC=300
ONLY_OVERWORLD=0
VERSIONS=()

usage() {
  cat <<EOF
Usage: $0 [options] [version ...]

Options:
  --seed SEED          World seed (default: $SEED)
  --level-type TYPE    Override level-type in server.properties (auto: default for <=1.18, normal for >=1.19)
  --profile NAME       standard | large (default: standard)
  --out DIR            Output directory for seed worlds (default: $OUT_DIR)
  --xmx MEM            JVM max heap (default: $XMX)
  --port PORT          Starting TCP port (default: $BASE_PORT)
  --timeout SEC        Per-version timeout in seconds (default: $TIMEOUT_SEC)
  --only-overworld     Skip Nether/End forceload commands
  -h, --help           Show this help

Default versions: 26.4.1 1.21.11 1.20.6 1.20.4 1.16.5 1.12.2
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --seed) SEED="$2"; shift 2 ;;
    --level-type) LEVEL_TYPE="$2"; shift 2 ;;
    --profile) PROFILE="$2"; shift 2 ;;
    --out) OUT_DIR="$2"; shift 2 ;;
    --xmx) XMX="$2"; shift 2 ;;
    --port) BASE_PORT="$2"; shift 2 ;;
    --timeout) TIMEOUT_SEC="$2"; shift 2 ;;
    --only-overworld) ONLY_OVERWORLD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    *) VERSIONS+=("$1"); shift ;;
  esac
done

if [[ ${#VERSIONS[@]} -eq 0 ]]; then
  VERSIONS=("26.4.1" "1.21.11" "1.20.6" "1.20.4" "1.16.5" "1.12.2")
fi

if [[ "$PROFILE" != "standard" && "$PROFILE" != "large" ]]; then
  echo "ERROR: unknown profile '$PROFILE' (expected standard or large)" >&2
  exit 2
fi

mkdir -p "$OUT_DIR" "$WORK_ROOT"

pick_java() {
  local ver="$1"
  local meta="$MC_DIR/$ver/version.json"
  local maj=21
  if [[ -f "$meta" ]]; then
    maj="$(jq -r '.javaVersion.majorVersion // 21' "$meta")"
  fi
  if [[ "$maj" -ge 25 ]]; then
    echo "/usr/lib/jvm/java-25-openjdk-amd64/bin/java"
  else
    echo "/usr/lib/jvm/java-21-openjdk-amd64/bin/java"
  fi
}

ver_supports_forceload() {
  local ver="$1"
  # 1.12.2 has no /forceload command; 1.13.1+ does.
  case "$ver" in
    1.12.*|1.11.*|1.10.*|1.9.*|1.8.*|1.13) return 1 ;;
    *) return 0 ;;
  esac
}

default_level_type() {
  local ver="$1"
  case "$ver" in
    1.12.*|1.13.*|1.14.*|1.15.*|1.16.*|1.17.*|1.18.*) echo "default" ;;
    *) echo "minecraft\\:normal" ;;
  esac
}

port="$BASE_PORT"
for ver in "${VERSIONS[@]}"; do
  jar_path="$MC_DIR/$ver/server.jar"
  if [[ ! -f "$jar_path" ]]; then
    echo "ERROR: missing $jar_path (run scripts/fetch-vanilla.sh $ver)" >&2
    exit 1
  fi

  java_bin="$(pick_java "$ver")"
  label="$ver"
  if [[ "$PROFILE" != "standard" ]]; then
    label="${ver}-${PROFILE}"
  fi
  work_dir="$WORK_ROOT/$label"
  dest_dir="$OUT_DIR/$label"
  meta_out="$OUT_DIR/${label}.meta.json"
  log_out="$OUT_DIR/${label}.gen.log"

  rm -rf "$work_dir" "$dest_dir"
  mkdir -p "$work_dir"

  lt="${LEVEL_TYPE:-$(default_level_type "$ver")}"
  printf "eula=true\n" > "$work_dir/eula.txt"
  cat > "$work_dir/server.properties" <<EOF
online-mode=false
level-name=world
level-seed=$SEED
level-type=$lt
gamemode=survival
difficulty=normal
generate-structures=true
spawn-protection=0
view-distance=10
simulation-distance=10
max-tick-time=-1
sync-chunk-writes=true
server-ip=127.0.0.1
server-port=$port
enable-rcon=false
enable-query=false
EOF
  port=$((port + 1))

  bundler_dir="$MC_DIR/$ver/bundler-cache"
  mkdir -p "$bundler_dir"
  supports_fl=0
  if ver_supports_forceload "$ver"; then
    supports_fl=1
  fi

  echo "[$label] generating (java=$java_bin, profile=$PROFILE, seed=$SEED, level-type=$lt)..."

  python3 - "$java_bin" "$XMX" "$bundler_dir" "$jar_path" "$work_dir" "$ver" "$PROFILE" "$supports_fl" "$ONLY_OVERWORLD" "$TIMEOUT_SEC" "$log_out" "$meta_out" "$SEED" "$lt" <<'PYEOF'
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import threading
import time

(
    java_bin,
    xmx,
    bundler_dir,
    jar_path,
    work_dir_s,
    ver,
    profile,
    supports_fl_s,
    only_ow_s,
    timeout_s,
    log_out_s,
    meta_out_s,
    seed,
    level_type,
) = sys.argv[1:]

work_dir = Path(work_dir_s)
world_dir = work_dir / "world"
log_out = Path(log_out_s)
meta_out = Path(meta_out_s)
supports_fl = supports_fl_s == "1"
only_ow = only_ow_s == "1"
timeout = float(timeout_s)

def count_chunks(wdir: Path) -> dict[str, int]:
    counts: dict[str, int] = {}
    if not wdir.exists():
        return counts
    for p in sorted(wdir.rglob("*.mca")):
        rel_dir = p.parent.relative_to(wdir).as_posix()
        data = p.read_bytes()
        if len(data) < 4096:
            counts.setdefault(rel_dir, 0)
            continue
        c = 0
        for i in range(1024):
            loc = struct.unpack_from(">I", data, i * 4)[0]
            if loc != 0:
                c += 1
        counts[rel_dir] = counts.get(rel_dir, 0) + c
    return counts

def build_forceload_cmds() -> list[tuple[str, int, str]]:
    """Return list of (command, expected_min_chunks_in_dim_hint, label)."""
    cmds: list[tuple[str, int, str]] = []
    if profile == "standard":
        # 16x16 = 256 chunks spanning all 4 origin regions (r.-1.-1, r.-1.0, r.0.-1, r.0.0)
        cmds.append(("forceload add -128 -128 127 127", 256, "ow-origin"))
        if not only_ow:
            cmds.append(("execute in minecraft:the_nether run forceload add -64 -64 63 63", 64, "nether-origin"))
            cmds.append(("execute in minecraft:the_end run forceload add -64 -64 63 63", 64, "end-origin"))
    else:
        # large profile: 48x48 = 2304 chunks spanning 4 regions around origin in 16x16 tiles
        for tx in range(-384, 384, 256):
            for tz in range(-384, 384, 256):
                cmds.append((f"forceload add {tx} {tz} {tx + 255} {tz + 255}", 0, f"ow-{tx}-{tz}"))
        if not only_ow:
            cmds.append(("execute in minecraft:the_nether run forceload add -128 -128 127 127", 0, "nether"))
            cmds.append(("execute in minecraft:the_end run forceload add -128 -128 127 127", 0, "end"))
    return cmds

cmd = [
    java_bin,
    f"-Xmx{xmx}",
    f"-DbundlerRepoDir={bundler_dir}",
    "-jar",
    jar_path,
    "nogui",
]

t0 = time.monotonic()
ready_ev = threading.Event()
saved_count = 0
saved_lock = threading.Lock()
saved_cond = threading.Condition(saved_lock)
done_line = ""
log_lines: list[str] = []

log_f = log_out.open("w", encoding="utf-8", errors="replace")
proc = subprocess.Popen(
    cmd,
    cwd=str(work_dir),
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    stderr=subprocess.STDOUT,
    text=True,
    bufsize=1,
)

def reader():
    global saved_count, done_line
    assert proc.stdout is not None
    for line in proc.stdout:
        log_f.write(line)
        log_f.flush()
        log_lines.append(line)
        if "Done (" in line and ")! For help" in line:
            done_line = line.strip()
            ready_ev.set()
        if "Saved the game" in line or "Saved the world" in line:
            with saved_cond:
                saved_count += 1
                saved_cond.notify_all()

th = threading.Thread(target=reader, daemon=True)
th.start()

def send(line: str):
    assert proc.stdin is not None
    proc.stdin.write(line + "\n")
    proc.stdin.flush()

def wait_for_save(prev_count: int, max_wait: float) -> bool:
    deadline = time.monotonic() + max_wait
    with saved_cond:
        while saved_count <= prev_count:
            rem = deadline - time.monotonic()
            if rem <= 0 or proc.poll() is not None:
                return False
            saved_cond.wait(timeout=min(0.5, rem))
        return True

ok = ready_ev.wait(timeout=timeout)
if not ok or proc.poll() is not None:
    proc.kill()
    proc.wait(timeout=10)
    th.join(timeout=5)
    log_f.close()
    tail = "".join(log_lines[-30:])
    print(f"ERROR: server {ver} failed to become ready (rc={proc.returncode}):\n{tail}", file=sys.stderr)
    sys.exit(1)

ready_ms = (time.monotonic() - t0) * 1000.0
print(f"  ready in {ready_ms:.0f} ms ({done_line})")

if supports_fl:
    fl_cmds = build_forceload_cmds()
    for c, _, _ in fl_cmds:
        send(c)
    # Wait for forced chunks to finish generating by flushing and watching chunk count stabilize.
    # Target minimum total chunks (approx, since spawn chunks vary across versions):
    target_ow = 256 if profile == "standard" else 2304
    target_dim = 0 if only_ow else (64 if profile == "standard" else 256)
    last_counts: dict[str, int] = {}
    stable_rounds = 0
    for round_idx in range(40):
        elapsed = time.monotonic() - t0
        if elapsed > timeout:
            print(f"  WARN: timeout reached during chunk gen at round {round_idx}", file=sys.stderr)
            break
        time.sleep(2.0)
        with saved_lock:
            sc = saved_count
        send("save-all flush")
        wait_for_save(sc, 30.0)
        cur = count_chunks(world_dir)
        # Only track region chunk counts for stability (entity chunks drift slightly as mobs roam).
        reg_cur = {k: v for k, v in cur.items() if k.endswith("region")}
        total_chunks = sum(reg_cur.values())
        ow_key = "dimensions/minecraft/overworld/region" if "dimensions/minecraft/overworld/region" in reg_cur else "region"
        ow_chunks = reg_cur.get(ow_key, 0)
        other_region_dirs = [v for k, v in reg_cur.items() if k != ow_key]
        enough_ow = ow_chunks >= target_ow
        enough_dims = only_ow or (len(other_region_dirs) >= 2 and all(v >= target_dim for v in other_region_dirs[:2]))
        if reg_cur == last_counts and enough_ow and enough_dims:
            stable_rounds += 1
        elif reg_cur == last_counts and round_idx >= 4 and total_chunks > 0:
            stable_rounds += 1
        else:
            stable_rounds = 0
        last_counts = reg_cur
        if round_idx % 2 == 0 or stable_rounds >= 2:
            print(f"  round {round_idx}: chunks={cur}")
        if stable_rounds >= 2:
            break
    # Remove forceload tickets cleanly before final save.
    send("execute in minecraft:overworld run forceload remove all")
    if not only_ow:
        send("execute in minecraft:the_nether run forceload remove all")
        send("execute in minecraft:the_end run forceload remove all")
    with saved_lock:
        sc = saved_count
    send("save-all flush")
    wait_for_save(sc, 30.0)
else:
    with saved_lock:
        sc = saved_count
    send("save-all")
    wait_for_save(sc, 20.0)

send("stop")
try:
    proc.wait(timeout=60)
except subprocess.TimeoutExpired:
    proc.kill()
    proc.wait(timeout=10)
th.join(timeout=5)
log_f.close()

wall_ms = (time.monotonic() - t0) * 1000.0
final_counts = count_chunks(world_dir)
meta = {
    "version": ver,
    "profile": profile,
    "seed": seed,
    "level_type": level_type,
    "java_bin": java_bin,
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
if proc.returncode != 0:
    sys.exit(proc.returncode)
PYEOF

  if [[ ! -d "$work_dir/world" ]]; then
    echo "ERROR: $work_dir/world was not created" >&2
    exit 1
  fi
  mv "$work_dir/world" "$dest_dir"
  rm -rf "$work_dir"
  echo "[$label] saved -> $dest_dir (meta: $meta_out)"
done
