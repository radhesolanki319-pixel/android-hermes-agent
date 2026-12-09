#!/usr/bin/env bash
# Yuanbao oracle test — Kotlin vs asal Python.
#
#   bash run_test.sh
#
# Kotlin: YuanbaoTools.kt + YuanbaoStickers.kt + YuanbaoMediaTags.kt +
# ToolJson.kt + ToolRegistry.kt + Toolsets.kt + agent/Middleware.kt
# (project-repo, ASAL files) + stubs + Main.kt ko ~/android-tools ke
# kotlinc 2.0.20 se compile karke chalata hai (serialization +
# coroutines jars). Python: asal `tools/yuanbao_tools.py` + asal
# `gateway/platforms/yuanbao_sticker.py` + asal
# `gateway/platforms/base.py` (extract/filter/validate) ko
# prompt_caching_test wali .venv se chalata hai (requests + psutil
# us venv me hain — remote-media fallback chain ke liye). Dono ke
# `CASE|...` outputs ka structural JSON compare hota hai (compare.py —
# key order se farak nahi). `kt_` lines Kotlin-only hain — Main.kt me
# check() hai.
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
SERPLUGIN=$A/kotlin-serialization-compiler-plugin-2.0.20.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  -d out "$SRC/tools/YuanbaoTools.kt" "$SRC/tools/YuanbaoStickers.kt" \
  "$SRC/tools/YuanbaoMediaTags.kt" \
  "$SRC/tools/ToolJson.kt" "$SRC/tools/ToolRegistry.kt" \
  "$SRC/tools/Toolsets.kt" "$SRC/tools/ApprovalGate.kt" \
  "$SRC/tools/GatewayApprovalWait.kt" "$SRC/tools/YoloMode.kt" \
  "$SRC/tools/SmartApproval.kt" "$SRC/tools/InterruptBus.kt" \
  "$SRC/tools/FileSandbox.kt" \
  "$SRC/agent/Middleware.kt" \
  stubs_provider_dtos.kt AndroidLogStub.kt Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  com.hermes.agent.tools.MainKt 2>&1 | tee kotlin_out.txt > /dev/null

VENV=../../../notes/prompt_caching_test/.venv
# stderr alag (Python ke "Skipping MEDIA ..." warnings CASE lines ke
# beech me na ghusein — pipe par stdout buffered hota hai).
$VENV/bin/python oracle.py > oracle_out.txt 2> oracle_err.txt

# kt_* lines Kotlin-only hain — unhe hatakar sirf CASE lines milao.
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
grep "^CASE|" oracle_out.txt > oracle-cases.txt
python3 compare.py oracle-cases.txt kotlin-cases.txt
echo "--- Kotlin-only (kt_ lines, check() se verified) ---"
grep "^kt_" kotlin_out.txt
