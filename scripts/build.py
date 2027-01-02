#!/usr/bin/env python3
"""Cross-platform wrapper invoking the Gradle Wrapper (gradlew / gradlew.bat)."""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from pathlib import Path


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description=(
            "Invokes the Gradle wrapper to build FastDFU (build/fastdfu.jar and "
            "build/fastdfu-standalone.jar)."
        )
    )
    parser.add_argument("--clean", action="store_true", help="Run Gradle clean before building")
    parser.add_argument(
        "--test",
        action="store_true",
        help="Run all 4 standalone Java test suites (Gradle 'build' task)",
    )
    parser.add_argument("--aot", action="store_true", help="Build Java 25 AOT cache (build/fastdfu.aot)")
    parser.add_argument(
        "--fetch",
        action="store_true",
        help="Explicitly allow downloading MC 26.4.1 server.jar if missing (default unless --offline)",
    )
    parser.add_argument(
        "--no-standalone",
        action="store_true",
        help="Skip packaging build/fastdfu-standalone.jar",
    )
    parser.add_argument(
        "--mc-dir",
        type=Path,
        default=None,
        help="Override Minecraft local cache root (-PmcDir=...)",
    )
    parser.add_argument(
        "--mc-unpacked",
        type=Path,
        default=None,
        help="Override unpacked MC 26.4.1 directory (-PmcUnpacked=...)",
    )
    parser.add_argument(
        "--java-home",
        type=Path,
        default=None,
        help="Override JDK 25 home directory",
    )
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    root = Path(__file__).resolve().parent.parent

    if os.name == "nt":
        cmd = [str(root / "gradlew.bat")]
    else:
        gradlew = root / "gradlew"
        cmd = [str(gradlew)] if os.access(gradlew, os.X_OK) else ["bash", str(gradlew)]

    tasks: list[str] = []
    if args.clean:
        tasks.append("clean")
    tasks.append("build" if args.test else "assemble")
    if args.aot:
        tasks.append("aotCache")

    gradle_args: list[str] = list(tasks)
    if args.fetch:
        gradle_args.append("-PfetchVanilla=true")
    if args.no_standalone:
        gradle_args.append("-PnoStandalone=true")
    if args.mc_dir is not None:
        gradle_args.append(f"-PmcDir={args.mc_dir.resolve()}")
    if args.mc_unpacked is not None:
        gradle_args.append(f"-PmcUnpacked={args.mc_unpacked.resolve()}")

    env = dict(os.environ)
    if args.java_home is not None:
        java_home = args.java_home.resolve()
        env["JAVA_HOME"] = str(java_home)
        gradle_args.append(f"-Porg.gradle.java.installations.paths={java_home}")

    proc = subprocess.run(cmd + gradle_args, cwd=root, env=env, check=False)
    sys.exit(proc.returncode)


if __name__ == "__main__":
    main()
