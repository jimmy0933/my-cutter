#!/usr/bin/env bash
# 在一般 JVM 上測試剪輯核心（不需要手機或模擬器）；android.media 以 test/stubs 的替身取代。
set -euo pipefail
cd "$(dirname "$0")"

SDK=${ANDROID_SDK:-/usr/lib/android-sdk}
ANDROID_JAR=${ANDROID_JAR:-$SDK/platforms/android-23/android.jar}
OUT=build/test

rm -rf "$OUT"; mkdir -p "$OUT"
# -Xprefer:source：同名類別以替身為準，不用 android.jar 裡的空殼
javac -encoding UTF-8 -Xprefer:source -classpath "$ANDROID_JAR" \
  -sourcepath test/stubs:test:app/src/main/java -d "$OUT" test/com/jimmy/cutter/CoreTest.java
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -classpath "$OUT:$ANDROID_JAR" com.jimmy.cutter.CoreTest
