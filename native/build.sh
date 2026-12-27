#!/usr/bin/env bash
# Cross-compiles idevicerestore and all of its dependencies for Android arm64 and places
# the resulting .so libraries in app/src/main/jniLibs/arm64-v8a.
#
# Requirements: Android NDK, git, autoconf, automake, libtool, pkg-config, cmake, ninja, perl.
# Usage:        ANDROID_HOME=/path/to/android/sdk ./native/build.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$HERE/../app"
OUT="$APP_DIR/src/main/jniLibs/arm64-v8a"
API=30
HOST=aarch64-linux-android
JOBS=$(sysctl -n hw.ncpu 2>/dev/null || nproc)

# Compiler flags (-I/-L) can't cope with spaces in the project path, and build paths end up
# embedded in some binaries. Build through a short, neutral symlink instead.
mkdir -p "$HERE/build"
WORK=/tmp/dfu-mac-build
ln -sfn "$HERE/build" "$WORK"
SRC="$WORK/src"
PREFIX="$WORK/prefix"
OBJ="$WORK/obj"

# ---------------------------------------------------------------- toolchain
if [[ -z "${ANDROID_HOME:-}" ]]; then
  for d in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk" /opt/homebrew/share/android-commandlinetools; do
    [[ -d "$d/ndk" ]] && ANDROID_HOME="$d" && break
  done
fi
[[ -n "${ANDROID_HOME:-}" ]] || { echo "Set ANDROID_HOME to your Android SDK (with an NDK installed)" >&2; exit 1; }
NDK="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)}"
TC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)"

# Homebrew's libtool is installed as glibtool; its gnubin dir provides plain "libtool"
for d in /opt/homebrew/opt/libtool/libexec/gnubin /usr/local/opt/libtool/libexec/gnubin; do
  [[ -d "$d" ]] && PATH="$d:$PATH"
done
export PATH="$TC/bin:$PATH"
export CC="$TC/bin/$HOST$API-clang"
export CXX="$TC/bin/$HOST$API-clang++"
export AR="$TC/bin/llvm-ar" RANLIB="$TC/bin/llvm-ranlib" STRIP="$TC/bin/llvm-strip"
export CFLAGS="-fPIC -O2 -ffunction-sections -fdata-sections -ffile-prefix-map=$WORK=."
export CPPFLAGS="-I$PREFIX/include"
export LDFLAGS="-L$PREFIX/lib"
# Only use .pc files from our prefix, never the host's
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig" PKG_CONFIG_PATH=""
export ANDROID_NDK_ROOT="$NDK"

# ---------------------------------------------------------------- pinned sources
repo() {  # prints "<url> <ref>" (macOS ships bash 3.2, which has no associative arrays)
  local L=https://github.com/libimobiledevice
  case $1 in
    openssl) echo "https://github.com/openssl/openssl.git openssl-3.5.9" ;;
    curl) echo "https://github.com/curl/curl.git curl-8_22_0" ;;
    libzip) echo "https://github.com/nih-at/libzip.git v1.11.4" ;;
    libusb) echo "https://github.com/libusb/libusb.git abba63ed3cad642cc2540ad407b5304109c0ca45" ;;
    libplist) echo "$L/libplist.git fe3dc34dc3484006e12b403f7ceb06f0ad40b6f4" ;;
    libimobiledevice-glue) echo "$L/libimobiledevice-glue.git 10ddafa16458a012bcbd3e83a6ab36a032dc84d8" ;;
    libusbmuxd) echo "$L/libusbmuxd.git 93eb168bf6b07472d17781328c21df0c60300524" ;;
    libtatsu) echo "$L/libtatsu.git e7d6ad13ef928aa609d0ccdfc586f7d6e8e049bf" ;;
    libimobiledevice) echo "$L/libimobiledevice.git fa0f79190142bc309307967c058f89c1b36eb6b8" ;;
    libirecovery) echo "$L/libirecovery.git d767ca577ad4bc365570a7ef079c8d9a8ab03baa" ;;
    usbmuxd) echo "$L/usbmuxd.git 3ded00c9985a5108cfc7591a309f9a23d57a8cba" ;;
    idevicerestore) echo "$L/idevicerestore.git ed14f0693d80947f539c2a7597999fb90ee1dcf9" ;;
    *) echo "unknown repo: $1" >&2; exit 1 ;;
  esac
}

