#!/usr/bin/env bash
# Checkpoint + blueprints self-test — Kotlin-only (koi Python oracle nahi:
# dono items ke asal Python hisso ka JVM-par chalana yaha possible nahi;
# yeh test implementation ki internal consistency + asal semantics
# (schedule resolve, safe-restore ledger niyam, dedup, dedup_key latch)
# jaanchta hai. CI (GitHub Actions, Kotlin 1.9.20) poora app compile
# karke aakhri jaanch karta hai.
#
#   bash run_test.sh
#
# Kotlin: CheckpointManager.kt + CronBlueprints.kt (asal files) +
# ToolJson.kt + Toolsets.kt + stubs (CronStore/ToolHandler) + Main.kt ko
# ~/android-tools ke kotlinc 2.0.20 se compile karke chalata hai.
set -e
cd "$(dirname "$0")"
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  -d out "$SRC/tools/CheckpointManager.kt" "$SRC/cron/CronBlueprints.kt" \
  "$SRC/tools/ToolJson.kt" "$SRC/tools/Toolsets.kt" \
  stubs_cron.kt stubs_tools.kt Main.kt > kotlin_out.txt 2>&1
"$J" -Dfile.encoding=UTF-8 -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" MainKt
