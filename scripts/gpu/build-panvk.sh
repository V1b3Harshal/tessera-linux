#!/usr/bin/env bash
# Copyright (C) 2026 Daryan Kamaran Karim
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Builds the ARM Mali GPU driver bundle (mesa-panvk.tgz) for Tessera Linux:
# Open Mesa PanVK (Vulkan) for Android's proprietary mali_kbase (/dev/mali0)
# and Zink (OpenGL on Vulkan).
#
# The ICD is built from source:
#   * upstream Mesa at the commit pinned by the patch layer's sources.lock
#   * zenithblue-oss/panvk-kbase-android at a pinned commit (patch series)
#   * scripts/gpu/patches/*.patch applied on top (Termux:X11 raw-fd DRI3)
#
# No prebuilt driver, and no libSPIRV-Tools stub: the real library is packaged.
#
# Generates:
#   build/gpu/assets/gpu/mesa-panvk.tgz
#   build/gpu/assets/gpu/VERSION-panvk
#   build/gpu/assets/gpu/SOURCES-panvk.txt
set -euo pipefail

PANVK_VERSION=${PANVK_VERSION:-26.3.1}
# Patch layer pin. Kept in sync with the layer commit the release was tested
# against; bump both together.
PANVK_LAYER_COMMIT=${PANVK_LAYER_COMMIT:-cf70e02b918e1864cbcd746a7fefa57b96c673ce}
# Where the patch layer archive comes from; a file:// URL builds offline from a
# checkout (`tar -czf layer.tgz layer-dir` of meson/patches/profiles/scripts).
PANVK_LAYER_URL=${PANVK_LAYER_URL:-https://codeload.github.com/zenithblue-oss/panvk-kbase-android/tar.gz/$PANVK_LAYER_COMMIT}
PANVK_MESA_COMMIT=${PANVK_MESA_COMMIT:-5a07217f034b3e50d8c7c7794f97a2df1742613b}
# Where the Mesa source archive comes from; a file:// URL builds offline from a
# local mirror (`git archive --prefix=mesa-$PANVK_MESA_COMMIT/ <commit>`).
PANVK_MESA_URL=${PANVK_MESA_URL:-https://gitlab.freedesktop.org/mesa/mesa/-/archive/$PANVK_MESA_COMMIT/mesa-$PANVK_MESA_COMMIT.tar.gz}
PANVK_PROFILE=${PANVK_PROFILE:-g615-v11-csf}
# auto: native when the host is aarch64, otherwise a connected Android device.
PANVK_BUILD=${PANVK_BUILD:-auto}
PANVK_CHROOT=${PANVK_CHROOT:-/data/local/linux/debian}
PANVK_DEVICE_DIR=${PANVK_DEVICE_DIR:-/root/panvk-src}
PANVK_JOBS=${PANVK_JOBS:-$(nproc 2>/dev/null || echo 4)}

PREFIX=/opt/tessera-gpu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT="$ROOT/build/gpu/assets/gpu"
WORK="${PANVK_WORK:-/tmp/panvk-work}"
SRC="$WORK/mesa"
LAYER="$WORK/layer"

MESON_OPTS=(
  -Dbuildtype=release
  -Dplatforms=x11,wayland
  -Dgallium-drivers=
  -Dvulkan-drivers=panfrost
  -Dpanfrost-kmds=kbase
  -Dopengl=false
  -Dglx=disabled
  -Dgbm=disabled
  -Dzstd=disabled
  -Dlibunwind=disabled
)
# Host tools the Mesa build shells out to (CLC, SPIRV-Tools, clang) only exist
# as apt packages; this list is what a clean Debian trixie container needs.
BUILD_DEPS=(
  build-essential meson ninja-build clang lld pkg-config bison flex
  python3-mako python3-yaml python3-packaging
  llvm-19-dev libllvmspirvlib-19-dev libclang-19-dev libclang-cpp19-dev
  libclc-19-dev spirv-tools
  zlib1g-dev libexpat1-dev libudev-dev
  libx11-dev libx11-xcb-dev libxcb1-dev libxcb-dri3-dev libxcb-present-dev
  libxcb-sync-dev libxcb-shm0-dev libxshmfence-dev libxrandr-dev libxext-dev
  libxfixes-dev libwayland-dev wayland-protocols libxkbcommon-dev libdrm-dev
)

log() { printf '==> %s\n' "$*"; }

need_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "error: $1 is required" >&2; exit 1; }
}

