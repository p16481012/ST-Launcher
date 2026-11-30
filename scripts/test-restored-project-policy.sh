#!/usr/bin/env bash
# Only private, disposable directories; never use an incoming .npmrc as a policy source.
set -Eeuo pipefail
repo="$(cd "$(dirname "$0")/.." && pwd)"
scratch="$(mktemp -d "${TMPDIR:-/tmp}/st-project-policy.XXXXXXXX")"
trap 'case "$scratch" in */st-project-policy.*) rm -rf -- "$scratch";; esac' EXIT
export ST_HOME="$scratch/st" ST_LAUNCHER_HOME="$scratch/manager" ST_DOWNLOAD_DIR="$scratch/download"
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
source "$repo/app/src/main/assets/manager.sh"
fixture="$scratch/import"
mkdir -p "$fixture/data" "$scratch/partial-data"
git init -q "$fixture"
git -C "$fixture" config core.autocrlf false
printf 'registry=https://do-not-use.example.invalid/\nignore-scripts=false\n' > "$fixture/.npmrc"
: > "$fixture/data/.gitkeep"
git -C "$fixture" add -- .npmrc data/.gitkeep
git -C "$fixture" -c user.name=test -c user.email=test@example.invalid commit -qm fixture
rm -- "$fixture/data/.gitkeep"
sanitize_imported_git "$fixture"
[[ "$(git -C "$fixture" hash-object --no-filters .npmrc)" == a33f427f807116f2acb0aca27a7bccb4cda127b2 ]]
[[ -f "$fixture/data/.gitkeep" && ! -s "$fixture/data/.gitkeep" ]]
# Repeated sanitization, including the version-change second pass, is idempotent.
git -C "$fixture" -c core.autocrlf=false add -- .npmrc
git -C "$fixture" -c user.name=test -c user.email=test@example.invalid commit -qm official-policy
sanitize_imported_git "$fixture"
[[ -z "$(git -C "$fixture" status --porcelain -- .npmrc data/.gitkeep)" ]]
restore_data_placeholder "$fixture" "$scratch/partial-data"
[[ -f "$scratch/partial-data/.gitkeep" && ! -s "$scratch/partial-data/.gitkeep" ]]
printf 'retain\n' > "$scratch/partial-data/.gitkeep"
restore_data_placeholder "$fixture" "$scratch/partial-data"
[[ "$(cat "$scratch/partial-data/.gitkeep")" == retain ]]
# Older versions without a tracked policy must not acquire an arbitrary supplied setting.
git -C "$fixture" rm -q .npmrc data/.gitkeep
git -C "$fixture" -c user.name=test -c user.email=test@example.invalid commit -qm old-version
printf 'unsafe=true\n' > "$fixture/.npmrc"; mkdir -p "$fixture/data"
sanitize_imported_git "$fixture"
[[ ! -e "$fixture/.npmrc" && ! -e "$fixture/data/.gitkeep" ]]
echo 'PASS: pinned npm protections restored, untrusted npm options discarded, only tracked empty data marker recreated'
