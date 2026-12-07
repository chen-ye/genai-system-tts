#!/usr/bin/env bash
set -euo pipefail
umask 077

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
OP_ACCOUNT="${OP_ACCOUNT:-my.1password.com}"

tmp_dir="$(mktemp -d)"
cleanup() {
  rm -rf -- "$tmp_dir"
}
trap cleanup EXIT INT TERM

op read --account "$OP_ACCOUNT" --force --out-file "$tmp_dir/release.jks" \
  "op://Android Signing/genai-system-tts Android Keystore/Keystore/genai-system-tts-release.jks"
chmod 600 "$tmp_dir/release.jks"
export OPENCHAMBER_KEYSTORE_PATH="$tmp_dir/release.jks"

if [[ -z "${ANDROID_HOME:-}" && -d "$HOME/Library/Android/sdk" ]]; then
  export ANDROID_HOME="$HOME/Library/Android/sdk"
fi

gradle_args=()
has_java_home_arg=false
has_version_code_arg=false
for arg in "$@"; do
  if [[ "$arg" == -Dorg.gradle.java.home=* || "$arg" == "-Dorg.gradle.java.home" ]]; then
    has_java_home_arg=true
  fi
  if [[ "$arg" == -PversionCode=* || "$arg" == "-PversionCode" ]]; then
    has_version_code_arg=true
  fi
done

if [[ -z "${OPENCHAMBER_VERSION_CODE:-}" && "$has_version_code_arg" == false ]]; then
  if short_sha="$(git -C "$REPO_ROOT" rev-parse --short HEAD 2>/dev/null)"; then
    base_tag="$(git -C "$REPO_ROOT" tag --merged HEAD --sort=-v:refname 2>/dev/null | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1 || true)"
    if [[ -n "$base_tag" ]]; then
      base_ver="${base_tag#v}"
      commits_since="$(git -C "$REPO_ROOT" rev-list --count "${base_tag}..HEAD" 2>/dev/null || echo 0)"
    else
      base_ver="0.0.0"
      commits_since="$(git -C "$REPO_ROOT" rev-list --count HEAD 2>/dev/null || echo 0)"
    fi
    version_name="${base_ver}-dev.${commits_since}+${short_sha}-local"

    IFS=. read -r major minor patch <<< "$base_ver"
    offset=$(( 10#$commits_since > 999 ? 999 : 10#$commits_since ))
    version_code=$(( 10#$major * 10000000 + 10#$minor * 100000 + 10#$patch * 1000 + offset ))
    if (( version_code <= 0 )); then
      version_code=1
    fi
  else
    version_name="0.0.0-dev.0+unknown-local"
    version_code=1
  fi

  adb_bin=""
  if command -v adb >/dev/null 2>&1; then
    adb_bin="adb"
  elif [[ -n "${ANDROID_HOME:-}" && -x "$ANDROID_HOME/platform-tools/adb" ]]; then
    adb_bin="$ANDROID_HOME/platform-tools/adb"
  fi

  if [[ -n "$adb_bin" ]]; then
    adb_cmd=()
    if [[ -n "${ANDROID_SERIAL:-}" ]]; then
      adb_cmd=("$adb_bin" -s "$ANDROID_SERIAL")
    elif [[ "$("$adb_bin" get-state 2>/dev/null || true)" == "device" ]]; then
      adb_cmd=("$adb_bin")
    fi

    if [[ "${#adb_cmd[@]}" -gt 0 ]]; then
      dumpsys_out="$("${adb_cmd[@]}" shell dumpsys package io.github.chenye.genaitts 2>/dev/null || true)"
      installed_version_code="$(printf '%s\n' "$dumpsys_out" | sed -nE 's/.*versionCode=([0-9]+).*/\1/p' | head -n 1 || true)"
      if [[ "$installed_version_code" =~ ^[0-9]+$ ]] && (( 10#$installed_version_code > 10#$version_code )); then
        version_code=$(( 10#$installed_version_code ))
      fi
    fi
  fi

  export OPENCHAMBER_VERSION_CODE="$version_code"
  if [[ -z "${OPENCHAMBER_VERSION_NAME:-}" ]]; then
    export OPENCHAMBER_VERSION_NAME="$version_name"
  fi
fi

is_working_java() {
  local bin="$1"
  if [[ "$(uname -s)" == "Darwin" && "$bin" == "/usr/bin/java" ]]; then
    /usr/libexec/java_home >/dev/null 2>&1
    return $?
  fi
  "$bin" -version >/dev/null 2>&1
}

has_system_java=false
if [[ -n "${JAVA_HOME:-}" ]]; then
  if [[ "$(uname -s)" == "Darwin" && "${JAVA_HOME%/}" == "/usr" ]]; then
    unset JAVA_HOME
  elif [[ -x "${JAVA_HOME%/}/bin/java" ]] && is_working_java "${JAVA_HOME%/}/bin/java"; then
    has_system_java=true
  else
    unset JAVA_HOME
  fi
fi

if [[ "$has_system_java" == false ]]; then
  java_bin="$(command -v java 2>/dev/null || true)"
  if [[ -n "$java_bin" ]] && is_working_java "$java_bin"; then
    has_system_java=true
  fi
fi

if [[ "$(uname -s)" == "Darwin" && "$has_java_home_arg" == false && "$has_system_java" == false && -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]]; then
  export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
  gradle_args+=("-Dorg.gradle.java.home=$JAVA_HOME")
fi

if [[ "$#" -eq 0 ]]; then
  gradle_args+=("installDebug")
else
  gradle_args+=("$@")
fi

cd "$REPO_ROOT"
op run --account "$OP_ACCOUNT" --env-file="$REPO_ROOT/signing.env.op" -- \
  ./gradlew "${gradle_args[@]}" --console=plain
