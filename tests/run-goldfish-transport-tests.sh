#!/bin/sh
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
sh "$root/native/goldfish/build.sh"
