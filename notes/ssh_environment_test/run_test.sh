#!/usr/bin/env bash
# SSH environment oracle test — Kotlin vs asal Python (tools/environments/*).
#   bash run_test.sh
# Kotlin: tools/environments/*.kt + Main.kt ko kotlinc 2.0.20 se compile karke
# chalata hai (serialization jars ke saath; OkHttp nahi chahiye). Python: asal
# ssh.py / base.py / base_output.py / base_session_env.py / base_wait.py /
# remote_common.py / local_env_policy.py / file_sync.py / streams.py /
# path_utils.py / terminal_tool_sudo.py / terminal_tool_macos_open.py /
# tool_output_truncate.py ko stubs par chalata hai (oracle.py). Dono ke
# `CASE|...` outputs ka structural JSON compare hota hai.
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
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt kotlin-cases.txt oracle-cases.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  -d out \
  "$SRC/tools/environments/"*.kt \
  Main.kt
python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }
grep "^CASE|" oracle_out.txt > oracle-cases.txt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  com.hermes.agent.tools.environments.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
if grep -q "^kt_.*|FAIL" kotlin_out.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_out.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_out.txt) PASS"
python3 compare.py oracle-cases.txt kotlin-cases.txt
