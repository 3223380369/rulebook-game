#!/usr/bin/env bash
# 构建 Android APK（需本机已安装 JDK17+、Android SDK，并设置 ANDROID_HOME）
set -euo pipefail
cd "$(dirname "$0")/../android"
GRADLE_BIN="${GRADLE_BIN:-gradle}"
"$GRADLE_BIN" :app:assembleDebug --no-daemon
echo "APK 生成位置: android/app/build/outputs/apk/debug/app-debug.apk"
echo "（Debug 签名可直接安装到安卓手机测试；上架/正式发布请配置签名生成 release APK）"
