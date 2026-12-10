#!/usr/bin/env bash
# setup/tour/tip GUI (§11/§6 parity line) fixture test.
#
#   bash run_test.sh
#
# Asal app files (onboarding/ + tools/ ke naye setup files +
# ToolJson/ToolRegistry/Toolsets/DesktopUiBridge + Middleware)
# ko standalone kotlinc 1.9.20 (JDK 21) se compile karke
# Main.kt ke fixtures chalata hai. Stubs (Android Log +
# provider DTOs) react_to_message_test se /tmp me copy hote
# hain — repo me stub nahi banta.
set -e
set -o pipefail
cd "$(dirname "$0")"
export JAVA_HOME=/home/hatch/android-tools/jdk-21
KOTLINC=/home/hatch/workspace/tools/kotlin-1.9.20/kotlinc/bin/kotlinc
KLIB=/home/hatch/workspace/tools/kotlin-1.9.20/kotlinc/lib
A=/home/hatch/android-tools
SER=$A/kotlinx-serialization-json-jvm-1.8.1.jar:$A/kotlinx-serialization-core-jvm-1.8.1.jar
CP=$SER:$A/coroutines.jar
SRC=../../app-src/app/src/main/java/com/hermes/agent
STUBS=/tmp/setup_gui_test_stubs
mkdir -p "$STUBS" out
# ToolHandler stub /tmp me banta hai (asal ToolRegistry.kt
# working copy me is waqt loop ke uncommitted badlavon se
# compile nahi hota; interface ki hu-ba-hu copy hi kaafi hai).
cat > "$STUBS/ToolHandlerStub.kt" <<'EOF'
package com.hermes.agent.tools

interface ToolHandler {
    val name: String
    val description: String
        get() = ""
    val schemaJson: String
    val toolsets: Set<String>
        get() = emptySet()
    fun isAvailable(): Boolean
    val needsSessionId: Boolean
        get() = false
    suspend fun execute(argsJson: String): String
}
EOF

"$KOTLINC" \
  -cp "$CP" \
  -Xplugin="$KLIB/kotlinx-serialization-compiler-plugin.jar" \
  -Xskip-metadata-version-check \
  -d out \
  "$SRC/onboarding/OnboardingHints.kt" \
  "$SRC/onboarding/SetupState.kt" \
  "$SRC/onboarding/SetupFlow.kt" \
  "$SRC/onboarding/BuiltinTour.kt" \
  "$SRC/tools/SetupChooseTool.kt" \
  "$SRC/tools/StartChatTool.kt" \
  "$SRC/tools/ShowTipTool.kt" \
  "$SRC/tools/ToolJson.kt" \
  "$SRC/tools/Toolsets.kt" \
  "$SRC/tools/DesktopUiBridge.kt" \
  "$STUBS/ToolHandlerStub.kt" \
  Main.kt

"$JAVA_HOME/bin/java" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "out:$KLIB/kotlin-stdlib.jar:$CP" \
  com.hermes.agent.tools.MainKt
