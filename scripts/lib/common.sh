#!/usr/bin/env bash
# Shared helper functions for FastDFU shell scripts (sourced, not executed directly).

find_java() {
  local major="$1"
  local candidate="/usr/lib/jvm/java-${major}-openjdk-amd64/bin/java"
  if [[ -x "$candidate" ]]; then
    echo "$candidate"
  else
    command -v java
  fi
}

find_java_tool() {
  local major="$1"
  local tool="$2"
  local candidate="/usr/lib/jvm/java-${major}-openjdk-amd64/bin/${tool}"
  if [[ -x "$candidate" ]]; then
    echo "$candidate"
  else
    command -v "$tool"
  fi
}

build_mc_cp() {
  local mc_unpacked="$1"
  local server_jar="${mc_unpacked}/META-INF/versions/26.4.1/server-26.4.1.jar"
  local libs_dir="${mc_unpacked}/META-INF/libraries"
  if [[ ! -f "$server_jar" ]]; then
    echo "ERROR: Missing unpacked server jar: $server_jar" >&2
    return 1
  fi
  if [[ ! -d "$libs_dir" ]]; then
    echo "ERROR: Missing unpacked libraries directory: $libs_dir" >&2
    return 1
  fi
  local cp="$server_jar"
  local jar_path
  while IFS= read -r -d '' jar_path; do
    cp="${cp}:${jar_path}"
  done < <(find "$libs_dir" -type f -name '*.jar' -print0 | sort -z)
  if [[ "$cp" == "$server_jar" ]]; then
    echo "ERROR: No library jars found under $libs_dir" >&2
    return 1
  fi
  printf '%s' "$cp"
}
