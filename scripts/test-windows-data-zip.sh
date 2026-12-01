#!/usr/bin/env bash
# Exercise the actual documented Windows command, without user files or Termux.
set -Eeuo pipefail
[[ "$OSTYPE" == msys* ]] || { echo 'SKIP: real Windows ZIP writers require Windows'; exit 0; }
repo="$(cd "$(dirname "$0")/.." && pwd)"
scratch="$(mktemp -d "${TMPDIR:-/tmp}/st-windows-data-zip.XXXXXXXX")"
trap 'case "$scratch" in */st-windows-data-zip.*) rm -rf -- "$scratch";; esac' EXIT
export ST_HOME="$scratch/install" ST_LAUNCHER_HOME="$scratch/manager" ST_DOWNLOAD_DIR="$scratch/download"
source "$repo/app/src/main/assets/manager.sh"
mkdir -p "$scratch/data/default-user" "$scratch/decoded"
cd "$scratch"
for kind in windows-codepage windows-separator; do
    node "$repo/scripts/zip-safety-fixture.cjs" "$kind" "$scratch/$kind.zip"
    rc=0
    validate_restore_archive "$scratch/$kind.zip" "$scratch/$kind.index" > "$scratch/$kind.txt" 2>&1 || rc=$?
    [[ "$rc" == 23 && ! -e "$scratch/$kind.index" ]]
    grep -Fq 'tar.exe -a -cf ST-data-new.zip --options zip:hdrcharset=UTF-8 data' "$scratch/$kind.txt"
done
printf 'hello\n' > data/default-user/한글.txt
windows="$(cygpath -u "$SYSTEMROOT")/System32"
"$windows/tar.exe" -a -cf ST-data-new.zip --options zip:hdrcharset=UTF-8 data
validate_restore_archive "$scratch/ST-data-new.zip" "$scratch/index.json" > /dev/null
measured_archive 'fixture' 'fixture' extract "$scratch/ST-data-new.zip" "$scratch/decoded" "$scratch/index.json"
cmp data/default-user/한글.txt decoded/data/default-user/한글.txt
"$windows/WindowsPowerShell/v1.0/powershell.exe" -NoProfile -NonInteractive -Command \
    'Compress-Archive -Path data -DestinationPath ps5.zip -ErrorAction Stop'
rc=0
validate_restore_archive "$scratch/ps5.zip" > "$scratch/ps5.txt" 2>&1 || rc=$?
case "$rc" in
    0) echo 'PowerShell writer used supported path separators.' ;;
    23) grep -Fq 'tar.exe -a -cf ST-data-new.zip --options zip:hdrcharset=UTF-8 data' "$scratch/ps5.txt" ;;
    *) cat "$scratch/ps5.txt"; exit 1 ;;
esac
echo "PASS: Windows UTF-8 repack yields an identical Korean path/content; PowerShell ZIP result $rc"
