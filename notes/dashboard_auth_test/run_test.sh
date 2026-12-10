#!/usr/bin/env bash
# Dashboard auth oracle test — Kotlin vs asal Python.
#
#   bash run_test.sh
#
# Kotlin: DashboardAuth.kt (project-repo, ASAL file) + Main.kt ko
# ~/android-tools ke kotlinc 2.0.20 se compile karke chalata hai
# (serialization jars). Python: asal `plugins/dashboard_auth/` ko
# PyJWT + cryptography wali venv se chalata hai (oracle.py — /tmp/da-venv,
# na ho toh banata hai). Dono ke `CASE|...` outputs ka structural JSON
# compare hota hai (compare.py — key order se farak nahi).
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
SRC=../../app-src/app/src/main/java/com/hermes/agent

VENV=/tmp/da-venv
if ! "$VENV/bin/python" -c "import jwt, cryptography" 2>/dev/null; then
  python3 -m venv "$VENV"
  "$VENV/bin/pip" install -q pyjwt cryptography
fi

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  -d out "$SRC/plugins/DashboardAuth.kt" Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  dashboardAuthTest.MainKt 2>&1 | tee kotlin_out.txt > /dev/null

"$VENV/bin/python" oracle.py > oracle_out.txt 2> oracle_err.txt

grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
grep "^CASE|" oracle_out.txt > oracle-cases.txt
python3 compare.py oracle-cases.txt kotlin-cases.txt