step() { echo; echo "==> $*"; }
done_marker() { [[ -f "$WORK/.done-$1" ]]; }
mark_done() { touch "$WORK/.done-$1"; }

fetch() {
  local name=$1 url ref
  read -r url ref <<<"$(repo "$name")"
  if [[ ! -d "$SRC/$name/.git" ]]; then
    step "Fetching $name ($ref)"
    git init -q "$SRC/$name"
    git -C "$SRC/$name" fetch -q --depth 1 "$url" "$ref"
    git -C "$SRC/$name" checkout -q FETCH_HEAD
  fi
}

apply_patch() {  # apply_patch <repo dir> <patch>; skips it if already applied
  if git -C "$1" apply --check "$2" 2>/dev/null; then
    git -C "$1" apply "$2"
  elif ! git -C "$1" apply --reverse --check "$2" 2>/dev/null; then
    echo "Patch $(basename "$2") doesn't apply to $1" >&2
    exit 1
  fi
}

autotools() {  # autotools <name> [configure args...]
  local name=$1; shift
  done_marker "$name" && return
  fetch "$name"
  step "Building $name"
  cd "$SRC/$name"
  NOCONFIGURE=1 ./autogen.sh >/dev/null 2>&1 || autoreconf -fi
  ./configure --host=$HOST --prefix="$PREFIX" --enable-static --disable-shared "$@"
  make -j"$JOBS"
  make install
  mark_done "$name"
}

configure_only() {  # configure_only <name> [configure args...]; sources are compiled below
  local name=$1; shift
  done_marker "$name" && return
  fetch "$name"
  step "Configuring $name"
  cd "$SRC/$name"
  NOCONFIGURE=1 ./autogen.sh >/dev/null 2>&1 || autoreconf -fi
  ./configure --host=$HOST --prefix="$PREFIX" "$@"
  mark_done "$name"
}

mkdir -p "$SRC" "$PREFIX/lib/pkgconfig" "$OBJ" "$OUT"

# On Android, pthread and rt live in libc; some configure scripts still look for -lpthread/-lrt
for l in pthread rt; do
  [[ -f "$PREFIX/lib/lib$l.a" ]] || "$AR" rcs "$PREFIX/lib/lib$l.a"
done
# zlib comes with the NDK sysroot, but without a .pc file
cat > "$PREFIX/lib/pkgconfig/zlib.pc" <<'EOF'
Name: zlib
Description: zlib from the Android NDK
Version: 1.3.1
Libs: -lz
Cflags:
EOF

# ---------------------------------------------------------------- OpenSSL
if ! done_marker openssl; then
  fetch openssl
  step "Building OpenSSL"
  cd "$SRC/openssl"
  ./Configure android-arm64 -D__ANDROID_API__=$API no-shared no-tests no-docs no-apps \
    --prefix="$PREFIX" --libdir=lib
  make -j"$JOBS" build_libs
  make install_dev
  mark_done openssl
fi

# ---------------------------------------------------------------- curl
# No built-in CA bundle: OpenSSL honours SSL_CERT_FILE, which the engine points at cacert.pem
autotools curl --with-openssl="$PREFIX" --with-zlib --without-ca-bundle --without-ca-path \
  --with-ca-fallback --without-libpsl --without-brotli --without-zstd --without-nghttp2 \
  --without-libidn2 --without-librtmp --without-libssh2 --disable-ldap --disable-ldaps \
  --disable-manual --disable-docs --disable-dict --disable-gopher --disable-imap \
  --disable-mqtt --disable-pop3 --disable-rtsp --disable-smtp --disable-telnet \
  --disable-tftp --disable-smb --disable-ftp --disable-file

