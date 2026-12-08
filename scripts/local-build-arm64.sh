#!/usr/bin/env bash
#
# 在 **ARM64 Linux** 上把本项目的 Gradle 单测环境搭起来并跑一遍。
#
# ## 为什么需要这个脚本
# 官方 Android 构建链在 ARM64 Linux 上是"残缺"的，直接 `./gradlew test` 会在几个地方卡死：
#
#   1. **dl.google.com 不可达**（本脚本所在网络环境）→ SDK 平台/构建工具拿不到；
#   2. **aapt2 只有 x86-64**（Maven 上无 linux-arm64 classifier）→ 资源处理直接
#      `Exec format error`；
#   3. **Gradle 发行包**从 services.gradle.org 下载可能挂死（0 字节）；
#   4. AGP 9.5 默认要 **build-tools 36.0.0**，而 SDK 镜像里通常只装 37.0.0；
#   5. 依赖仓库第一个是 `google()`，不可达时每条依赖都要等超时。
#
# 本脚本的做法：换镜像 + 用 qemu 跑 x86-64 的 aapt2 + 手写 SDK 的 package.xml。
#
# ## 用法
#   ./scripts/local-build-arm64.sh              # 装好依赖并跑 :app:testDebugUnitTest
#   ./scripts/local-build-arm64.sh --skip-tests # 只准备环境
#   SDK_DIR=/opt/android-sdk ./scripts/local-build-arm64.sh
#
# ## 环境要求
#   - Linux aarch64（x86_64 主机不需要 qemu 那套，脚本会跳过）
#   - 需要 sudo（apt 装 JDK / qemu）
#   - 网络：能访问 腾讯云 AndroidSDK 镜像 / 阿里云 maven 与 Ubuntu 镜像
#
# ## 副作用（都可回退）
#   - 装系统包：openjdk-21-jdk-headless、qemu-user（仅 arm64 且需要时）
#   - 写 $SDK_DIR（默认 /opt/android-sdk）、$PREFIX/amd64（amd64 sysroot）
#   - 写 ~/.gradle/gradle.properties（追加一块带标记的配置）
#   - 写 ~/.gradle/init.d/neuralstem-aliyun-mirror.gradle
#   - 预置 ~/.gradle/wrapper/dists 里的 Gradle 发行包
#
# ## 不做什么
#   - 不装 NDK / CMake → 只覆盖 JVM 单测；`assembleDebug` 仍需要真 NDK
#   - 不改仓库任何文件（除了在 ~/.gradle 下写配置）
#
set -euo pipefail

cd "$(dirname "$0")/.."
ROOT="$(pwd)"

SDK_DIR="${SDK_DIR:-/opt/android-sdk}"
PREFIX="${PREFIX:-/opt}"
SDK_MIRROR="${SDK_MIRROR:-https://mirrors.cloud.tencent.com/AndroidSDK}"
GRADLE_MIRROR="${GRADLE_MIRROR:-https://mirrors.cloud.tencent.com/gradle}"
UBUNTU_MIRROR="${UBUNTU_MIRROR:-https://mirrors.aliyun.com/ubuntu}"
UBUNTU_SUITE="${UBUNTU_SUITE:-noble}"
MAVEN_MIRRORS=(
  "https://maven.aliyun.com/repository/gradle-plugin"
  "https://maven.aliyun.com/repository/google"
  "https://maven.aliyun.com/repository/public"
)

# 与仓库当前 CI 对齐；升级时改这里。
PLATFORM_PKG_DIR="android-37.0"
PLATFORM_ZIP="platform-37.0_r02.zip"
BUILD_TOOLS="37.0.0"
AGP_DEFAULT_BUILD_TOOLS="36.0.0"
AGP_DEFAULT_NDK="28.2.13676358"

SKIP_TESTS=0
for arg in "$@"; do
  case "$arg" in
    --skip-tests) SKIP_TESTS=1 ;;
    -h|--help) sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$arg" >&2; exit 2 ;;
  esac
done

log() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
# CI runner 上 /opt 属于 root；必要时用 sudo 建目录并交还当前用户。
ensure_dir() {
  local d="$1"
  if mkdir -p "$d" 2>/dev/null && [[ -w "$d" ]]; then return 0; fi
  echo "需要 sudo 创建/授权目录：$d"
  sudo mkdir -p "$d"
  sudo chown -R "$(id -u):$(id -g)" "$d"
  [[ -w "$d" ]] || die "无法写入 $d"
}
warn() { printf '\033[1;33m!!  %s\033[0m\n' "$*" >&2; }
die() { printf '\033[1;31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

ARCH="$(uname -m)"
[[ "$(uname -s)" == "Linux" ]] || die "只支持 Linux（当前 $(uname -s)）"
log "主机架构：$ARCH，仓库：$ROOT"

# ---------------------------------------------------------------- 1. JDK 21
log "检查 JDK 21"
if java -version 2>&1 | grep -q 'version "2[1-9]'; then
  echo "已就绪：$(java -version 2>&1 | head -1)"
else
  echo "安装 openjdk-21-jdk-headless ..."
  sudo apt-get update -qq
  sudo apt-get install -y --no-install-recommends openjdk-21-jdk-headless
fi
# runner 的 PATH 上常是镜像自带的旧 JDK（如 temurin-17），装了 21 也不会自动生效。
# 显式挑 /usr/lib/jvm 下最高的 21，并把它的 bin 放到 PATH 前面。
jdk_candidate="$(ls -d /usr/lib/jvm/java-21-openjdk-* 2>/dev/null | sort -V | tail -1 || true)"
if [[ -n "$jdk_candidate" && -x "$jdk_candidate/bin/java" ]]; then
  export JAVA_HOME="$jdk_candidate"
else
  export JAVA_HOME="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
fi
export PATH="$JAVA_HOME/bin:$PATH"
echo "JAVA_HOME=$JAVA_HOME ($("$JAVA_HOME/bin/java" -version 2>&1 | head -1))"

# ------------------------------------------------------- 2. Android SDK 平台
log "准备 Android SDK：platforms;$PLATFORM_PKG_DIR + build-tools;$BUILD_TOOLS（镜像 $SDK_MIRROR）"
ensure_dir "$SDK_DIR"
mkdir -p "$SDK_DIR/platforms" "$SDK_DIR/build-tools" "$SDK_DIR/licenses" "$SDK_DIR/ndk"

if [[ ! -f "$SDK_DIR/platforms/$PLATFORM_PKG_DIR/android.jar" ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  echo "下载 $PLATFORM_ZIP ..."
  curl -fsSL -o "$tmp/platform.zip" "$SDK_MIRROR/$PLATFORM_ZIP"
  unzip -q "$tmp/platform.zip" -d "$tmp/pf"
  src="$(find "$tmp/pf" -mindepth 1 -maxdepth 1 -type d | head -1)"
  [[ -n "$src" ]] || die "平台 zip 结构异常"
  cp -r "$src" "$SDK_DIR/platforms/$PLATFORM_PKG_DIR"
else
  echo "平台已存在，跳过下载"
fi

# 官方 zip 只带 source.properties；AGP 靠 package.xml 识别平台（schema 见 sdklib 的
# repo-common-02.xsd / sdk-repository-02.xsd）。xsi:type 是 `platformDetailsType`
# （带 Type 后缀），命名空间为 .../repository2/02。
cat > "$SDK_DIR/platforms/$PLATFORM_PKG_DIR/package.xml" <<EOF
<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<ns2:repository xmlns:ns2="http://schemas.android.com/repository/android/common/02" xmlns:ns3="http://schemas.android.com/sdk/android/repo/repository2/02" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" schemaVersion="1">
  <localPackage path="platforms;$PLATFORM_PKG_DIR" obsolete="false">
    <type-details xsi:type="ns3:platformDetailsType">
      <api-level>37</api-level>
      <extension-level>22</extension-level>
      <base-extension>true</base-extension>
      <layoutlib api="15" revision="1"/>
    </type-details>
    <revision><major>2</major></revision>
    <display-name>Android SDK Platform 37.0</display-name>
  </localPackage>
</ns2:repository>
EOF

if [[ ! -x "$SDK_DIR/build-tools/$BUILD_TOOLS/aapt2" ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  echo "下载 build-tools_r37_linux.zip ..."
  curl -fsSL -o "$tmp/bt.zip" "$SDK_MIRROR/build-tools_r37_linux.zip"
  unzip -q "$tmp/bt.zip" -d "$tmp/bt"
  src="$(find "$tmp/bt" -mindepth 1 -maxdepth 1 -type d | head -1)"
  [[ -n "$src" ]] || die "build-tools zip 结构异常"
  cp -r "$src" "$SDK_DIR/build-tools/$BUILD_TOOLS"
  printf 'Pkg.Desc=Android SDK Build-Tools\nPkg.Revision=%s\n' "$BUILD_TOOLS" \
    > "$SDK_DIR/build-tools/$BUILD_TOOLS/source.properties"
fi

# AGP 9.5 默认找 36.0.0；工具本身跨小版本可用，直接复制一份改版本号（不下载第二份）。
if [[ ! -d "$SDK_DIR/build-tools/$AGP_DEFAULT_BUILD_TOOLS" ]]; then
  echo "补一份 build-tools;$AGP_DEFAULT_BUILD_TOOLS（AGP 默认值）"
  cp -a "$SDK_DIR/build-tools/$BUILD_TOOLS" "$SDK_DIR/build-tools/$AGP_DEFAULT_BUILD_TOOLS"
  rm -f "$SDK_DIR/build-tools/$AGP_DEFAULT_BUILD_TOOLS/package.xml"
  printf 'Pkg.Desc=Android SDK Build-Tools\nPkg.Revision=%s\n' "$AGP_DEFAULT_BUILD_TOOLS" \
    > "$SDK_DIR/build-tools/$AGP_DEFAULT_BUILD_TOOLS/source.properties"
fi

# 许可证：AGP 只检查文件存在，内容用官方 hash。
echo "24333f8a63b6825ea9c5514f83c2829b004d1fee" > "$SDK_DIR/licenses/android-sdk-license"

# ------------------------------------------------- 3. aapt2（ARM64 上走 qemu）
log "准备 aapt2"
AAPT2="$SDK_DIR/build-tools/$BUILD_TOOLS/aapt2"
EXE_ARCH="$(file -b "$AAPT2" 2>/dev/null | grep -o 'x86-64\|aarch64\|ARM aarch64' | head -1 || true)"
if [[ "$ARCH" != "aarch64" ]]; then
  echo "x86_64 主机：aapt2 原生可用，跳过 qemu"
  AAPT2_OVERRIDE=""
elif [[ "$EXE_ARCH" == "aarch64" || "$EXE_ARCH" == "ARM aarch64" ]]; then
  echo "aapt2 已是 aarch64，跳过 qemu"
  AAPT2_OVERRIDE=""
else
  echo "aapt2 是 x86-64，安装 qemu-user + amd64 sysroot"
  command -v qemu-x86_64 >/dev/null || sudo apt-get install -y --no-install-recommends qemu-user

  SYSROOT="$PREFIX/amd64"
  ensure_dir "$SYSROOT"
  if [[ ! -f "$SYSROOT/lib64/ld-linux-x86-64.so.2" ]]; then
    echo "取 amd64 运行时库（libc6 / libstdc++6 / libgcc-s1 / zlib1g）..."
    work="$(mktemp -d)"
    trap 'rm -rf "$work"' EXIT
    UBUNTU_BASE=""
    for base in "$UBUNTU_MIRROR" "http://archive.ubuntu.com/ubuntu"; do
      if curl -fsSL --connect-timeout 10 -o "$work/Packages.gz" \
           "$base/dists/$UBUNTU_SUITE/main/binary-amd64/Packages.gz"; then
        UBUNTU_BASE="$base"; break
      fi
    done
    [[ -n "$UBUNTU_BASE" ]] || die "所有 Ubuntu 镜像都取不到 amd64 Packages"
    echo "amd64 包索引来自：$UBUNTU_BASE"
    gunzip -f "$work/Packages.gz"
    python3 - "$work/Packages" <<'PY' > "$work/urls.txt"
import re, sys
want = {"libc6", "libstdc++6", "libgcc-s1", "zlib1g"}
txt = open(sys.argv[1], errors="ignore").read()
for block in txt.split("\n\n"):
    pkg = re.search(r"^Package: (\S+)$", block, re.M)
    fn = re.search(r"^Filename: (\S+)$", block, re.M)
    if pkg and fn and pkg.group(1) in want:
        print(fn.group(1))
PY
    # universe 里可能有依赖，主包在 main；逐个下（缺失的忽略）。
    while read -r path; do
      [[ -n "$path" ]] || continue
      curl -fsSL -o "$work/$(basename "$path")" "$UBUNTU_BASE/$path" || warn "下载失败：$path"
    done < "$work/urls.txt"
    for d in "$work"/*.deb; do
      [[ -f "$d" ]] && dpkg-deb -x "$d" "$SYSROOT"
    done
    # Ubuntu 的 usr-merge 布局：补出 /lib /lib64 软链，qemu -L 才找得到 loader。
    ln -sfn usr/lib "$SYSROOT/lib"
    ln -sfn usr/lib64 "$SYSROOT/lib64"
  fi

  if [[ ! -x "$AAPT2.real" ]]; then
    mv "$AAPT2" "$AAPT2.real"
  fi
  cat > "$AAPT2" <<EOF
#!/bin/sh
exec /usr/bin/qemu-x86_64 -L "$SYSROOT" "$AAPT2.real" "\$@"
EOF
  chmod +x "$AAPT2"
  AAPT2_OVERRIDE="$AAPT2"
  "$AAPT2" version >/dev/null || die "aapt2(qemu) 自检失败"
  echo "aapt2(qemu) OK：$("$AAPT2" version)"
fi

# --------------------------------------------------- 4. NDK（仅占位）
# JVM 单测不编 native，但 AGP 在**配置阶段**就要求 ndkVersion 指向的目录存在，
# 否则报 "NDK not configured"。这里建空壳目录（source.properties + 两个空子目录），
# 让配置通过。**assembleDebug 仍需要真 NDK**（本脚本不装，见文件头）。
log "准备 NDK 占位"
NDK_VER="$(sed -n 's/.*ndkVersion = "\([0-9.]*\)".*/\1/p' app/build.gradle.kts | head -1)"
for v in "$NDK_VER" "$AGP_DEFAULT_NDK"; do
  [[ -n "$v" ]] || continue
  d="$SDK_DIR/ndk/$v"
  mkdir -p "$d/toolchains/llvm/prebuilt/linux-x86_64/bin" "$d/build/cmake"
  printf 'Pkg.Desc=Android NDK\nPkg.Revision=%s\n' "$v" > "$d/source.properties"
done
echo "占位：$NDK_VER / $AGP_DEFAULT_NDK（仅用于通过配置）"

# --------------------------------------------- 4. Gradle 发行包（镜像预置）
log "准备 Gradle 发行包"
# properties 里是 `https\://...`（转义冒号），先还原成真实 URL，wrapper 的 hash 按它算。
DIST_URL="$(sed -n 's/^distributionUrl=//p' gradle/wrapper/gradle-wrapper.properties | sed 's/\\//g')"
[[ -n "$DIST_URL" ]] || die "读不到 gradle-wrapper.properties 里的 distributionUrl"
DIST_NAME="$(basename "$DIST_URL")"
DIST_VER="${DIST_NAME%-bin.zip}"
DIST_HASH="$(python3 - "$DIST_URL" <<'PY'
import hashlib, sys
n = int.from_bytes(hashlib.md5(sys.argv[1].encode()).digest(), "big")
d = "0123456789abcdefghijklmnopqrstuvwxyz"
s = ""
while n:
    s = d[n % 36] + s
    n //= 36
print(s)
PY
)"
DIST_DIR="$HOME/.gradle/wrapper/dists/$DIST_VER/$DIST_HASH"
if [[ -x "$DIST_DIR/$DIST_VER/bin/gradle" ]]; then
  echo "已预置：$DIST_DIR"
else
  echo "从镜像预置 $DIST_NAME（官方源常挂死）"
  mkdir -p "$DIST_DIR"
  curl -fsSL -o "$DIST_DIR/$DIST_NAME" "$GRADLE_MIRROR/$DIST_NAME"
  unzip -q "$DIST_DIR/$DIST_NAME" -d "$DIST_DIR"
  touch "$DIST_DIR/$DIST_NAME.ok"
fi

# ------------------------------------------------------ 5. ~/.gradle 配置
log "写 ~/.gradle 配置（镜像 + aapt2 override + 关闭 SDK 自动下载）"
mkdir -p "$HOME/.gradle/init.d"
if curl -fsS -m 5 -o /dev/null 2>/dev/null "https://dl.google.com/android/repository/repository2-1.xml"; then
  GOOGLE_REACHABLE=1
  echo "dl.google.com 可达 → 保留原仓库，仅追加镜像兜底"
else
  GOOGLE_REACHABLE=0
  echo "dl.google.com 不可达 → 依赖仓库改用镜像"
fi

{
  cat <<'EOF'
// 由 NeuralStem scripts/local-build-arm64.sh 生成。
// dl.google.com 不可达时，把插件/依赖仓库换成镜像；可达时只追加兜底。
def MIRRORS = [
EOF
  for u in "${MAVEN_MIRRORS[@]}"; do echo "    '$u',"; done
  cat <<'EOF'
]
beforeSettings { settings ->
    MIRRORS.each { u ->
        settings.pluginManagement.repositories.maven { url = uri(u) }
    }
}
settingsEvaluated { settings ->
EOF
  if [[ "$GOOGLE_REACHABLE" == "0" ]]; then
    cat <<'EOF'
    settings.dependencyResolutionManagement.repositories.clear()
EOF
  fi
  cat <<'EOF'
    MIRRORS.each { u ->
        settings.dependencyResolutionManagement.repositories.maven { url = uri(u) }
    }
}
EOF
} > "$HOME/.gradle/init.d/neuralstem-aliyun-mirror.gradle"

PROPS="$HOME/.gradle/gradle.properties"
touch "$PROPS"
python3 - "$PROPS" "$AAPT2_OVERRIDE" <<'PY'
import re, sys
path, aapt2 = sys.argv[1], sys.argv[2]
text = open(path).read()
text = re.sub(r"\n?# >>> neuralstem-local-arm64 >>>.*?# <<< neuralstem-local-arm64 <<<\n?", "\n", text, flags=re.S)
lines = [
    "# >>> neuralstem-local-arm64 >>>（由 scripts/local-build-arm64.sh 维护）",
    "android.builder.sdkDownload=false",
    "android.suppressUnsupportedCompileSdk=37",
]
if aapt2:
    lines.append(f"android.aapt2FromMavenOverride={aapt2}")
lines.append("# <<< neuralstem-local-arm64 <<<")
open(path, "w").write(text.rstrip("\n") + "\n\n" + "\n".join(lines) + "\n")
PY

# ------------------------------------------------------------------- 6. 测试
export ANDROID_HOME="$SDK_DIR" ANDROID_SDK_ROOT="$SDK_DIR"
unset ANDROID_PREFS_ROOT 2>/dev/null || true   # AGP 9.x 与 ANDROID_USER_HOME 同时设置会挂

if [[ "$SKIP_TESTS" == "1" ]]; then
  log "环境就绪（--skip-tests，未跑测试）"
  echo "ANDROID_HOME=$ANDROID_HOME"
  echo "下一步：./gradlew :app:testDebugUnitTest"
  exit 0
fi

log "跑 :app:testDebugUnitTest"
./gradlew :app:testDebugUnitTest --console=plain

log "结果"
python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
tests = fail = err = skip = 0
for f in glob.glob("app/build/test-results/testDebugUnitTest/*.xml"):
    r = ET.parse(f).getroot()
    tests += int(r.get("tests", 0)); fail += int(r.get("failures", 0))
    err += int(r.get("errors", 0)); skip += int(r.get("skipped", 0))
print(f"JVM 单测：{tests} 条，失败 {fail}，错误 {err}，跳过 {skip}")
PY
echo
echo "注：NDK/CMake 未安装，assembleDebug 仍需真 NDK（见 docs/DEVELOP.md）。"
