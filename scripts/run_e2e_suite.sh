#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MC_UNPACKED="${FASTDFU_MC_UNPACKED:-$ROOT_DIR/.local/mc/26.4.1/unpacked}"
SEED_ROOT="${FASTDFU_SEED_DIR:-$ROOT_DIR/.local/runs/seed-worlds}"
VANILLA_OUT="${FASTDFU_VANILLA_OUT_DIR:-$ROOT_DIR/.local/runs/vanilla-out}"
EDGE_ROOT="${FASTDFU_EDGE_DIR:-$ROOT_DIR/.local/runs/edge-cases}"
VANILLA_EDGE_OUT="${FASTDFU_VANILLA_EDGE_OUT_DIR:-$ROOT_DIR/.local/runs/vanilla-edge-out}"
OUT_ROOT="${FASTDFU_E2E_OUT_DIR:-$ROOT_DIR/.local/runs/e2e-suite}"
JAR_PATH="$ROOT_DIR/build/fastdfu.jar"
AOT_PATH="$ROOT_DIR/build/fastdfu.aot"
JAVA_BIN="${JAVA_BIN:-/usr/lib/jvm/java-25-openjdk-amd64/bin/java}"
THREADS=4
DEFLATE_LEVEL=4
FIXED_EPOCH_MS=1798790000000
USE_AOT=1
USE_AGENT=1
SKIP_EDGE=0
SKIP_SPECIAL=0
BOOT_CHECK=0

usage() {
  cat <<EOF
Usage: $0 [options]

Runs the full reproducible FastDFU E2E parity and benchmark matrix against
vanilla 26.4.1 --forceUpgrade --recreateRegionFiles reference outputs.

Options:
  --out DIR             Output root (default: $OUT_ROOT)
  --threads N           Worker threads (default: $THREADS)
  --deflate-level L     Deflate level -1|1..12 (default: $DEFLATE_LEVEL)
  --no-aot              Disable -XX:AOTCache even if build/fastdfu.aot exists
  --no-agent            Disable -javaagent:build/fastdfu.jar
  --skip-edge           Skip the 10 edge-case torture saves
  --skip-special        Skip determinism / eraseCache / lz4 special checks
  --boot-check          Boot upgraded seed worlds in vanilla 26.4.1 server
  -h, --help            Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out) OUT_ROOT="$2"; shift 2 ;;
    --threads) THREADS="$2"; shift 2 ;;
    --deflate-level) DEFLATE_LEVEL="$2"; shift 2 ;;
    --no-aot) USE_AOT=0; shift ;;
    --no-agent) USE_AGENT=0; shift ;;
    --skip-edge) SKIP_EDGE=1; shift ;;
    --skip-special) SKIP_SPECIAL=1; shift ;;
    --boot-check) BOOT_CHECK=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
  esac
done

if [[ ! -f "$JAR_PATH" ]]; then
  echo "ERROR: missing $JAR_PATH (run scripts/build.sh)" >&2
  exit 1
fi

SERVER_JAR="$MC_UNPACKED/META-INF/versions/26.4.1/server-26.4.1.jar"
LIB_CP="$(find "$MC_UNPACKED/META-INF/libraries" -name '*.jar' | sort | paste -sd: -)"
CP="${JAR_PATH}:${SERVER_JAR}:${LIB_CP}"

JVM_FLAGS=("--enable-native-access=ALL-UNNAMED" "-Dlog4j2.statusLoggerLevel=OFF")
if [[ "$USE_AGENT" -eq 1 ]]; then
  JVM_FLAGS+=("-javaagent:${JAR_PATH}")
fi
if [[ "$USE_AOT" -eq 1 && -f "$AOT_PATH" ]]; then
  JVM_FLAGS+=("-XX:AOTCache=${AOT_PATH}")
fi

rm -rf "$OUT_ROOT"
mkdir -p "$OUT_ROOT"

run_fastdfu() {
  local label="$1"
  local world_dir="$2"
  local out_dir="$3"
  shift 3
  local stats_json="$OUT_ROOT/${label}.stats.json"
  local log_file="$OUT_ROOT/${label}.log"

  echo "[$label] running FastDFU..."
  "$JAVA_BIN" "${JVM_FLAGS[@]}" -cp "$CP" \
    net.notenoughminecraft.fastdfu.cli.FastDfuMain \
    --world "$world_dir" \
    --out "$out_dir" \
    --threads "$THREADS" \
    --deflate-level "$DEFLATE_LEVEL" \
    --fixed-epoch-ms "$FIXED_EPOCH_MS" \
    --stats "$stats_json" \
    "$@" > "$log_file" 2>&1
  tail -n 6 "$log_file"
}

