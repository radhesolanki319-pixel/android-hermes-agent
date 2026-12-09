#!/usr/bin/env bash
# Web providers oracle test — Kotlin vs asal Python (`plugins/web/`).
#
#   bash run_test.sh
#
# Kotlin: WebSearchProviders.kt + XSearchTool.kt (XAI_BASE_URL ke liye)
# + WebTools.kt (wiring — `providers.search` jaisi call yahi pakdi
# jati hai) + ToolJson.kt + Toolsets.kt (project-repo, ASAL files) +
# stubs + Main.kt ko ~/android-tools ke kotlinc 2.0.20 se compile karke
# chalata hai (serialization + coroutines + okhttp jars).
# Python: asal provider functions ko system python3 se chalata hai
# (httpx/hermes_yaml stub hain; koi network nahi chalta — clients aur
# HTTP helpers monkeypatch hain). Dono ke `CASE|...` outputs ka
# structural JSON compare hota hai (compare.py — key order se farak
# nahi). `kt_*` lines Kotlin-only hain — Main.kt me check() hai.
#
# NOTE: VM ka locale POSIX/ASCII hai — JVM stdout ASCII me em-dash ko
# "?" bana deta hai. Isliye compile aur run dono par
# -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
# zaroori hai.
set -e
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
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
  -d out "$SRC/tools/WebSearchProviders.kt" "$SRC/tools/XSearchTool.kt" \
  "$SRC/tools/WebTools.kt" "$SRC/tools/ToolJson.kt" "$SRC/tools/Toolsets.kt" \
  stubs_android.kt stubs_providers.kt stubs_tools.kt Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$HTTP" \
  com.hermes.agent.tools.MainKt > kotlin_out.txt 2> kotlin_err.txt || { cat kotlin_err.txt; exit 1; }

python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }

# kt_* lines Kotlin-only hain — unhe hatakar sirf CASE lines milao.
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
grep "^CASE|" oracle_out.txt > oracle-cases.txt
python3 compare.py oracle-cases.txt kotlin-cases.txt
echo "--- Kotlin-only (kt_ lines, check() se verified) ---"
grep "^kt_" kotlin_out.txt
