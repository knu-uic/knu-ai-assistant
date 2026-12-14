#!/usr/bin/env bash
set -euo pipefail

tools="$GITHUB_WORKSPACE/server/api/tools"
data="$RUNNER_TEMP/knu-office"
version="$(node -p 'require(process.argv[1]).version' "$tools/managed_office_release.json")"
archive="$data/LibreOffice-$version.dmg"
python3 "$tools/managed_office.py" --download-archive "$archive"
python3 "$tools/managed_office.py" --data-root "$data" --archive "$archive"
office="$data/runtime/libreoffice/$version/LibreOffice.app/Contents"
printf 'OFFICE_EXECUTABLE=%s\nKNU_CI_OFFICE_ROOT=%s\nKNU_BUILD_OFFICE_DATA_ROOT=%s\nKNU_BUILD_OFFICE_ARCHIVE=%s\n' \
  "$office/MacOS/soffice" "$office" "$data" "$archive" >> "$GITHUB_ENV"
