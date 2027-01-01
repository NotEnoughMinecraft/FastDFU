#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MC_DIR="${FASTDFU_MC_DIR:-$ROOT_DIR/.local/mc}"
OUT_ROOT="${FASTDFU_VANILLA_OUT_DIR:-$ROOT_DIR/.local/runs/vanilla-out}"
TARGET_VER="26.4.1"
JAVA_BIN="/usr/lib/jvm/java-25-openjdk-amd64/bin/java"
XMX="4G"
NAME=""
ERASE_CACHE=0
RECREATE_REGION_FILES=0
VERIFY_DETERMINISM=0
PORT=25620
TIMEOUT_SEC=600
SEED_DIR=""

usage() {
  cat <<EOF
Usage: $0 [options] <seed_world_dir>

Options:
  --name NAME               Output run name under $OUT_ROOT (default: basename of seed_world_dir)
  --target-ver VER          Target vanilla server version (default: $TARGET_VER)
  --java PATH               Java binary (default: $JAVA_BIN)
  --xmx MEM                 JVM max heap (default: $XMX)
  --erase-cache             Pass --eraseCache to vanilla server
  --recreate-region-files   Pass --recreateRegionFiles to vanilla server
  --verify-determinism      Run twice on fresh copies and compare with scripts/verify_diff.py
  --port PORT               Server port (default: $PORT)
  --timeout SEC             Timeout per run in seconds (default: $TIMEOUT_SEC)
  -h, --help                Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --name) NAME="$2"; shift 2 ;;
    --target-ver) TARGET_VER="$2"; shift 2 ;;
    --java) JAVA_BIN="$2"; shift 2 ;;
    --xmx) XMX="$2"; shift 2 ;;
    --erase-cache) ERASE_CACHE=1; shift ;;
    --recreate-region-files) RECREATE_REGION_FILES=1; shift ;;
    --verify-determinism) VERIFY_DETERMINISM=1; shift ;;
    --port) PORT="$2"; shift 2 ;;
    --timeout) TIMEOUT_SEC="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    *)
      if [[ -n "$SEED_DIR" ]]; then
        echo "ERROR: unexpected extra positional argument '$1'" >&2
        exit 2
      fi
      SEED_DIR="$1"
      shift
      ;;
  esac
done

if [[ -z "$SEED_DIR" || ! -d "$SEED_DIR" ]]; then
  echo "ERROR: seed world directory not found: '$SEED_DIR'" >&2
  usage >&2
  exit 2
fi

JAR_PATH="$MC_DIR/$TARGET_VER/server.jar"
BUNDLER_DIR="$MC_DIR/$TARGET_VER/bundler-cache"
if [[ ! -f "$JAR_PATH" ]]; then
  echo "ERROR: missing target server jar: $JAR_PATH" >&2
  exit 1
fi
mkdir -p "$OUT_ROOT" "$BUNDLER_DIR"

if [[ -z "$NAME" ]]; then
  NAME="$(basename "$SEED_DIR")"
  if [[ "$ERASE_CACHE" == "1" ]]; then NAME="${NAME}-eraseCache"; fi
  if [[ "$RECREATE_REGION_FILES" == "1" ]]; then NAME="${NAME}-recreate"; fi
fi

run_one() {
  local run_name="$1"
  local run_port="$2"
  local run_dir="$OUT_ROOT/$run_name"
  local log_path="$OUT_ROOT/${run_name}.log"
  local meta_path="$OUT_ROOT/${run_name}.meta.json"

  rm -rf "$run_dir"
  mkdir -p "$run_dir"
  cp -a "$SEED_DIR" "$run_dir/world"
  printf "eula=true\n" > "$run_dir/eula.txt"
  cat > "$run_dir/server.properties" <<EOF
online-mode=false
level-name=world
server-ip=127.0.0.1
server-port=$run_port
spawn-protection=0
max-tick-time=-1
enable-rcon=false
enable-query=false
EOF

  echo "[$run_name] running vanilla $TARGET_VER --forceUpgrade (eraseCache=$ERASE_CACHE, recreateRegionFiles=$RECREATE_REGION_FILES)..."

  python3 - "$JAVA_BIN" "$XMX" "$BUNDLER_DIR" "$JAR_PATH" "$run_dir" "$TARGET_VER" "$ERASE_CACHE" "$RECREATE_REGION_FILES" "$run_port" "$TIMEOUT_SEC" "$log_path" "$meta_path" "$SEED_DIR" <<'PYEOF'
import json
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
    run_dir_s,
    target_ver,
    erase_s,
    recreate_s,
    port_s,
    timeout_s,
    log_path_s,
    meta_path_s,
    seed_dir_s,
) = sys.argv[1:]

