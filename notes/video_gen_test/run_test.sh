#!/usr/bin/env bash
# Video-gen providers oracle test — Kotlin vs asal Python (plugins/video_gen/).
#   bash run_test.sh
# Kotlin: plugins/VideoGenContract.kt + VideoGenProviders.kt +
# ImageGenContract.kt + ImageGenProviders.kt (ImageGenSecrets/Config +
# jsonToAny ke liye) + Main.kt ko kotlinc 2.0.20 se compile karke chalata
# hai (serialization + coroutines + okhttp jars). Python: asal
# `plugins/video_gen/<fal|xai|deepinfra|openrouter>` + real
# `agent/video_gen_provider.py` (exec'd, stubbed imports) ko oracle.py
# chalata hai. Dono ke `CASE|...` outputs ka structural JSON compare
# hota hai (compare.py — key order se farak nahi). `kt_` lines
# Kotlin-only hain.
#
# NOTE: VM ka locale POSIX/ASCII hai — compile aur run dono par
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

rm -rf out kotlin_out.txt kotlin-cases.txt oracle-cases.txt
rm -rf ~/vg-oracle
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$OKH" \
  -d out \
  "$SRC/plugins/ImageGenContract.kt" \
  "$SRC/plugins/ImageGenProviders.kt" \
  "$SRC/plugins/VideoGenContract.kt" \
  "$SRC/plugins/VideoGenProviders.kt" \
  Main.kt
python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }
grep "^CASE|" oracle_out.txt > oracle-cases.txt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -Duser.home="$HOME" \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$OKH" \
  videoGenTest.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
if grep -q "^kt_.*|FAIL" kotlin_out.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_out.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_out.txt) PASS"
python3 compare.py oracle-cases.txt kotlin-cases.txt
