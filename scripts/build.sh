#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MC_UNPACKED="${ROOT}/.local/mc/26.4.1/unpacked"

BUILD_DIR="${ROOT}/build"
CLASSES_DIR="${BUILD_DIR}/classes"
TEST_CLASSES_DIR="${BUILD_DIR}/test-classes"
JAR_OUT="${BUILD_DIR}/fastdfu.jar"
AOT_OUT="${BUILD_DIR}/fastdfu.aot"

RUN_TESTS=0
BUILD_AOT=0
CLEAN=0

source "${ROOT}/scripts/lib/common.sh"

for arg in "$@"; do
  case "$arg" in
    --test) RUN_TESTS=1 ;;
    --aot) BUILD_AOT=1 ;;
    --clean) CLEAN=1 ;;
    -h|--help)
      cat <<'EOF'
Usage: scripts/build.sh [--clean] [--test] [--aot]

Compiles FastDFU with OpenJDK 25 against unpacked MC 26.4.1 jars and produces
unsigned build/fastdfu.jar (gitignored).

Options:
  --clean   Remove build/ before compiling
  --test    Compile and run IoCodecTest, FastNbtTest, FastPath1_21_11Test, and FastPath1_20_6Test
  --aot     Produce Java 25 AOT cache at build/fastdfu.aot
EOF
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

JAVAC="$(find_java_tool 25 javac)"
JAVA="$(find_java_tool 25 java)"
JAR_TOOL="$(find_java_tool 25 jar)"

if [[ "$CLEAN" -eq 1 ]]; then
  rm -rf "$BUILD_DIR"
fi

mkdir -p "$CLASSES_DIR"

CP="$(build_mc_cp "$MC_UNPACKED")"

MAIN_SOURCES=()
while IFS= read -r -d '' src; do
  MAIN_SOURCES+=("$src")
done < <(find "${ROOT}/src/main/java" -type f -name '*.java' -print0 | sort -z)

if [[ "${#MAIN_SOURCES[@]}" -eq 0 ]]; then
  echo "ERROR: No main Java sources found under src/main/java" >&2
  exit 1
fi

echo "==> Compiling ${#MAIN_SOURCES[@]} main source files with $("$JAVAC" -version 2>&1)"
rm -rf "$CLASSES_DIR"
mkdir -p "$CLASSES_DIR"
"$JAVAC" \
  --release 25 \
  -encoding UTF-8 \
  -Xlint:deprecation \
  -cp "$CP" \
  -d "$CLASSES_DIR" \
  "${MAIN_SOURCES[@]}"

echo "==> Packaging unsigned ${JAR_OUT}"
MANIFEST_FILE="${BUILD_DIR}/MANIFEST.MF"
cat > "$MANIFEST_FILE" <<'EOF'
Manifest-Version: 1.0
Main-Class: net.notenoughminecraft.fastdfu.cli.FastDfuMain
Premain-Class: net.notenoughminecraft.fastdfu.dfu.DfuPatchAgent
Can-Redefine-Classes: false
Can-Retransform-Classes: false
EOF
"$JAR_TOOL" \
  --create \
  --file "$JAR_OUT" \
  --manifest "$MANIFEST_FILE" \
  -C "$CLASSES_DIR" .

if [[ "$RUN_TESTS" -eq 1 ]]; then
  TEST_SOURCES=()
  if [[ -d "${ROOT}/src/test/java" ]]; then
    while IFS= read -r -d '' src; do
      TEST_SOURCES+=("$src")
    done < <(find "${ROOT}/src/test/java" -type f -name '*.java' -print0 | sort -z)
  fi
  if [[ "${#TEST_SOURCES[@]}" -eq 0 ]]; then
    echo "ERROR: No test sources found under src/test/java" >&2
    exit 1
  fi

  TEST_CP="${JAR_OUT}:${CP}"
  echo "==> Compiling ${#TEST_SOURCES[@]} test source files"
  rm -rf "$TEST_CLASSES_DIR"
  mkdir -p "$TEST_CLASSES_DIR"
  "$JAVAC" \
    --release 25 \
    -encoding UTF-8 \
    -cp "$TEST_CP" \
    -d "$TEST_CLASSES_DIR" \
    "${TEST_SOURCES[@]}"

  RUN_TEST_CP="${TEST_CLASSES_DIR}:${TEST_CP}"
  TEST_CLASSES=(
    "net.notenoughminecraft.fastdfu.io.IoCodecTest"
    "net.notenoughminecraft.fastdfu.nbt.FastNbtTest"
    "net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11Test"
    "net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6Test"
  )
  for cls in "${TEST_CLASSES[@]}"; do
    echo "==> Running ${cls##*.}"
    "$JAVA" --enable-native-access=ALL-UNNAMED -cp "$RUN_TEST_CP" "$cls"
  done
fi

if [[ "$BUILD_AOT" -eq 1 ]]; then
  echo "==> Building Java 25 AOT cache: ${AOT_OUT}"
  rm -f "$AOT_OUT"
  "$JAVA" \
    --enable-native-access=ALL-UNNAMED \
    -javaagent:"$JAR_OUT" \
    -Dlog4j2.statusLoggerLevel=OFF \
    -XX:AOTCacheOutput="$AOT_OUT" \
    -cp "${JAR_OUT}:${CP}" \
    net.notenoughminecraft.fastdfu.cli.FastDfuMain \
    --aot-warmup
  ls -lh "$AOT_OUT"
fi

echo "==> Done: ${JAR_OUT}"
