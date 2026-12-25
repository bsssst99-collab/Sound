#!/usr/bin/env bash
# Sound 构建脚本
# 依赖：JDK（javac / keytool / java）与 Android SDK（build-tools、platforms）。
# 可通过环境变量指定：ANDROID_HOME（或 ANDROID_SDK_ROOT）、BUILD_TOOLS、ANDROID_JAR、OUT_APK。
set -eu

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"

BT="${BUILD_TOOLS:-}"
if [ -z "$BT" ]; then
  BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)"
fi
JAR="${ANDROID_JAR:-}"
if [ -z "$JAR" ]; then
  JAR="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1 || true)"
fi
if [ ! -x "$BT/aapt" ] || [ ! -f "$JAR" ]; then
  echo "找不到 Android SDK（build-tools: $BT, android.jar: $JAR）" >&2
  echo "请安装 Android SDK 34，并设置 ANDROID_HOME。" >&2
  exit 1
fi

PROJ="$ROOT/app/src/main"
OUT="$ROOT/build"
APK="${OUT_APK:-$OUT/Sound.apk}"
KEYSTORE="${KEYSTORE:-$ROOT/debug.keystore}"

rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

echo "[1/5] aapt 打包资源、清单与 assets..."
"$BT/aapt" package -f -m \
  -S "$PROJ/res" \
  -A "$PROJ/assets" \
  -M "$PROJ/AndroidManifest.xml" \
  -I "$JAR" \
  -F "$OUT/base.apk" \
  -J "$OUT/gen" \
  -0 mp3 -0 ttf \
  --auto-add-overlay \
  --min-sdk-version 24 \
  --target-sdk-version 33

echo "[2/5] 编译 Java..."
if ! javac -source 8 -target 8 -Xlint:-options -cp "$JAR" -d "$OUT/classes" \
  $(find "$OUT/gen" "$PROJ/java" -name '*.java') 2>"$OUT/javac.log"; then
  cat "$OUT/javac.log"
  echo "Java 编译失败"
  exit 1
fi
test -f "$OUT/classes/com/jingting/sound/MainActivity.class" || { echo "Java 编译失败"; exit 1; }

echo "[3/5] 转 DEX..."
"$BT/d8" --min-api 24 --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "[4/5] 加入 classes.dex..."
(cd "$OUT/dex" && zip -q "$OUT/base.apk" classes.dex)

echo "[5/5] 对齐与签名..."
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v -keystore "$KEYSTORE" \
    -storepass android -keypass android -alias jingting -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Jingting, OU=Dev, O=Jingting, L=CN, ST=CN, C=CN" >/dev/null 2>&1
fi
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$APK" "$OUT/aligned.apk"
"$BT/apksigner" verify "$APK" && echo "签名校验通过"
ls -lh "$APK"
