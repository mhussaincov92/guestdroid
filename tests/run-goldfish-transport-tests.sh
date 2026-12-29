#!/bin/sh
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
"$root/native/goldfish/build.sh"
