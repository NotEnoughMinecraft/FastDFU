#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${FASTDFU_MC_DIR:-$ROOT_DIR/.local/mc}"
MANIFEST_URL="https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
MANIFEST_PATH="$OUT_DIR/version_manifest_v2.json"

if [[ $# -eq 0 ]]; then
  VERSIONS=("26.4.1" "1.21.11" "1.20.6" "1.20.4" "1.16.5" "1.12.2")
else
  VERSIONS=("$@")
fi

mkdir -p "$OUT_DIR"

if [[ ! -s "$MANIFEST_PATH" || "${REFRESH_MANIFEST:-0}" == "1" ]]; then
  echo "Fetching version manifest..."
  curl -fsSL "$MANIFEST_URL" -o "$MANIFEST_PATH"
fi

for ver in "${VERSIONS[@]}"; do
  ver_dir="$OUT_DIR/$ver"
  jar_path="$ver_dir/server.jar"
  meta_path="$ver_dir/version.json"
  mkdir -p "$ver_dir"

  ver_url="$(jq -r --arg id "$ver" '.versions[] | select(.id == $id) | .url' "$MANIFEST_PATH")"
  if [[ -z "$ver_url" || "$ver_url" == "null" ]]; then
    echo "ERROR: version '$ver' not found in manifest" >&2
    exit 1
  fi

  if [[ ! -s "$meta_path" ]]; then
    curl -fsSL "$ver_url" -o "$meta_path"
  fi

  srv_url="$(jq -r '.downloads.server.url' "$meta_path")"
  srv_sha1="$(jq -r '.downloads.server.sha1' "$meta_path")"

  if [[ -s "$jar_path" ]]; then
    cur_sha1="$(sha1sum "$jar_path" | awk '{print $1}')"
    if [[ "$cur_sha1" == "$srv_sha1" ]]; then
      echo "[$ver] already cached and verified ($jar_path)"
      continue
    fi
  fi

  echo "[$ver] downloading server.jar..."
  curl -fsSL "$srv_url" -o "$jar_path.tmp"
  got_sha1="$(sha1sum "$jar_path.tmp" | awk '{print $1}')"
  if [[ "$got_sha1" != "$srv_sha1" ]]; then
    rm -f "$jar_path.tmp"
    echo "ERROR: SHA1 mismatch for $ver (expected $srv_sha1, got $got_sha1)" >&2
    exit 1
  fi
  mv "$jar_path.tmp" "$jar_path"
  echo "[$ver] downloaded and verified ($jar_path)"
done
