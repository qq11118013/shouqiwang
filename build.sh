#!/usr/bin/env bash
# ============================================================
#  「手气王」Android 项目构建脚本
#
#  为什么要用这个脚本：
#  Android Studio 自带的 JBR 已被升级到 JDK 25，而本项目用的
#  Kotlin 2.0.0 编译器在 JDK 25 上会抛
#  "IllegalArgumentException: 25.0.4.1" 或直接 Internal compiler error。
#  因此必须用 JDK 17 来启动 Gradle。
#
#  JDK 17 已解压到：~/.gradle/jdks/temurin-17
#  （来源：华为云镜像 https://mirrors.huaweicloud.com/openjdk/17.0.2/）
# ============================================================

set -e

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JDK17="$HOME/.gradle/jdks/temurin-17"

if [ ! -x "$JDK17/bin/java" ]; then
  echo "❌ 未找到 JDK 17: $JDK17"
  echo "   请从 https://mirrors.huaweicloud.com/openjdk/17.0.2/ 下载并解压到该目录"
  exit 1
fi

export JAVA_HOME="$JDK17"
export PATH="$JAVA_HOME/bin:$PATH"

echo "▶ 使用 JDK: $(java -version 2>&1 | head -1)"
cd "$PROJECT_DIR"

if [ "$1" = "install" ]; then
  ./gradlew assembleDebug --console=plain
  APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
  echo "▶ 安装到设备…"
  adb install -r "$APK"
  # 重装 APK 会重置无障碍服务绑定，需要重新开启
  adb shell "settings put secure enabled_accessibility_services ''" || true
  sleep 1
  adb shell "settings put secure enabled_accessibility_services com.shouqiwang.app/com.shouqiwang.app.service.HongbaoAccessibilityService" || true
  adb shell "settings put secure accessibility_enabled 1" || true
  echo "✅ 安装完成，无障碍服务已重新绑定"
elif [ "$1" = "watch" ]; then
  # 实时看抢红包日志
  adb logcat -s HongbaoService:I PixelFinder:I NotifService:I
else
  ./gradlew assembleDebug --console=plain
  echo "✅ 构建完成: app/build/outputs/apk/debug/app-debug.apk"
fi
