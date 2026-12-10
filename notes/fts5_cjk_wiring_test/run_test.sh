#!/usr/bin/env bash
# FTS5 CJK wiring oracle test — Fts5CjkSync (live sync + backfill + search
# routing) ko asal SQLite DB par chalakar oracle.py se milata hai.
#
#   bash run_test.sh
#
# Kotlin: core/Fts5Cjk.kt + core/Fts5CjkSync.kt (project-repo, ASAL files) +
# Main.kt ko ~/android-tools ke kotlinc 2.0.20 se compile karke chalata hai
# (sqlite-jdbc 3.49.1.0 — asal SQLite + FTS5, JDBC par).
# Python: oracle.py (Python sqlite3 + transliterated tokenizer + sync
# niyam). Dono ke `CASE|...` outputs ka structural JSON compare hota hai
# (compare.py — key order se farak nahi). `kt_` lines Kotlin-only hain.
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
SQLITE=$A/sqlite-jdbc-3.49.1.0.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar" \
  -d out \
  "$SRC/core/Fts5Cjk.kt" \
  "$SRC/core/Fts5CjkSync.kt" \
  Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SQLITE" \
  fts5CjkWiringTest.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
if grep -q "^kt_.*|FAIL" kotlin_out.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_out.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_out.txt) PASS"

python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }
grep "^CASE|" oracle_out.txt > oracle-cases.txt
python3 compare.py oracle-cases.txt kotlin-cases.txt