run_dir = Path(run_dir_s)
world_dir = run_dir / "world"
log_path = Path(log_path_s)
meta_path = Path(meta_path_s)
erase_cache = erase_s == "1"
recreate = recreate_s == "1"
timeout = float(timeout_s)

cmd = [
    java_bin,
    f"-Xmx{xmx}",
    f"-DbundlerRepoDir={bundler_dir}",
    "-jar",
    jar_path,
    "--nogui",
    "--universe",
    str(run_dir),
    "--world",
    "world",
    "--port",
    port_s,
    "--forceUpgrade",
]
if erase_cache:
    cmd.append("--eraseCache")
if recreate:
    cmd.append("--recreateRegionFiles")

t_start = time.monotonic()
t_upgrade_start = None
t_upgrade_end = None
t_ready = None
ready_ev = threading.Event()
upgrade_lines: list[str] = []
log_lines: list[str] = []

log_f = log_path.open("w", encoding="utf-8", errors="replace")
proc = subprocess.Popen(
    cmd,
    cwd=str(run_dir),
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    stderr=subprocess.STDOUT,
    text=True,
    bufsize=1,
)

def reader():
    global t_upgrade_start, t_upgrade_end, t_ready
    assert proc.stdout is not None
    for line in proc.stdout:
        now = time.monotonic()
        log_f.write(line)
        log_f.flush()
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

th = threading.Thread(target=reader, daemon=True)
th.start()

# Wait until either server reaches Done (and then send stop) or process exits cleanly on its own.
deadline = t_start + timeout
stopped_sent = False
while proc.poll() is None:
    if ready_ev.is_set() and not stopped_sent:
        assert proc.stdin is not None
        try:
            proc.stdin.write("stop\n")
            proc.stdin.flush()
        except BrokenPipeError:
            pass
        stopped_sent = True
    if time.monotonic() > deadline:
        proc.kill()
        proc.wait(timeout=10)
        th.join(timeout=5)
        log_f.close()
        print(f"ERROR: timeout after {timeout}s", file=sys.stderr)
        sys.exit(1)
    time.sleep(0.1)

proc.wait(timeout=10)
th.join(timeout=5)
t_end = time.monotonic()
log_f.close()

def count_chunks(wdir: Path) -> dict[str, int]:
    counts: dict[str, int] = {}
    for p in sorted(wdir.rglob("*.mca")):
        rel_dir = p.parent.relative_to(wdir).as_posix()
        data = p.read_bytes()
        if len(data) < 4096:
            counts.setdefault(rel_dir, 0)
            continue
        c = 0
        for i in range(1024):
            if struct.unpack_from(">I", data, i * 4)[0] != 0:
                c += 1
        counts[rel_dir] = counts.get(rel_dir, 0) + c
    return counts

final_counts = count_chunks(world_dir)
meta = {
    "seed_dir": seed_dir_s,
    "target_version": target_ver,
    "erase_cache": erase_cache,
    "recreate_region_files": recreate,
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
    sys.exit(proc.returncode)
PYEOF
}

run_one "$NAME" "$PORT"

if [[ "$VERIFY_DETERMINISM" == "1" ]]; then
  run_one "${NAME}-run2" "$((PORT + 1))"
  diff_json="$OUT_ROOT/${NAME}.determinism.json"
  echo "[$NAME] checking vanilla determinism via verify_diff.py..."
  python3 "$ROOT_DIR/scripts/verify_diff.py" \
    --json "$diff_json" \
    "$OUT_ROOT/$NAME/world" \
    "$OUT_ROOT/${NAME}-run2/world" || true
  echo "[$NAME] determinism json -> $diff_json"
fi