# ---------------------------------------------------------------- libzip
if ! done_marker libzip; then
  fetch libzip
  step "Building libzip"
  cmake -S "$SRC/libzip" -B "$SRC/libzip/out" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DENABLE_BZIP2=OFF -DENABLE_LZMA=OFF -DENABLE_ZSTD=OFF -DENABLE_OPENSSL=OFF \
    -DENABLE_GNUTLS=OFF -DENABLE_MBEDTLS=OFF -DENABLE_COMMONCRYPTO=OFF -DENABLE_WINDOWS_CRYPTO=OFF \
    -DBUILD_TOOLS=OFF -DBUILD_REGRESS=OFF -DBUILD_OSSFUZZ=OFF -DBUILD_EXAMPLES=OFF -DBUILD_DOC=OFF
  cmake --build "$SRC/libzip/out"
  cmake --install "$SRC/libzip/out"
  mark_done libzip
fi

# ---------------------------------------------------------------- libusb (patched)
if ! done_marker libusb; then
  fetch libusb
  step "Building libusb with the Android patch"
  apply_patch "$SRC/libusb" "$HERE/patches/libusb-android-inject.patch"
  cd "$SRC/libusb"
  ./bootstrap.sh >/dev/null 2>&1 || autoreconf -fi
  CFLAGS="$CFLAGS -DLIBUSB_ANDROID_INJECT" ./configure --host=$HOST --prefix="$PREFIX" \
    --enable-static --disable-shared --disable-udev --disable-examples-build --disable-tests-build
  make -j"$JOBS"
  make install
  mark_done libusb
fi

# ---------------------------------------------------------------- libimobiledevice stack
autotools libplist --without-cython --without-tools --without-tests
autotools libimobiledevice-glue
autotools libusbmuxd --without-inotify
autotools libtatsu
autotools libimobiledevice --without-cython --with-openssl
autotools libirecovery --without-tools --without-udev

# ---------------------------------------------------------------- usbmuxd and idevicerestore
configure_only usbmuxd --without-preflight --without-systemd --with-udevrulesdir=no
configure_only idevicerestore

# usbmuxd runs as a thread inside the app: no signal handlers (they clash with ART's) and
# no unmasking of signals in ppoll (a SIGQUIT would otherwise kill the app).
cd "$SRC/usbmuxd/src"
if ! grep -q "DFU_ANDROID" main.c; then
  perl -0pi -e 's/\n\tset_signal_handlers\(\);/\n\t\/\* DFU_ANDROID: signal handlers disabled \*\//' main.c
  perl -0pi -e 's/sigemptyset\(&empty_sigset\); \/\/ unmask all signals/pthread_sigmask(SIG_SETMASK, NULL, &empty_sigset); \/\/ DFU_ANDROID: keep current mask/' main.c
  grep -q "DFU_ANDROID: signal handlers disabled" main.c && grep -q "DFU_ANDROID: keep current mask" main.c \
    || { echo "Couldn't patch usbmuxd/src/main.c" >&2; exit 1; }
fi

# idevicerestore: on Android every time the Mac re-enumerates the user may have to accept a
# USB permission prompt, so the reconnect timeouts (10–60 s) are raised to 3 minutes.
apply_patch "$SRC/idevicerestore" "$HERE/patches/idevicerestore-android-timeouts.patch"
# 2026 款 Mac（A18 Pro，如 Mac17,5 "Neo"）在 iBSS 之后不重新枚举 USB，恢复模式改走
# KIS/Debug USB 的 RSM 隧道——需要 libirecovery 的 kis_watch 轮询（2529f28，已随
# d767ca5 pin 引入）才能看到模式切换。iBSS 后设备短暂转换期间 irecv 打开可能失败，
# 而 irecv_open_with_ecid_and_attempts 在失败重试时会对同一指针 free 两次（直接崩溃），
# 这里改由 dfu.c 驱动重试并清空指针（补丁移植自 Apache-2.0 的 restorekit）。
apply_patch "$SRC/idevicerestore" "$HERE/patches/idevicerestore-dfu-open-retry.patch"
grep -q "DFU_ANDROID: KIS" "$SRC/idevicerestore/src/dfu.c" \
  || { echo "Couldn't patch idevicerestore" >&2; exit 1; }
