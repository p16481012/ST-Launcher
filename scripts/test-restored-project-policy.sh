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
launcher_pinned_npm_policy "$fixture"
printf '# user edit\n' >> "$fixture/.npmrc"
if launcher_pinned_npm_policy "$fixture"; then echo 'misattributed a user change' >&2; exit 1; fi
sanitize_imported_git "$fixture"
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
# Reviewed 1.18.0 must not be dirty, but do not materialize untrusted .npmrc contents.
printf '%s\n' 'ignore-scripts=true' 'min-release-age=7' > "$fixture/.npmrc"
git -C "$fixture" add -- .npmrc
git -C "$fixture" -c user.name=test -c user.email=test@example.invalid commit -qm old-official-policy
printf 'arbitrary-setting=true\n' > "$fixture/.npmrc"
sanitize_imported_git "$fixture"
[[ "$(git -C "$fixture" hash-object --no-filters .npmrc)" == 2143f3df2fc935fce293d1ee5b3c073fd187e135 ]]
[[ -z "$(git -C "$fixture" status --porcelain -- .npmrc)" ]]
[[ "$(git -C "$fixture" config --local --get stlauncher.legacyNpmPolicy)" == 1 ]]
if launcher_pinned_npm_policy "$fixture"; then exit 1; fi

# Missing Git, broken HEAD or a missing tree is not corrupt user data. Strict
# (full install) checks still fail, and file type checks precede the Git probe.
mkdir -p "$scratch/without-git" "$scratch/no-marker" "$(dirname "$LOG_FILE")"
restore_data_placeholder "$scratch/without-git" "$scratch/no-marker" data-only
cp -a "$fixture" "$scratch/bad-head"
git -C "$scratch/bad-head" symbolic-ref HEAD refs/heads/fixture-missing-branch
cp -a "$fixture" "$scratch/bad-tree"
tree="$(git -C "$scratch/bad-tree" rev-parse 'HEAD^{tree}')"
rm -- "$scratch/bad-tree/.git/objects/${tree:0:2}/${tree:2}"
for broken in "$scratch/bad-head" "$scratch/bad-tree"; do
    restore_data_placeholder "$broken" "$scratch/no-marker" data-only
    [[ ! -e "$scratch/no-marker/.gitkeep" ]]
    if restore_data_placeholder "$broken" "$scratch/no-marker"; then exit 1; fi
    mkdir "$scratch/no-marker/.gitkeep"
    if restore_data_placeholder "$broken" "$scratch/no-marker" data-only; then exit 1; fi
    rmdir "$scratch/no-marker/.gitkeep"
done
if [[ "$OSTYPE" != msys* ]]; then
    ln -s "$scratch/no-marker" "$scratch/data-link"
    if restore_data_placeholder "$scratch/bad-head" "$scratch/data-link" data-only; then exit 1; fi
    ln -s "$scratch/absent" "$scratch/no-marker/.gitkeep"
    if restore_data_placeholder "$scratch/bad-head" "$scratch/no-marker" data-only; then exit 1; fi
fi
# Older versions without a tracked policy must not acquire an arbitrary supplied setting.
git -C "$fixture" rm -q .npmrc data/.gitkeep
git -C "$fixture" -c user.name=test -c user.email=test@example.invalid commit -qm old-version
printf 'unsafe=true\n' > "$fixture/.npmrc"; mkdir -p "$fixture/data"
sanitize_imported_git "$fixture"
[[ ! -e "$fixture/.npmrc" && ! -e "$fixture/data/.gitkeep" ]]
echo 'PASS: pinned npm protections restored, untrusted npm options discarded, only tracked empty data marker recreated'