install_deps() {
  local missing=0
  command -v meson >/dev/null 2>&1 || missing=1
  command -v ninja >/dev/null 2>&1 || missing=1
  command -v clang >/dev/null 2>&1 || missing=1
  pkg-config --exists SPIRV-Tools 2>/dev/null || missing=1
  [ "$missing" = 0 ] && return 0
  log "Installing build dependencies (${#BUILD_DEPS[@]} packages)"
  local SUDO=""
  [ "$(id -u)" != 0 ] && SUDO="sudo"
  $SUDO apt-get update -qq
  DEBIAN_FRONTEND=noninteractive $SUDO apt-get install -y -qq "${BUILD_DEPS[@]}"
}

fetch_sources() {
  rm -rf "$WORK"
  mkdir -p "$WORK"
  log "Fetching Mesa $PANVK_MESA_COMMIT"
  curl -fsSL --retry 3 "$PANVK_MESA_URL" \
    | tar -xz -C "$WORK"
  mv "$WORK/mesa-$PANVK_MESA_COMMIT" "$SRC"

  log "Fetching patch layer $PANVK_LAYER_COMMIT"
  mkdir -p "$LAYER"
  curl -fsSL --retry 3 "$PANVK_LAYER_URL" \
    | tar -xz -C "$LAYER" --strip-components=1

  # apply-patches.sh drives git apply and refuses drift, so make the extracted
  # tree a repo with one commit.
  git -C "$SRC" init -q
  git -C "$SRC" add -A
  git -C "$SRC" -c user.email=build@tessera -c user.name=build commit -qm mesa

  log "Applying patch layer profile $PANVK_PROFILE"
  "$LAYER/scripts/apply-patches.sh" --profile "$PANVK_PROFILE" --mesa "$SRC" >/dev/null

  for p in "$HERE"/patches/*.patch; do
    [ -e "$p" ] || continue
    log "Applying $(basename "$p")"
    git -C "$SRC" apply "$p"
  done
}

meson_setup() {
  local builddir=$1
  rm -rf "$builddir"
  # Android exports TMPDIR=/data/local/tmp, which does not exist in a chroot;
  # clang then cannot create temporary files.
  TMPDIR=/tmp meson setup "$builddir" "$SRC" "${MESON_OPTS[@]}"
}

build_native() {
  need_cmd meson
  need_cmd ninja
  install_deps
  local builddir="$WORK/build-native"
  log "Configuring PanVK (native aarch64)"
  meson_setup "$builddir"
  log "Compiling PanVK"
  TMPDIR=/tmp ninja -j"$PANVK_JOBS" -C "$builddir" \
    src/panfrost/vulkan/libvulkan_panfrost.so
  cp "$builddir/src/panfrost/vulkan/libvulkan_panfrost.so" "$WORK/libvulkan_panfrost.so"
  cp "$builddir/src/panfrost/vulkan/panfrost_icd.aarch64.json" "$WORK/panfrost_icd.aarch64.json"
  local spirv
  spirv=$(pkg-config --variable=libdir SPIRV-Tools)/libSPIRV-Tools.so
  cp -L "$spirv" "$WORK/libSPIRV-Tools.so"
}

build_device() {
  need_cmd adb
  adb get-state >/dev/null 2>&1 || { echo "error: no adb device for the aarch64 build" >&2; exit 1; }
  local archive="$WORK/mesa-src.tar.gz"
  log "Packing source for the device build"
  tar --exclude=.git -C "$SRC" -czf "$archive" .
  adb push -q "$archive" /data/local/tmp/panvk-src.tar.gz
  log "Configuring PanVK in $PANVK_CHROOT"
  adb shell "rm -rf '$PANVK_CHROOT$PANVK_DEVICE_DIR' && \
    mkdir -p '$PANVK_CHROOT$PANVK_DEVICE_DIR' && \
    tar -xzf /data/local/tmp/panvk-src.tar.gz -C '$PANVK_CHROOT$PANVK_DEVICE_DIR' && \
    chroot '$PANVK_CHROOT' /bin/bash -c 'export PATH=/usr/bin:/bin:/usr/sbin:/sbin HOME=/root TMPDIR=/tmp; \
      command -v meson >/dev/null && command -v ninja >/dev/null && command -v clang >/dev/null || { \
        DEBIAN_FRONTEND=noninteractive apt-get update -qq && \
        DEBIAN_FRONTEND=noninteractive apt-get install -y -qq ${BUILD_DEPS[*]}; }; \
      cd $PANVK_DEVICE_DIR && meson setup build ${MESON_OPTS[*]} >/dev/null'"
  log "Compiling PanVK on the device ($PANVK_JOBS jobs)"
  adb shell "chroot '$PANVK_CHROOT' /bin/bash -c 'export PATH=/usr/bin:/bin:/usr/sbin:/sbin HOME=/root TMPDIR=/tmp; \
    cd $PANVK_DEVICE_DIR && ninja -j$PANVK_JOBS -C build src/panfrost/vulkan/libvulkan_panfrost.so'"
  adb pull -q "$PANVK_CHROOT$PANVK_DEVICE_DIR/build/src/panfrost/vulkan/libvulkan_panfrost.so" \
    "$WORK/libvulkan_panfrost.so"
  # Mesa 26.3 only generates the devenv ICD json; stage() writes the real one.
  adb pull -q "$PANVK_CHROOT$PANVK_DEVICE_DIR/build/src/panfrost/vulkan/panfrost_icd.aarch64.json" \
    "$WORK/panfrost_icd.aarch64.json" 2>/dev/null || true
}

stage() {
  local stage="$WORK/stage"
  mkdir -p "$OUT"
  rm -rf "$stage"
  mkdir -p "$stage"

  [ -f "$OUT/mesa-turnip.tgz" ] || {
    echo "error: $OUT/mesa-turnip.tgz missing; run scripts/gpu/build-mesa.sh first" >&2
    exit 1
  }
  tar -xzf "$OUT/mesa-turnip.tgz" -C "$stage"
  rm -f "$stage$PREFIX/lib/libvulkan_freedreno.so"
  rm -f "$stage$PREFIX/share/vulkan/icd.d/freedreno_icd.aarch64.json"
  rm -f "$stage$PREFIX/share/drirc.d/00-turnip-defaults.conf"

  install -m 0755 "$WORK/libvulkan_panfrost.so" "$stage$PREFIX/lib/libvulkan_panfrost.so"
  # Mesa links SPIRV-Tools statically here; the turnip bundle's shared copy is
  # left as-is for freedreno.

  patchelf --set-rpath '$ORIGIN:/opt/tessera-gpu/lib' "$stage$PREFIX/lib/libvulkan_panfrost.so"
  strip --strip-unneeded "$stage$PREFIX/lib/libvulkan_panfrost.so" || true

  mkdir -p "$stage$PREFIX/share/vulkan/icd.d"
  cat > "$stage$PREFIX/share/vulkan/icd.d/panfrost_icd.aarch64.json" <<JSON
{
    "file_format_version": "1.0.0",
    "ICD": {
        "library_path": "$PREFIX/lib/libvulkan_panfrost.so",
        "api_version": "1.3.0",
        "library_arch": "64"
    }
}
JSON

  tar --format=ustar -C "$stage" -czf "$OUT/mesa-panvk.tgz" "${PREFIX#/}"
  echo "$PANVK_VERSION" > "$OUT/VERSION-panvk"
  cat > "$OUT/SOURCES-panvk.txt" <<EOF
mesa=$PANVK_MESA_COMMIT
patch-layer=https://github.com/zenithblue-oss/panvk-kbase-android@$PANVK_LAYER_COMMIT
profile=$PANVK_PROFILE
patches=$(cd "$HERE/patches" && ls *.patch 2>/dev/null | tr '\n' ' ')
EOF
}

fetch_sources
case "$PANVK_BUILD" in
  native) build_native ;;
  device) build_device ;;
  auto)
    if [ "$(uname -m)" = aarch64 ]; then build_native; else build_device; fi
    ;;
  *) echo "error: PANVK_BUILD must be auto, native or device" >&2; exit 2 ;;
esac
stage

echo "✓ Built $OUT/mesa-panvk.tgz from source"
ls -lh "$OUT"
