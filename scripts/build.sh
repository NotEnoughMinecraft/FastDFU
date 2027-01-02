#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if command -v python3 >/dev/null 2>&1; then
  exec python3 "${ROOT}/scripts/build.py" "$@"
elif command -v python >/dev/null 2>&1; then
  exec python "${ROOT}/scripts/build.py" "$@"
else
  echo "ERROR: Python 3 is required to run scripts/build.py" >&2
  exit 1
fi