run_diff() {
  local label="$1"
  local ref_dir="$2"
  local cand_dir="$3"
  shift 3
  local diff_json="$OUT_ROOT/${label}.diff.json"
  python3 "$ROOT_DIR/scripts/verify_diff.py" \
    --max-diffs 20 --max-diffs-per-file 10 \
    --json "$diff_json" \
    "$@" \
    "$ref_dir" "$cand_dir" > "$OUT_ROOT/${label}.diff.txt" 2>&1 || true
}

# 1. Main seed worlds + 1.21.11-large
for w in 1.12.2 1.16.5 1.20.4 1.20.6 1.21.11 1.21.11-large 26.4.1; do
  if [[ ! -d "$SEED_ROOT/$w" ]]; then
    echo "WARN: skipping missing seed world $SEED_ROOT/$w"
    continue
  fi
  run_fastdfu "world-$w" "$SEED_ROOT/$w" "$OUT_ROOT/world-$w"
  if [[ -d "$VANILLA_OUT/${w}-recreate/world" ]]; then
    run_diff "world-$w" "$VANILLA_OUT/${w}-recreate/world" "$OUT_ROOT/world-$w"
  elif [[ "$w" == "26.4.1" ]]; then
    run_diff "world-$w" "$SEED_ROOT/$w" "$OUT_ROOT/world-$w" \
      --ignore-path session.lock --ignore-path level.dat_old --ignore-path level.dat
  fi
done

# 2. Special modes: determinism (--strict-all-meta), eraseCache, lz4 recreate
if [[ "$SKIP_SPECIAL" -eq 0 && -d "$SEED_ROOT/1.21.11" ]]; then
  run_fastdfu "det-1.21.11-a" "$SEED_ROOT/1.21.11" "$OUT_ROOT/det-1.21.11-a"
  run_fastdfu "det-1.21.11-b" "$SEED_ROOT/1.21.11" "$OUT_ROOT/det-1.21.11-b"
  run_diff "det-1.21.11" "$OUT_ROOT/det-1.21.11-a" "$OUT_ROOT/det-1.21.11-b" --strict-all-meta

  run_fastdfu "erase-1.21.11" "$SEED_ROOT/1.21.11" "$OUT_ROOT/erase-1.21.11" --eraseCache
  run_fastdfu "lz4-26.4.1" "$SEED_ROOT/26.4.1" "$OUT_ROOT/lz4-26.4.1" --recreateRegionFiles --compression lz4
  run_diff "lz4-26.4.1" "$SEED_ROOT/26.4.1" "$OUT_ROOT/lz4-26.4.1" \
    --ignore-path session.lock --ignore-path level.dat_old --ignore-path level.dat
fi

# 3. Edge-case torture saves
if [[ "$SKIP_EDGE" -eq 0 && -d "$EDGE_ROOT" ]]; then
  for name in codecs external-mcc mixed-dv poi-edge sparse-corrupt nbt-edge filefixer-torture filefixer-player-uuid erase-cache custom-dim; do
    if [[ ! -d "$EDGE_ROOT/$name" ]]; then
      echo "WARN: skipping missing edge case $name"
      continue
    fi
    extra=()
    if [[ "$name" == "erase-cache" ]]; then extra+=(--eraseCache); fi
    run_fastdfu "edge-$name" "$EDGE_ROOT/$name" "$OUT_ROOT/edge-$name" "${extra[@]}"
    if [[ -d "$VANILLA_EDGE_OUT/$name/world" ]]; then
      run_diff "edge-$name" "$VANILLA_EDGE_OUT/$name/world" "$OUT_ROOT/edge-$name"
    fi
  done
fi

# 4. Optional real vanilla 26.4.1 server boot checks
if [[ "$BOOT_CHECK" -eq 1 ]]; then
  port=25840
  for w in 1.12.2 1.16.5 1.20.4 1.20.6 1.21.11 1.21.11-large; do
    [[ -d "$OUT_ROOT/world-$w" ]] || continue
    bdir="$OUT_ROOT/boot-$w"
    mkdir -p "$bdir"
    rm -rf "$bdir/world"
    cp -a "$OUT_ROOT/world-$w" "$bdir/world"
    printf "eula=true\n" > "$bdir/eula.txt"
    cat > "$bdir/server.properties" <<EOF
online-mode=false
level-name=world
server-ip=127.0.0.1
server-port=$port
spawn-protection=0
max-tick-time=-1
enable-rcon=false
enable-query=false
EOF
    port=$((port + 1))
    echo "[boot-$w] booting upgraded world in vanilla 26.4.1..."
    python3 - "$ROOT_DIR/.local/mc/26.4.1/bundler-cache" "$ROOT_DIR/.local/mc/26.4.1/server.jar" "$bdir" "$w" "$JAVA_BIN" <<'PYEOF'
