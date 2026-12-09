#!/usr/bin/env bash
# Image-gen providers oracle test — Kotlin vs asal Python.
#
#   bash run_test.sh
#
# Kotlin: project-repo ke 7 image-gen plugin files (ImageGenContract,
# ImageGenProviders, ImageGenKrea, ImageGenOpenRouter, FalImageCatalog,
# FalImageGen, ImageGenAndroidBindings — BINDINGS FILE ME `android.*`
# IMPORT HAI, ISLIYE WOH COMPILE NAHI HOGA; test me sirf pehle 6 files)
# + Main.kt ko ~/android-tools ke kotlinc 2.0.20 se compile karke chalata
# hai (serialization + coroutines + okhttp jars). Python: asal
# `plugins/image_gen/*` + `tools/image_generation_tool.py` +
# `tools/image_generation_catalog.py` ko prompt_caching_test wali .venv
# se chalata hai. Dono ke `CASE|...` outputs ka structural JSON compare
# hota hai (compare.py — key order se farak nahi). `kt_` lines
# Kotlin-only hain — Main.kt me check() hai (provider flows, registry).
#
# NOTE: VM ka locale POSIX/ASCII hai — JVM stdout ASCII me em-dash ko
# "?" bana deta hai. Isliye compile aur run dono par
# -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
# zaroori hai.
set -e
set -o pipefail
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
OKH=$A/okhttp-4.12.0.jar:$A/okio-3.6.0.jar:$A/okio-jvm-3.6.0.jar
SERPLUGIN=$A/kotlin-serialization-compiler-plugin-2.0.20.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$OKH" \
  -d out "$SRC/plugins/ImageGenContract.kt" "$SRC/plugins/ImageGenProviders.kt" \
  "$SRC/plugins/ImageGenKrea.kt" "$SRC/plugins/ImageGenOpenRouter.kt" \
  "$SRC/plugins/FalImageCatalog.kt" "$SRC/plugins/FalImageGen.kt" Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$OKH" \
  com.hermes.agent.plugins.MainKt 2>&1 | tee kotlin_out.txt > /dev/null

VENV=../../../notes/prompt_caching_test/.venv
$VENV/bin/python oracle.py > oracle_out.txt 2> oracle_err.txt

grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
grep "^CASE|" oracle_out.txt > oracle-cases.txt
python3 compare.py oracle-cases.txt kotlin-cases.txt
echo "--- Kotlin-only (kt_ lines, check() se verified) ---"
grep "^kt_" kotlin_out.txt