grep -q "dfu_open_with_ecid_retry" "$SRC/idevicerestore/src/dfu.c" \
  || { echo "Couldn't patch idevicerestore" >&2; exit 1; }

LIBS_COMMON=(-limobiledevice-glue-1.0 -lplist-2.0)

# ---------------------------------------------------------------- libusb1.so
step "Linking libusb1.so"
"$CC" -shared -Wl,--no-undefined -o "$OUT/libusb1.so" -Wl,-soname,libusb1.so \
  -Wl,--whole-archive "$PREFIX/lib/libusb-1.0.a" -Wl,--no-whole-archive -llog

# ---------------------------------------------------------------- libusbmuxdd.so
step "Building usbmuxd as a library"
rm -rf "$OBJ/usbmuxd" && mkdir -p "$OBJ/usbmuxd"
for f in "$SRC"/usbmuxd/src/*.c; do
  "$CC" $CFLAGS $CPPFLAGS -DHAVE_CONFIG_H -Dmain=usbmuxd_main -I"$SRC/usbmuxd" -I"$SRC/usbmuxd/src" \
    -I"$PREFIX/include/libusb-1.0" -c "$f" -o "$OBJ/usbmuxd/$(basename "${f%.c}").o"
done
cat > "$OBJ/usbmuxd.map" <<'EOF'
{ global: usbmuxd_main; local: *; };
EOF
"$CC" -shared -Wl,--no-undefined -o "$OUT/libusbmuxdd.so" -Wl,-soname,libusbmuxdd.so "$OBJ"/usbmuxd/*.o \
  -Wl,--version-script="$OBJ/usbmuxd.map" -Wl,--gc-sections -Wl,--exclude-libs,ALL \
  $LDFLAGS "${LIBS_COMMON[@]}" -L"$OUT" -lusb1 -lm -llog

# ---------------------------------------------------------------- libdfuengine.so
step "Building idevicerestore + JNI engine"
rm -rf "$OBJ/idr" && mkdir -p "$OBJ/idr"
for f in "$SRC"/idevicerestore/src/*.c; do
  "$CC" $CFLAGS $CPPFLAGS -DHAVE_CONFIG_H -Dmain=idevicerestore_main -I"$SRC/idevicerestore" \
    -I"$SRC/idevicerestore/src" -fvisibility=hidden -c "$f" -o "$OBJ/idr/$(basename "${f%.c}").o"
done
cp "$HERE/engine/dfuengine.c" "$OBJ/dfuengine.c"
"$CC" $CFLAGS $CPPFLAGS -I"$SRC/idevicerestore/src" -I"$SRC/idevicerestore" -DHAVE_CONFIG_H \
  -fvisibility=hidden -c "$OBJ/dfuengine.c" -o "$OBJ/dfuengine.o"
"$CC" -shared -Wl,--no-undefined -o "$OUT/libdfuengine.so" -Wl,-soname,libdfuengine.so \
  "$OBJ/dfuengine.o" "$OBJ"/idr/*.o -Wl,--gc-sections -Wl,--exclude-libs,ALL \
  $LDFLAGS -lirecovery-1.0 -limobiledevice-1.0 -lusbmuxd-2.0 -ltatsu "${LIBS_COMMON[@]}" \
  -lzip -lcurl -lssl -lcrypto -lz -L"$OUT" -lusb1 -lusbmuxdd -lm -ldl -llog

"$STRIP" --strip-unneeded "$OUT"/*.so

# ---------------------------------------------------------------- CA certificates
CA="$APP_DIR/src/main/assets/cacert.pem"
if [[ ! -f "$CA" ]]; then
  step "Downloading cacert.pem (Mozilla root certificates, for HTTPS)"
  mkdir -p "$(dirname "$CA")"
  curl -fsSL https://curl.se/ca/cacert.pem -o "$CA"
fi

step "Done:"
ls -lh "$OUT"
