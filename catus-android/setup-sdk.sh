#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

if [[ "$(uname -s)" != Darwin ]]; then
  printf 'This setup script requires macOS.\n' >&2
  exit 1
fi

tools_dir="$PWD/../.tools"
sdk="${ANDROID_HOME:-$tools_dir/sdk}"
platform="platforms/android-36"
build_tools="build-tools/36.0.0"

package_ready() {
  local package="$1" directory="$2"
  case "$package" in
    "$platform")
      [[ -s "$directory/android.jar" && -f "$directory/source.properties" ]] &&
        grep -Fxq 'AndroidVersion.ApiLevel=36' "$directory/source.properties" &&
        grep -Fxq 'Pkg.Revision=2' "$directory/source.properties"
      ;;
    "$build_tools")
      [[ -x "$directory/aapt2" && -x "$directory/apksigner" &&
         -x "$directory/d8" && -x "$directory/zipalign" &&
         -s "$directory/core-lambda-stubs.jar" && -f "$directory/source.properties" ]] &&
        grep -Fxq 'Pkg.Revision=36.0.0' "$directory/source.properties"
      ;;
  esac
}

check_existing_package() {
  local package="$1" destination="$sdk/$1"
  if [[ -e "$destination" || -L "$destination" ]]; then
    if ! package_ready "$package" "$destination"; then
      printf 'Existing SDK package is incomplete or has a different revision: %s\n' "$destination" >&2
      exit 1
    fi
  fi
}

check_existing_package "$platform"
check_existing_package "$build_tools"
mkdir -p "$tools_dir/home"
if package_ready "$platform" "$sdk/$platform" && package_ready "$build_tools" "$sdk/$build_tools"; then
  printf 'Android SDK Platform 36 and Build-Tools 36.0.0 are already installed in %s\n' "$sdk"
  exit 0
fi

mkdir -p "$sdk"
lock="$sdk/.catus-sdk-setup.lock"
if ! mkdir "$lock" 2>/dev/null; then
  printf 'Could not acquire the SDK setup lock: %s\n' "$lock" >&2
  exit 1
fi

staging=
cleanup() {
  if [[ -n "$staging" ]]; then
    rm -rf "$staging"
  fi
  rmdir "$lock"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

check_existing_package "$platform"
check_existing_package "$build_tools"
staging=$(mktemp -d "$sdk/.catus-sdk.XXXXXXXX")

install_package() {
  local package="$1" archive_name="$2" archive_root="$3" checksum="$4"
  local archive="$tools_dir/$archive_name" destination="$sdk/$package"
  local unpacked="$staging/${package##*/}"
  if package_ready "$package" "$destination"; then
    printf 'Already installed: %s\n' "$destination"
    return
  fi

  if [[ ! -f "$archive" ]]; then
    archive="$staging/$archive_name"
    curl --fail --location --proto '=https' --proto-redir '=https' --retry 3 \
      --output "$archive" "https://dl.google.com/android/repository/$archive_name"
  fi
  local actual
  actual=$(shasum -a 256 < "$archive")
  if [[ "${actual%% *}" != "$checksum" ]]; then
    printf 'SHA-256 verification failed: %s\n' "$archive" >&2
    exit 1
  fi

  unzip -q "$archive" -d "$unpacked"
  if ! package_ready "$package" "$unpacked/$archive_root"; then
    printf 'SDK archive is missing required files: %s\n' "$archive_name" >&2
    exit 1
  fi

  local destination_parent="${destination%/*}" destination_name="${destination##*/}"
  if [[ "$archive_root" != "$destination_name" ]]; then
    mv "$unpacked/$archive_root" "$unpacked/$destination_name"
  fi
  mkdir -p "$destination_parent"
  check_existing_package "$package"
  if [[ ! -e "$destination" ]]; then
    mv -n "$unpacked/$destination_name" "$destination_parent/"
    check_existing_package "$package"
    printf 'Installed: %s\n' "$destination"
  fi
}

install_package "$platform" platform-36_r02.zip android-36 \
  37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e
install_package "$build_tools" build-tools_r36_macosx.zip android-16 \
  04e7f3a72044de4926fa038fa0e251a37bba1e1c3fb8beab6f8401bfd9eb4bf3
