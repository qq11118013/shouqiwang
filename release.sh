#!/usr/bin/env bash
# ============================================================
#  「手气王」App 在线发布脚本
#
#  用途：改完代码后，一键完成「编译 release → 更新 update.json →
#        提交到 GitHub → 上传 APK 到 GitHub Release」，用户端即可收到升级。
#
#  依赖：
#   - JDK 17（见顶部 JDK17 路径，与 build.sh 一致）
#   - git（已登录 GitHub，或用 Personal Access Token）
#   - curl（上传 Release 用）
#
#  用法：
#   ./release.sh <版本号> <版本名>
#   例如：./release.sh 2 1.0.1
#        版本号 = versionCode（整数，每次 +1）
#        版本名 = versionName（字符串，如 1.0.1）
# ============================================================

set -e

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JDK17="$HOME/.gradle/jdks/temurin-17"

# ── GitHub 配置（改成你自己的）──
GITHUB_USER="qq11118013"
GITHUB_REPO="shouqiwang"
# 个人访问令牌（Personal Access Token）。推荐从环境变量读取，避免写死在脚本里。
# 生成方法见 README 或下方提示。若在脚本里直接填，务必不要提交到公开仓库。
GITHUB_TOKEN="${GITHUB_TOKEN:-}"

# ── 参数检查 ──
if [ $# -lt 2 ]; then
  echo "用法: $0 <versionCode> <versionName>"
  echo "示例: $0 2 1.0.1"
  exit 1
fi
VERSION_CODE="$1"
VERSION_NAME="$2"
TAG="v${VERSION_NAME}"
APK_PATH="$PROJECT_DIR/app/build/outputs/apk/release/app-release.apk"

# ── 检查 JDK17 ──
if [ ! -x "$JDK17/bin/java" ]; then
  echo "❌ 未找到 JDK 17: $JDK17"
  exit 1
fi
export JAVA_HOME="$JDK17"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$PROJECT_DIR"

# ── 1. 更新版本号到 build.gradle.kts ──
echo "▶ 更新版本号: versionCode=$VERSION_CODE, versionName=$VERSION_NAME"
sed -i "s/^        versionCode = .*/        versionCode = $VERSION_CODE/" app/build.gradle.kts
sed -i "s/^        versionName = .*/        versionName = \"$VERSION_NAME\"/" app/build.gradle.kts

# ── 2. 编译 release APK ──
echo "▶ 编译 release APK（已签名）…"
./gradlew assembleRelease --console=plain

if [ ! -f "$APK_PATH" ]; then
  echo "❌ release APK 未生成: $APK_PATH"
  exit 1
fi

# ── 3. 更新 update.json ──
APK_URL="https://github.com/${GITHUB_USER}/${GITHUB_REPO}/releases/download/${TAG}/app-release.apk"
cat > update.json <<EOF
{
  "versionCode": $VERSION_CODE,
  "versionName": "$VERSION_NAME",
  "apkUrl": "$APK_URL"
}
EOF
echo "▶ update.json 已更新:"
cat update.json

# ── 4. 提交并推送 update.json ──
echo "▶ 提交 update.json 到 git …"
git add update.json app/build.gradle.kts
git commit -m "release $VERSION_NAME (versionCode=$VERSION_CODE)" || echo "（无变更，跳过提交）"
git push || echo "⚠️ git push 失败，请手动推送或检查认证"

# ── 5. 上传 APK 到 GitHub Release ──
echo "▶ 发布 GitHub Release ($TAG) …"
if [ -z "$GITHUB_TOKEN" ]; then
  echo "⚠️ 未设置 GITHUB_TOKEN，跳过自动上传。"
  echo "   请手动上传 $APK_PATH 到: https://github.com/${GITHUB_USER}/${GITHUB_REPO}/releases/new"
  echo "   或设置令牌后重新运行: export GITHUB_TOKEN=你的令牌"
else
  curl -s -X POST \
    -H "Authorization: token $GITHUB_TOKEN" \
    -H "Accept: application/vnd.github+json" \
    "https://api.github.com/repos/${GITHUB_USER}/${GITHUB_REPO}/releases" \
    -d "{\"tag_name\":\"$TAG\",\"name\":\"$VERSION_NAME\",\"body\":\"手气王 v$VERSION_NAME\"}" \
    > /tmp/release_resp.json || true
  UPLOAD_URL=$(grep -o '"upload_url": *"[^"]*"' /tmp/release_resp.json | head -1 | sed 's/.*"upload_url": *"//;s/".*//;s/{.*}//')
  UPLOAD_URL="${UPLOAD_URL%\{*}"
  if [ -n "$UPLOAD_URL" ]; then
    curl -s -X POST \
      -H "Authorization: token $GITHUB_TOKEN" \
      -H "Content-Type: application/vnd.android.package-archive" \
      "${UPLOAD_URL}?name=app-release.apk" \
      --data-binary "@$APK_PATH" \
      > /tmp/upload_resp.json || true
    echo "✅ APK 已上传"
  else
    echo "⚠️ 未拿到上传地址，请手动上传 APK"
  fi
fi

echo ""
echo "============================================"
echo "✅ 发版流程完成！"
echo "   版本: $VERSION_NAME (versionCode=$VERSION_CODE)"
echo "   用户下次启动App将收到升级提示。"
echo "============================================"
