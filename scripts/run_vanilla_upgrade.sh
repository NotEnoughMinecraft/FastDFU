#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "${ROOT_DIR}/scripts/lib/common.sh"
MC_DIR="${FASTDFU_MC_DIR:-$ROOT_DIR/.local/mc}"
OUT_ROOT="${FASTDFU_VANILLA_OUT_DIR:-$ROOT_DIR/.local/runs/vanilla-out}"
TARGET_VER="26.4.1"
JAVA_BIN="$(find_java 25)"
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

  python3 "$ROOT_DIR/scripts/mc_server_util.py" upgrade \
    --java-bin "$JAVA_BIN" \
    --xmx "$XMX" \
    --bundler-dir "$BUNDLER_DIR" \
    --jar-path "$JAR_PATH" \
    --run-dir "$run_dir" \
    --target-ver "$TARGET_VER" \
    --erase-cache "$ERASE_CACHE" \
    --recreate-region-files "$RECREATE_REGION_FILES" \
    --port "$run_port" \
    --timeout "$TIMEOUT_SEC" \
    --log-path "$log_path" \
    --meta-path "$meta_path" \
    --seed-dir "$SEED_DIR"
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
