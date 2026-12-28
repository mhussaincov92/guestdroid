#!/bin/sh
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT HUP INT TERM
javac -encoding UTF-8 -d "$out" \
  "$root/app/java/io/github/aaron_gh/guestdroid/GuestDataBackup.java" \
  "$root/app/java/io/github/aaron_gh/guestdroid/GuestDisplayProfile.java" \
  "$root/tests/GuestDataBackupTest.java" \
  "$root/tests/GuestDisplayProfileTest.java"
java -cp "$out" io.github.aaron_gh.guestdroid.GuestDataBackupTest
java -cp "$out" io.github.aaron_gh.guestdroid.GuestDisplayProfileTest
