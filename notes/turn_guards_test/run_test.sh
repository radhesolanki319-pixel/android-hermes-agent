#!/bin/bash
# TurnGuards test: Kotlin compile+run, asal Python oracle se diff.
# - Kotlin test (Main.kt) ke rep_/think_/empty_ lines oracle.py ki
#   lines se milni chahiye (asal Python implementations).
# - err_* lines Kotlin-only hain (asal classify_api_error ko
#   hermes_cli import chahiye) — sirf dikhaye jate hain.
set -e
DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$DIR/../.."
OUT=/tmp/turn_guards_test
rm -rf "$OUT"; mkdir -p "$OUT"
JAVA=/home/hatch/android-tools/jdk-21/bin/java
CP=/home/hatch/android-tools/kotlin-compiler.jar:/home/hatch/android-tools/kotlin-stdlib.jar:/home/hatch/android-tools/annotations.jar:/home/hatch/android-tools/trove4j.jar:/home/hatch/android-tools/coroutines.jar
cp "$REPO/app-src/app/src/main/java/com/hermes/agent/agent/TurnGuards.kt" "$OUT/"
cp "$DIR/stubs.kt" "$OUT/"
cp "$DIR/Main.kt" "$OUT/"
"$JAVA" -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -cp /home/hatch/android-tools/kotlin-stdlib.jar \
    -d "$OUT/classes" "$OUT/TurnGuards.kt" "$OUT/stubs.kt" "$OUT/Main.kt"
"$JAVA" -cp "$OUT/classes:/home/hatch/android-tools/kotlin-stdlib.jar" \
    com.hermes.agent.agent.MainKt > "$OUT/kotlin.txt" 2> "$OUT/kotlin.err" || { cat "$OUT/kotlin.err"; exit 1; }
python3 "$DIR/oracle.py" > "$OUT/oracle.txt"
# err_* lines Kotlin-only hain — unhe hatakar poori file milao (grep -E
# se continuation lines ("Answer]" jaisi) kat jati hain, isliye grep -v).
grep -v "^err_" "$OUT/kotlin.txt" > "$OUT/kotlin-common.txt"
if diff -u "$OUT/oracle.txt" "$OUT/kotlin-common.txt"; then
    echo "ORACLE MATCH: Kotlin == asal Python (rep/think/empty)"
else
    echo "ORACLE MISMATCH — upar dekho"
    exit 1
fi
echo "--- classifier (Kotlin-only, ummeedein Main.kt me) ---"
grep -E "^err_" "$OUT/kotlin.txt"
