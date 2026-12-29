#!/bin/sh
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT HUP INT TERM
javac -encoding UTF-8 -d "$out" \
  "$root/app/java/io/github/aaron_gh/guestdroid/GpuExtensionCheck.java" \
  "$root/tests/GpuExtensionCheckTest.java"
java -cp "$out" io.github.aaron_gh.guestdroid.GpuExtensionCheckTest
