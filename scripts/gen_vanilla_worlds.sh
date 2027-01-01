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

source "${ROOT_DIR}/scripts/lib/common.sh"

pick_java() {
  local ver="$1"
  local meta="$MC_DIR/$ver/version.json"
  local maj=21
  if [[ -f "$meta" ]]; then
    maj="$(jq -r '.javaVersion.majorVersion // 21' "$meta")"
  fi
  if [[ "$maj" -ge 25 ]]; then
    find_java 25
  else
    find_java 21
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

  python3 "$ROOT_DIR/scripts/mc_server_util.py" gen-world \
    --java-bin "$java_bin" \
    --xmx "$XMX" \
    --bundler-dir "$bundler_dir" \
    --jar-path "$jar_path" \
    --work-dir "$work_dir" \
    --version "$ver" \
    --profile "$PROFILE" \
    --supports-forceload "$supports_fl" \
    --only-overworld "$ONLY_OVERWORLD" \
    --timeout "$TIMEOUT_SEC" \
    --log-out "$log_out" \
    --meta-out "$meta_out" \
    --seed "$SEED" \
    --level-type "$lt"

  if [[ ! -d "$work_dir/world" ]]; then
    echo "ERROR: $work_dir/world was not created" >&2
    exit 1
  fi
  mv "$work_dir/world" "$dest_dir"
  rm -rf "$work_dir"
  echo "[$label] saved -> $dest_dir (meta: $meta_out)"
done
