#!/usr/bin/env bash
# Telegram session store oracle test — Kotlin vs asal Python (hermes_state_telegram.py).
#   bash run_test.sh
# Kotlin: core/TelegramSessionStore.kt (+ SkillCommands closure — describeSkillInvocation
# ke liye) + Main.kt ko kotlinc 2.0.20 se compile karke sqlite-jdbc par chalata hai.
# Python: asal mixin ko venv python (ruamel.yaml wala) se FakeDB harness par chalata hai.
# Dono ke `CASE|...` outputs ka structural JSON compare hota hai.
# NOTE: VM locale POSIX/ASCII — compile + run par UTF-8 flags zaroori hain.
set -e
set -o pipefail
cd "$(dirname "$0")"
export PYTHONDONTWRITEBYTECODE=1
VENV=/home/hatch/workspace/tools/oracle-venv/bin/python
J=/home/hatch/android-tools/jdk-21/bin/java
A=/home/hatch/android-tools
KCP=$A/kotlin-compiler.jar:$A/kotlin-stdlib.jar:$A/coroutines.jar:$A/annotations.jar:$A/trove4j.jar
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
SERPLUGIN=$A/kotlin-serialization-compiler-plugin-2.0.20.jar
SQLITE=$A/sqlite-jdbc-3.49.1.0.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent

rm -rf out kotlin_out.txt kotlin-cases.txt oracle-cases.txt
mkdir -p out
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -Xplugin="$SERPLUGIN" \
  -no-stdlib -cp "$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$SQLITE" \
  -d out \
  "$SRC/core/TelegramSessionStore.kt" \
  "$SRC/skills/SkillCommands.kt" \
  "$SRC/skills/SkillBundles.kt" \
  "$SRC/skills/SkillManager.kt" \
  "$SRC/skills/SkillFrontmatter.kt" \
  "$SRC/skills/SkillUsageStore.kt" \
  "$SRC/skills/SkillProvenance.kt" \
  "$SRC/skills/SkillCurator.kt" \
  "$SRC/skills/SkillLedger.kt" \
  "$SRC/skills/SkillCuratorBackup.kt" \
  "$SRC/config/HermesConfig.kt" \
  "$SRC/config/ConfigTree.kt" \
  "$SRC/config/ConfigDefaults.kt" \
  "$SRC/config/ConfigValidation.kt" \
  "$SRC/config/ConfigMigrations.kt" \
  stubs/android/content/Context.kt \
  stubs/android/content/SharedPreferences.kt \
  stubs/android/os/Process.kt \
  Main.kt
"$VENV" oracle.py > oracle_out.txt 2> oracle_err.txt || { cat oracle_err.txt; exit 1; }
grep "^CASE|" oracle_out.txt > oracle-cases.txt
"$J" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$A/kotlin-stdlib.jar:$A/coroutines.jar:$SER:$SQLITE" \
  com.hermes.agent.core.MainKt 2>&1 | tee kotlin_out.txt > /dev/null
grep "^CASE|" kotlin_out.txt > kotlin-cases.txt
if grep -q "^kt_.*|FAIL" kotlin_out.txt; then
  echo "KOTLIN-ONLY CHECKS FAILED:"
  grep "^kt_.*|FAIL" kotlin_out.txt
  exit 1
fi
echo "Kotlin-only checks: $(grep -c '^kt_.*|PASS' kotlin_out.txt) PASS"
python3 compare.py oracle-cases.txt kotlin-cases.txt