import json
from pathlib import Path
import subprocess, sys, threading

bundler, jar, bdir_s, label, java_bin = sys.argv[1:]
bdir = Path(bdir_s)
ready = threading.Event()
lines = []
with (bdir / "boot.log").open("w", encoding="utf-8", errors="replace") as lf:
    proc = subprocess.Popen(
        [java_bin, "-Xmx3G", f"-DbundlerRepoDir={bundler}", "-jar", jar, "--nogui", "--universe", str(bdir), "--world", "world"],
        cwd=str(bdir),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    def reader():
        assert proc.stdout is not None
        for ln in proc.stdout:
            lf.write(ln)
            lf.flush()
            lines.append(ln)
            if "Done (" in ln and ")! For help" in ln:
                ready.set()
    th = threading.Thread(target=reader, daemon=True)
    th.start()
    ok = ready.wait(timeout=120)
    if ok and proc.stdin is not None:
        try:
            proc.stdin.write("stop\n")
            proc.stdin.flush()
        except BrokenPipeError:
            pass
    try:
        proc.wait(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=10)
    th.join(timeout=5)
bad = [l.strip() for l in lines if any(k in l for k in ("ERROR", "Exception", "Corrupt", "Failed", "FATAL")) and "native-access" not in l and "Unsafe" not in l]
res = {"world": label, "ok": ok, "rc": proc.returncode, "bad_lines": len(bad), "sample_bad": bad[:5]}
(bdir / "boot.json").write_text(json.dumps(res, indent=2) + "\n", encoding="utf-8")
print(f"  boot-{label}: ok={ok} rc={proc.returncode} bad_lines={len(bad)}")
PYEOF
  done
fi

# 5. Summary report
python3 - "$OUT_ROOT" "$VANILLA_OUT" <<'PYEOF'
import json
from pathlib import Path
import sys

out_root = Path(sys.argv[1])
van_out = Path(sys.argv[2])

summary = {"runs": [], "boots": []}
print("\n================ E2E SUITE SUMMARY ================")
for sp in sorted(out_root.glob("*.stats.json")):
    label = sp.name[: -len(".stats.json")]
    st = json.loads(sp.read_text())
    dp = out_root / f"{label}.diff.json"
    diff = json.loads(dp.read_text()) if dp.exists() else None
    row = {"label": label, "stats": st, "diff_chunks": diff["chunks"] if diff else None}
    if diff:
        row["diff_meta"] = {k: v for k, v in diff["metadata_diffs"].items() if k != "samples"}
    if label.startswith("world-"):
        w = label[len("world-"):]
        mp = van_out / f"{w}-recreate.meta.json"
        if mp.exists():
            vm = json.loads(mp.read_text())
            row["vanilla_total_ms"] = vm["total_wall_ms"]
            row["vanilla_upgrade_ms"] = vm["upgrade_phase_ms"]
    summary["runs"].append(row)

    tim = st.get("timingMs") or {}
    total_ms = tim.get("total")
    pipe_ms = tim.get("pipeline")
    ch = diff["chunks"] if diff else {}
    ch_str = f"{ch.get('semantic_match','?')}/{ch.get('compared','?')} mism={ch.get('mismatched','?')}" if diff else "-"
    van_str = ""
    if "vanilla_total_ms" in row and total_ms:
        sp_tot = row["vanilla_total_ms"] / total_ms
        sp_pipe = (row["vanilla_upgrade_ms"] / pipe_ms) if pipe_ms else 0.0
        van_str = f" | vs vanilla: {sp_tot:.1f}x tot / {sp_pipe:.1f}x pipe"
    rss_b = st.get("peakRssBytes")
    rss_str = f"{rss_b / 1048576.0:.1f}" if rss_b else "?"
    tot_s = f"{total_ms:.1f}" if total_ms is not None else "?"
    pipe_s = f"{pipe_ms:.1f}" if pipe_ms is not None else "?"
    print(f"  {label:28s} total={tot_s:>8s}ms pipe={pipe_s:>8s}ms rss={rss_str:>6s}MiB chunks={ch_str}{van_str}")

for bp in sorted(out_root.glob("boot-*/boot.json")):
    b = json.loads(bp.read_text())
    summary["boots"].append(b)
    print(f"  boot-{b['world']:23s} ok={b['ok']} rc={b['rc']} bad_lines={b['bad_lines']}")

(out_root / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
print(f"Summary written -> {out_root / 'summary.json'}")
PYEOF
