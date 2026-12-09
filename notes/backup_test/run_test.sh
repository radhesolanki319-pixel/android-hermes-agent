#!/usr/bin/env bash
# Backup/restore oracle test — Kotlin vs asal Python.
#
#   bash run_test.sh
#
# Kotlin: tools/BackupRestore.kt (project-repo, ASAL file) + Main.kt ko
# ~/android-tools ke kotlinc 2.0.20 se compile karke chalata hai
# (serialization jars). Python: asal `hermes_cli/backup.py`,
# `backup_restore.py`, `archive_safe.py`, `home_data_layout.py` ko
# stubbed modules par chalata hai (oracle.py). Dono ke `CASE|...`
# outputs ka structural JSON compare hota hai (compare.py — key order se
# farak nahi). `kt_` lines Kotlin-only hain — Main.kt me check() hai.
#
# Zip round-trip ke liye Kotlin do baar chalta hai: pehli baar `kotlin.zip`
# likhta hai, phir oracle.py use padh kar `oracle.zip` likhta hai, phir
# Kotlin `readzip=oracle.zip` se use padhta hai.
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

rm -rf out kotlin_out.txt kotlin.zip oracle.zip
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  -d out \
  "$SRC/tools/BackupRestore.kt" \
  Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  backupTest.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
if grep -q "^kt_.*|FAIL" kotlin_out.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_out.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_out.txt) PASS"

python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }
grep "^CASE|" oracle_out.txt > oracle-cases.txt

# Doosra Kotlin run: oracle.zip padho, CASEs jodo.
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER" \
  backupTest.MainKt "readzip=oracle.zip" 2>&1 | tee kotlin_out2.txt > /dev/null
grep "^CASE|" kotlin_out2.txt >> kotlin-cases.txt

python3 compare.py oracle-cases.txt kotlin-cases.txt
