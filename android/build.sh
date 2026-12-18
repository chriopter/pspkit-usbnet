#!/usr/bin/env bash
# The Android app, without Gradle: Rust library (cargo-ndk), Java (javac,
# d8), resources (aapt2), aligned and signed APK in dist/.
#
# Needs: JDK 17+, Android SDK with platforms;android-35, build-tools;35.0.0
# and ndk;27.2.12479018 (ANDROID_HOME, default ~/.local/share/android-sdk),
# cargo-ndk, rsvg-convert, zip. Signing key: KEYSTORE (default the debug key
# ~/.android/debug.keystore, password "android").
set -euo pipefail
cd "$(dirname "$0")"
if [ -n "${JAVA_HOME:-}" ]; then PATH=$JAVA_HOME/bin:$PATH; fi
here=$PWD
version=$(sed -n 's/^version = "\(.*\)"/\1/p' rust/Cargo.toml | head -1)
code=${VERSION_CODE:-$(date +%y%m%d%H)}
sdk=${ANDROID_HOME:-$HOME/.local/share/android-sdk}
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-$sdk/ndk/27.2.12479018}
bt=$sdk/build-tools/35.0.0
jar=$sdk/platforms/android-35/android.jar
keystore=${KEYSTORE:-$HOME/.android/debug.keystore}
out=build
rm -rf "$out"
mkdir -p "$out/lib" "$out/res/mipmap" "$out/gen/io/github/chriopter/usbnet" "$out/classes" "$out/dex"

# Native library, 64- and 32-bit ARM.
(cd rust && cargo ndk -t arm64-v8a -t armeabi-v7a -P 24 -o "$here/$out/lib" build --release)

# Resources: the icon from assets/icon.svg, the USB filter.
rsvg-convert -w 192 -h 192 --keep-aspect-ratio --background-color '#101418' \
    ../assets/icon.svg -o "$out/res/mipmap/icon.png"
mkdir -p "$out/res/mipmap-xxxhdpi"
mv "$out/res/mipmap/icon.png" "$out/res/mipmap-xxxhdpi/icon.png"
rmdir "$out/res/mipmap"
mkdir -p "$out/compiled"
"$bt/aapt2" compile -o "$out/compiled" res/xml/psp.xml
"$bt/aapt2" compile -o "$out/compiled" "$out/res/mipmap-xxxhdpi/icon.png"
"$bt/aapt2" link -o "$out/base.apk" -I "$jar" --manifest AndroidManifest.xml \
    --min-sdk-version 24 --target-sdk-version 35 \
    --version-code "$code" --version-name "$version" \
    "$out"/compiled/*.flat

# Java.
cat > "$out/gen/io/github/chriopter/usbnet/BuildConfig.java" <<EOF
package io.github.chriopter.usbnet;
final class BuildConfig { static final String VERSION = "$version"; }
EOF
javac --release 11 -classpath "$jar" -d "$out/classes" \
    java/io/github/chriopter/usbnet/*.java "$out"/gen/io/github/chriopter/usbnet/*.java
"$bt/d8" --release --min-api 24 --lib "$jar" --output "$out/dex" $(find "$out/classes" -name '*.class')

# Together: dex compressed, libraries stored (loaded from the APK directly).
cp "$out/base.apk" "$out/unaligned.apk"
(cd "$out/dex" && zip -q "$here/$out/unaligned.apk" classes.dex)
(cd "$out" && zip -q -0 -r unaligned.apk lib)
"$bt/zipalign" -f -P 16 4 "$out/unaligned.apk" "$out/aligned.apk"
mkdir -p ../dist
apk=../dist/pspkit-usbnet-android-$version.apk
"$bt/apksigner" sign --ks "$keystore" --ks-pass "pass:${KEYSTORE_PASS:-android}" \
    --out "$apk" "$out/aligned.apk"
"$bt/apksigner" verify "$apk"
ls -l "$apk"
