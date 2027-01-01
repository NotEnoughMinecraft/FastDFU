#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MC_UNPACKED="${ROOT}/.local/mc/26.4.1/unpacked"
SERVER_JAR="${MC_UNPACKED}/META-INF/versions/26.4.1/server-26.4.1.jar"
LIBS_DIR="${MC_UNPACKED}/META-INF/libraries"

BUILD_DIR="${ROOT}/build"
CLASSES_DIR="${BUILD_DIR}/classes"
TEST_CLASSES_DIR="${BUILD_DIR}/test-classes"
JAR_OUT="${BUILD_DIR}/fastdfu.jar"
AOT_OUT="${BUILD_DIR}/fastdfu.aot"

RUN_TESTS=0
BUILD_AOT=0
CLEAN=0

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
  --test    Compile and run IoCodecTest and FastNbtTest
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

if [[ -x "/usr/lib/jvm/java-25-openjdk-amd64/bin/javac" ]]; then
  JAVAC="/usr/lib/jvm/java-25-openjdk-amd64/bin/javac"
  JAVA="/usr/lib/jvm/java-25-openjdk-amd64/bin/java"
  JAR_TOOL="/usr/lib/jvm/java-25-openjdk-amd64/bin/jar"
else
  JAVAC="$(command -v javac)"
  JAVA="$(command -v java)"
  JAR_TOOL="$(command -v jar)"
fi

if [[ ! -f "$SERVER_JAR" ]]; then
  echo "ERROR: Missing unpacked server jar: $SERVER_JAR" >&2
  echo "Run scripts/fetch-vanilla.sh first." >&2
  exit 1
fi
if [[ ! -d "$LIBS_DIR" ]]; then
  echo "ERROR: Missing unpacked libraries directory: $LIBS_DIR" >&2
  exit 1
fi

if [[ "$CLEAN" -eq 1 ]]; then
  rm -rf "$BUILD_DIR"
fi

mkdir -p "$CLASSES_DIR"

# Build classpath from server-26.4.1.jar and all unpacked library jars.
LIB_JARS=()
while IFS= read -r -d '' jar_path; do
  LIB_JARS+=("$jar_path")
done < <(find "$LIBS_DIR" -type f -name '*.jar' -print0 | sort -z)

if [[ "${#LIB_JARS[@]}" -eq 0 ]]; then
  echo "ERROR: No library jars found under $LIBS_DIR" >&2
  exit 1
fi

CP="$SERVER_JAR"
for jar_path in "${LIB_JARS[@]}"; do
  CP="${CP}:${jar_path}"
done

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
  echo "==> Running IoCodecTest"
  "$JAVA" --enable-native-access=ALL-UNNAMED -cp "$RUN_TEST_CP" net.notenoughminecraft.fastdfu.io.IoCodecTest

  echo "==> Running FastNbtTest"
  "$JAVA" --enable-native-access=ALL-UNNAMED -cp "$RUN_TEST_CP" net.notenoughminecraft.fastdfu.nbt.FastNbtTest

  echo "==> Running FastPath1_21_11Test"
  "$JAVA" --enable-native-access=ALL-UNNAMED -cp "$RUN_TEST_CP" net.notenoughminecraft.fastdfu.fastpath.FastPath1_21_11Test

  echo "==> Running FastPath1_20_6Test"
  "$JAVA" --enable-native-access=ALL-UNNAMED -cp "$RUN_TEST_CP" net.notenoughminecraft.fastdfu.fastpath.FastPath1_20_6Test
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
