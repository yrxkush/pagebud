#!/bin/bash
set -Eeuo pipefail
trap 'printf "Build stopped at line %d: %s failed.\n" "$LINENO" "$BASH_COMMAND" >&2' ERR

fail() { printf 'Build stopped: %s\n' "$*" >&2; exit 1; }

cd "$(dirname "$0")/.."
repo=$(pwd -P)

install_cask() {
    command -v brew >/dev/null || fail "Homebrew is required to install $1."
    brew install --cask "$1"
}

is_jdk17() {
    [[ -x "$1/bin/javac" && -x "$1/bin/java" && -f "$1/release" ]] &&
        grep -Eq '^JAVA_VERSION="17([.+-]|")' "$1/release"
}

jdk=$(/usr/libexec/java_home -v 17 2>/dev/null || true)
if [[ -n "${JAVA_HOME:-}" ]] && is_jdk17 "$JAVA_HOME"; then
    jdk=$JAVA_HOME
elif ! is_jdk17 "$jdk"; then
    install_cask temurin@17
    jdk=$(/usr/libexec/java_home -v 17)
fi
is_jdk17 "$jdk" || fail "Could not locate a working JDK 17."
export JAVA_HOME="$jdk"
export PATH="$JAVA_HOME/bin:$PATH"

brew_sdk=
if command -v brew >/dev/null; then
    brew_sdk="$(brew --prefix)/share/android-commandlinetools"
fi
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [[ -z "$sdk" ]]; then
    sdk="$HOME/Library/Android/sdk"
    if [[ ! -d "$sdk" && -n "$brew_sdk" && -d "$brew_sdk" ]]; then
        sdk=$brew_sdk
    fi
fi
mkdir -p "$sdk"
sdk=$(cd "$sdk" && pwd -P)
export ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk"

find_manager() {
    local root candidate
    for root in "$sdk" "$HOME/Library/Android/sdk" "$brew_sdk"; do
        [[ -n "$root" ]] || continue
        for candidate in "$root"/cmdline-tools/{latest,*,}/bin/sdkmanager; do
            if [[ -x "$candidate" ]]; then printf '%s\n' "$candidate"; return; fi
        done
    done
    command -v sdkmanager
}

if ! manager=$(find_manager); then
    install_cask android-commandlinetools
    brew_sdk="$(brew --prefix)/share/android-commandlinetools"
    manager=$(find_manager) || fail "Could not locate sdkmanager after installation."
fi

packages=()
[[ -f "$sdk/platforms/android-35/android.jar" ]] || packages+=('platforms;android-35')
[[ -x "$sdk/build-tools/35.0.0/aapt2" && -x "$sdk/build-tools/35.0.0/apksigner" ]] ||
    packages+=('build-tools;35.0.0')
if (( ${#packages[@]} )); then
    "$manager" --sdk_root="$sdk" "${packages[@]}"
fi
[[ -f "$sdk/platforms/android-35/android.jar" && -x "$sdk/build-tools/35.0.0/aapt2" &&
   -x "$sdk/build-tools/35.0.0/apksigner" ]] || fail "Required SDK packages are missing. Check the SDK license prompts."

# Preserve unrelated properties. Escape the SDK path for Java properties syntax.
properties_tmp=$(mktemp "$repo/.local-properties.XXXXXX")
trap 'rm -f "$properties_tmp"' EXIT
if [[ -f local.properties ]]; then
    awk '!/^[[:space:]]*sdk[.]dir([[:space:]]|=|:|$)/' local.properties > "$properties_tmp"
fi
printf 'sdk.dir=%s\n' "${sdk//\\/\\\\}" >> "$properties_tmp"
mv -f "$properties_tmp" local.properties

# Install SDK packages explicitly above. Disable automatic SDK downloads during the build.
./gradlew --no-daemon :app:assembleDebug -Pandroid.builder.sdkDownload=false
apk="$repo/app/build/outputs/apk/debug/app-debug.apk"
[[ -s "$apk" ]] || fail "Gradle produced no debug APK at $apk."
version=$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' app/build.gradle.kts)
[[ "$version" =~ ^[a-zA-Z0-9._+-]+$ ]] || fail "Expected one literal versionName suitable for an APK filename."

mkdir -p "$repo/builds"
base="$repo/builds/Pagebud-v${version}-debug"
# Publish a complete copy atomically. A hard link fails if the destination exists.
copy_tmp=$(mktemp "$repo/builds/.apk.XXXXXX")
trap 'rm -f "$copy_tmp"' EXIT
cp "$apk" "$copy_tmp"
dest="$base.apk"
stamp=$(date +%Y%m%d-%H%M%S)
i=0
while ! ln -h "$copy_tmp" "$dest"; do
    [[ -e "$dest" || -L "$dest" ]] || fail "Could not publish $dest."
    (( i += 1 ))
    if (( i == 1 )); then dest="$base-$stamp.apk"; else dest="$base-$stamp-$i.apk"; fi
done
printf '%s\n' "$dest"
