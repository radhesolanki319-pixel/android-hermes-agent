#!/usr/bin/env bash
# x_search oracle test — Kotlin vs asal Python (`tools/x_search_tool.py`).
#
#   bash run_test.sh
#
# Kotlin: XSearchTool.kt + ToolJson.kt + Toolsets.kt (project-repo, ASAL
# files) + stubs + Main.kt ko ~/android-tools ke kotlinc 2.0.20 se
# compile karke chalata hai (serialization + coroutines + okhttp jars).
# Python: asal `tools/x_search_tool.py` ko system python3 se chalata
# hai (requests maujud hai). Dono ke `CASE|...` outputs ka diff khaali
# hona chahiye. `kt_*` lines Kotlin-only hain — Main.kt me check() hai.
#
# NOTE: VM ka locale POSIX/ASCII hai — JVM stdout ASCII me em-dash ko
# "?" bana deta hai. Isliye compile aur run dono par
# -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
# zaroori hai.
set -e
cd "$(dirname "$0")"
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
SERPLUGIN=$A/kotlin-serialization-compiler-plugin-2.0.20.jar
HTTP=$A/okhttp-4.12.0.jar:$A/okio-jvm-3.6.0.jar:$A/annotations-13.0.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$HTTP" \
  -d out "$SRC/tools/XSearchTool.kt" "$SRC/tools/ToolJson.kt" \
  "$SRC/tools/Toolsets.kt" stubs_providers.kt stubs_tools.kt Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$HTTP" \
  com.hermes.agent.tools.MainKt > kotlin_out.txt 2> kotlin_err.txt || { cat kotlin_err.txt; exit 1; }

python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }

# kt_* lines Kotlin-only hain — unhe hatakar sirf CASE lines milao.
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
grep "^CASE|" oracle_out.txt > oracle-cases.txt
if diff -u oracle-cases.txt kotlin-cases.txt; then
  echo "ORACLE MATCH — $(grep -c '^CASE|' kotlin-cases.txt) cases barabar"
else
  echo "ORACLE MISMATCH — upar dekho"
  exit 1
fi
echo "--- Kotlin-only (kt_ lines, check() se verified) ---"
grep "^kt_" kotlin_out.txt
