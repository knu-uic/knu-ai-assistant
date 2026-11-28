#!/usr/bin/env bash
set -euo pipefail

dmg="$1"
destination="$2"
part_size="${3:-1992294400}"
filename="${dmg##*/}"

mkdir -p "$destination"
size="$(wc -c < "$dmg")"
if (( size < 2147483648 && size <= part_size )); then
  cp "$dmg" "$destination/$filename"
else
  split -a 3 -d -b "$part_size" "$dmg" "$destination/$filename.part-"
  (
    cd "$(dirname "$dmg")"
    shasum -a 256 "$filename"
  ) > "$destination/$filename.sha256"
fi
