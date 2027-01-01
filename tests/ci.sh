#!/bin/sh
# `make check` in parts, side by side: what CI runs (.github/workflows/build.yml).
# The lines are read out of the Makefile, so a line added there runs here too.
#   sh tests/ci.sh rest          all but the fuzz legs, in order
#   sh tests/ci.sh K N [JOBS]    every Nth fuzz leg from the Kth, JOBS at a time
# JS=path overrides ../microtone-taudplay.
set -e
cd "$(dirname "$0")/.."
JS=${JS:-../microtone-taudplay}
make tests
mkdir -p tests/out/ci
make -n check JS="$JS" > "tests/out/ci/check$1.sh"
if [ "$1" = rest ]; then
  grep -v 'tests/fuzz\.sh' "tests/out/ci/check$1.sh" > tests/out/ci/rest.sh
  exec sh -ex tests/out/ci/rest.sh
fi
grep 'tests/fuzz\.sh' "tests/out/ci/check$1.sh" | awk -v k="$1" -v n="$2" '(NR - 1) % n == k - 1 { print NR " " $0 }' > "tests/out/ci/legs$1.txt"
[ -s "tests/out/ci/legs$1.txt" ] || { echo "no fuzz legs"; exit 1; }
# Each leg writes to a folder of its own (OUT); its log is shown when it fails.
xargs -P "${3:-4}" -d '\n' -I{} sh -c '
  leg=${1%% *}; line=${1#* }; export OUT=tests/out/ci/leg$leg; mkdir -p "$OUT"
  if sh -c "$line" > "$OUT/log" 2>&1; then echo "ok   $(grep -c "100\.0000%" "$OUT/log") renders: $line"
  else cat "$OUT/log"; echo "FAIL $line"; exit 1; fi' sh {} < "tests/out/ci/legs$1.txt"
