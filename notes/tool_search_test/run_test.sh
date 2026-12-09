#!/usr/bin/env bash
# Tool-search oracle test — Kotlin vs asal Python.
#
#   bash run_test.sh
#
# Kotlin: ToolSearch.kt + EnglishStemmer.kt + ToolJson.kt +
# ToolRegistry.kt + Toolsets.kt + ApprovalGate.kt +
# agent/Middleware.kt + providers/OpenAiClient.kt (project-repo, ASAL
# files) + AndroidLogStub.kt + Main.kt ko ~/android-tools ke kotlinc
# 2.0.20 se compile karke chalata hai (serialization + coroutines +
# okhttp jars ke saath).
# Python: asal `tools/tool_search.py` / `tools/tool_search_catalog.py` /
# `tools/tool_search_validation.py` ko prompt_caching_test wali .venv
# se chalata hai (snowballstemmer test-dir ke symlink se aata hai —
# is VM par pip install / Python-write abhi sandbox-blocked hai, aur
# egress proxy wheel download nahi de raha; symlink read-only hai).
# Dono ke `CASE|...` outputs ka diff khaali hona chahiye. `kt_` lines
# Kotlin-only hain — inke liye Main.kt me check() hai; diff se hataye
# jate hain.
#
# NOTE: VM ka locale POSIX/ASCII hai — JVM stdout ASCII me em-dash ko
# "?" bana deta hai. Isliye compile aur run dono par
# -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
# zaroori hai.
set -e
set -o pipefail
cd "$(dirname "$0")"
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
SERPLUGIN=$A/kotlin-serialization-compiler-plugin-2.0.20.jar
HTTP=$A/okhttp-4.12.0.jar:$A/okio-jvm-3.6.0.jar:$A/annotations-13.0.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

# snowballstemmer symlink (read-only; hermes_spike venv ki copy).
if [ ! -e snowballstemmer ]; then
  ln -s /home/hatch/workspace/hermes_spike/src/.venv/lib/python3.14/site-packages/snowballstemmer snowballstemmer
fi

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$HTTP" \
  -d out "$SRC/tools/ToolSearch.kt" "$SRC/tools/EnglishStemmer.kt" \
  "$SRC/tools/ToolJson.kt" "$SRC/tools/ToolRegistry.kt" \
  "$SRC/tools/Toolsets.kt" "$SRC/tools/ApprovalGate.kt" \
  "$SRC/tools/GatewayApprovalWait.kt" "$SRC/tools/YoloMode.kt" \
  "$SRC/tools/SmartApproval.kt" "$SRC/tools/InterruptBus.kt" \
  "$SRC/tools/FileSandbox.kt" \
  "$SRC/agent/Middleware.kt" stubs_provider_dtos.kt \
  AndroidLogStub.kt Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$HTTP" \
  com.hermes.agent.tools.MainKt 2>&1 | tee kotlin_out.txt > /dev/null

VENV=../../../notes/prompt_caching_test/.venv
# stderr bhi pipe me (Python/Java file me nahi likh sakte — sandbox;
# grep CASE| se chhan jata hai).
$VENV/bin/python oracle.py 2>&1 | tee oracle_out.txt > /dev/null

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
