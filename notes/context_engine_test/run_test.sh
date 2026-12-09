#!/usr/bin/env bash
# Context engine oracle test — Kotlin vs asal Python (agent/context_engine.py,
# plugins/context_engine/__init__.py, agent/context_compressor.py ka threshold).
#   bash run_test.sh
# Kotlin: agent/ContextEngine.kt + ContextEngineRegistry.kt +
# CompressorContextEngine.kt + providers/OpenAiClient.kt (ChatMessageDto) +
# harness stubs (EgressRedaction identity + MicroCompaction elide verbatim)
# + Main.kt ko kotlinc 2.0.20 se compile karke chalata hai. Python: asal
# ContextEngine / sanitize / threshold / REAL discovery (fake dir tree) ko
# stubs par chalata hai (oracle.py). Dono ke `CASE|...` outputs ka
# structural JSON compare hota hai.
# NOTE: VM locale POSIX/ASCII — compile + run par UTF-8 flags zaroori hain.
set -e
set -o pipefail
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
SERPLUGIN=$A/kotlin-serialization-compiler-plugin-2.0.20.jar
OKHTTP=$A/okhttp-4.12.0.jar:$A/okio-jvm-3.6.0.jar:$A/annotations-13.0.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt kotlin-cases.txt oracle-cases.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$OKHTTP" \
  -d out \
  "$SRC/agent/ContextEngine.kt" \
  "$SRC/agent/ContextEngineRegistry.kt" \
  "$SRC/agent/CompressorContextEngine.kt" \
  "$SRC/providers/OpenAiClient.kt" \
  stubs_EgressRedaction.kt \
  stubs_MicroCompaction.kt \
  Main.kt
python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }
grep "^CASE|" oracle_out.txt > oracle-cases.txt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$OKHTTP" \
  contextEngineTest.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
if grep -q "^kt_.*|FAIL" kotlin_out.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_out.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_out.txt) PASS"
python3 compare.py oracle-cases.txt kotlin-cases.txt
