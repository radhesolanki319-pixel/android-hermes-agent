#!/usr/bin/env bash
# Kanban notify oracle test — KanbanNotify.kt ko asal Python
# (hermes_cli/kanban_db_notify.py) se milata hai.
#
#   bash run_test.sh
#
# Dono taraf ek jaise scenarios: frozen time (T=1780000000) + fresh
# in-memory DB (Python: asal sqlite3; Kotlin: FakeDb seam). Count wale
# cases me asal files (Python) / FakeOpener (Kotlin). CASE lines ka diff
# khaali hona chahiye.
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
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar" \
  -d out \
  "$SRC/plugins/kanban/KanbanJson.kt" \
  "$SRC/plugins/kanban/KanbanWorkflow.kt" \
  "$SRC/plugins/kanban/KanbanTasks.kt" \
  "$SRC/plugins/kanban/KanbanDb.kt" \
  "$SRC/plugins/kanban/KanbanGraph.kt" \
  "$SRC/plugins/kanban/KanbanNotify.kt" \
  Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar" \
  kanbanNotifyTest.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
python3 oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }

grep -h "^CASE|" kotlin_out.txt > kotlin-cases.txt
grep -h "^CASE|" oracle_out.txt > oracle-cases.txt
if diff -u oracle-cases.txt kotlin-cases.txt > cases.diff; then
  echo "ORACLE MATCH: $(grep -c '^CASE|' kotlin-cases.txt)/$(grep -c '^CASE|' oracle-cases.txt) CASE"
else
  echo "ORACLE MISMATCH:"
  cat cases.diff
  exit 1
fi
