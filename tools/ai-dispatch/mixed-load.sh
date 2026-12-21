#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 3 ] || [ -z "${ZG_AI_LOAD_CLASSPATH:-}" ]; then
  printf 'Usage: ZG_AI_LOAD_CLASSPATH=<production classes and dependency jars> bash %s EXTRA MINUTES REPEAT\n' "$0" >&2
  exit 2
fi

script_dir="$(cd "$(dirname "$0")" && pwd)"
classes="$(mktemp -d "${TMPDIR:-/tmp}/zg-mixed-load.XXXXXX")"
trap 'rm -r -- "$classes"' EXIT
javac --release 21 -cp "$ZG_AI_LOAD_CLASSPATH" -d "$classes" "$script_dir/MixedLoad.java"
java -Xmx160m -XX:ActiveProcessorCount=2 -cp "$classes:$ZG_AI_LOAD_CLASSPATH" MixedLoad "$@"
