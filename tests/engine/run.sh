#!/usr/bin/env bash
# Run after the Android project has resolved its PDFBox dependencies.
set -euo pipefail
project="$(cd "$(dirname "$0")/../.." && pwd)"
stock="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
android="${ANDROID_HOME:?Set ANDROID_HOME}/platforms/android-35/android.jar"
compiler="${JAVA_HOME:?Set JAVA_HOME}/bin"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
shopt -s nullglob
archives=("$stock"/com.tom-roush/pdfbox-android/2.0.27.0/*/*.aar)
crypto=("$stock"/org.bouncycastle/*jdk15to18/1.87/*/*.jar)
test "${#archives[@]}" -eq 1 && test "${#crypto[@]}" -eq 3 || { echo "Build the Android project first."; exit 1; }
unzip -p "${archives[0]}" classes.jar > "$work/pdfbox.jar"
mkdir "$work/classes"
# android.jar method bodies throw on a desktop JVM. The engine itself needs no UI.
# Replace Android logging only, keeping the exact shipped PDF and crypto bytecode.
cat > "$work/Log.java" <<'JAVA'
package android.util;
public final class Log {
 public static int e(String t,String m){return 0;}
 public static int w(String t,String m){return 0;}
 public static int i(String t,String m){return 0;}
 public static int d(String t,String m){return 0;}
 public static int v(String t,String m){return 0;}
 public static int e(String t,String m,Throwable v){return 0;}
 public static int w(String t,String m,Throwable v){return 0;}
 public static int d(String t,String m,Throwable v){return 0;}
}
JAVA
classpath="$work/classes:$work/pdfbox.jar:$android"
for jar in "${crypto[@]}"; do classpath="$classpath:$jar"; done
"$compiler/javac" -cp "$classpath" -d "$work/classes" "$work/Log.java" \
  "$project/app/src/main/java/app/pagebud/PdfEngine.java" "$project/tests/engine/EngineChecks.java" "$project/tests/engine/CompressionChecks.java"
python3 "$project/tests/engine/fixtures.py" generate "$work/fixtures"
"$compiler/java" -Xmx48m -cp "$classpath" app.pagebud.EngineChecks "$work/fixtures"
python3 "$project/tests/engine/fixtures.py" verify "$work/fixtures"

python3 "$project/tests/engine/compression_fixtures.py" generate "$work/fixtures"
"$compiler/java" -Xmx128m -cp "$classpath" app.pagebud.CompressionChecks "$work/fixtures"
python3 "$project/tests/engine/compression_fixtures.py" verify "$work/fixtures"
