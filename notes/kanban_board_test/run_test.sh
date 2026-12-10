#!/usr/bin/env bash
# Kanban board system oracle test — KanbanBoards/Workflow/Tasks/Db/Json.kt
# ko asal Python (hermes_cli/kanban_*.py) se milata hai.
#
#   bash run_test.sh
#
# Do alag temp roots (Kotlin apna, Python apna) — dono taraf ek jaise
# slugs (t-board/t-old/...) bante hain, paths "$ROOT" se normalize hote
# hain. Phir interop phase: Kotlin Python ke root ki t-board padhta hai
# aur Python Kotlin ke root ki — board.json dono taraf se ek jaisa
# padhna chahiye.
#
# NOTE: VM ka locale POSIX/ASCII hai — JVM stdout ASCII me em-dash ko
# "?" bana deta hai. Isliye compile aur run dono par
# -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8
# zaroori hai. Python ko ruamel.yaml stub (oracle.py ke andar) chahiye.
set -e
set -o pipefail
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

ROOT_K=$(mktemp -d /tmp/kanban-oracle-k.XXXXXX)
ROOT_P=$(mktemp -d /tmp/kanban-oracle-p.XXXXXX)
trap 'rm -rf "$ROOT_K" "$ROOT_P"' EXIT

rm -rf out kotlin_out.txt kotlin_fs.txt kotlin_interop.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar" \
  -d out \
  "$SRC/plugins/kanban/KanbanJson.kt" \
  "$SRC/plugins/kanban/KanbanWorkflow.kt" \
  "$SRC/plugins/kanban/KanbanTasks.kt" \
  "$SRC/plugins/kanban/KanbanBoards.kt" \
  "$SRC/plugins/kanban/KanbanDb.kt" \
  Main.kt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar" \
  kanbanBoardTest.MainKt "$ROOT_K" "$ROOT_P" fs 2>&1 | tee kotlin_fs.txt > /dev/null
if grep -q "^kt_.*|FAIL" kotlin_fs.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_fs.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_fs.txt) PASS"

python3 oracle.py "$ROOT_P" "$ROOT_K" fs > oracle_fs.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }

"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar" \
  kanbanBoardTest.MainKt "$ROOT_P" "$ROOT_K" interop 2>&1 | tee kotlin_interop.txt > /dev/null
python3 oracle.py "$ROOT_K" "$ROOT_P" interop > oracle_interop.txt 2> oracle_interop_err.txt || { cat oracle_interop_err.txt; exit 1; }

grep -h "^CASE|" kotlin_fs.txt kotlin_interop.txt > kotlin-cases.txt
grep -h "^CASE|" oracle_fs.txt oracle_interop.txt > oracle-cases.txt
python3 compare.py oracle-cases.txt kotlin-cases.txt
