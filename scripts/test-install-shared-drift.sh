#!/usr/bin/env bash
set -Eeuo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TEST_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/st-import-drift.XXXXXXXX")"
cleanup() { case "$TEST_ROOT" in "${TMPDIR:-/tmp}"/st-import-drift.*) rm -rf -- "$TEST_ROOT" ;; esac; }
trap cleanup EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }
native() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
source "$ROOT_DIR/scripts/install-import-fixture.sh"
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
mkdir -p "$TEST_ROOT/ranges/missing"
printf '{"name":"st-drift","version":"1.0.0","private":true}\n' > "$TEST_ROOT/ranges/missing/package.json"

run_case() (
    local kind="$1" old control
    setup_case "$kind"
    old="$TEST_ROOT/$kind/source/SillyTavern"
    control="$TEST_ROOT/$kind/control"
    mkdir -p "$control"
    make_install "$old"
    make_install "$ST_HOME"
    printf destination-original > "$ST_HOME/data/default-user/state.txt"
    printf before > "$old/data/default-user/a-first.txt"
    printf trigger > "$old/data/default-user/z-last.txt"
    if [[ "$kind" != *-private ]]; then shared_storage_root() { printf '%s' "$TEST_ROOT/$kind/source"; }; fi
    install_dependencies() { mkdir -p "$ST_HOME/node_modules"; }
    cancellation_requested() { [[ -f "$control/stop" ]]; }
    export DRIFT_SOURCE="$(native "$old")" DRIFT_CONTROL="$(native "$control")"
    export DRIFT_STAGE="${kind%%-*}" DRIFT_CHANGE="${kind#*-}"
    export NODE_OPTIONS="--require=\"$(native "$ROOT_DIR/scripts/install-drift-fixture.cjs")\""
    import_install "$(printf '%s' "$old" | base64 -w 0)" move replace
)

cases=(snapshot-time copy-time snapshot-body copy-body snapshot-members copy-members snapshot-identity copy-identity
       snapshot-always copy-always snapshot-private copy-private snapshot-early snapshot-cancel copy-cancel)
if (( $# )); then cases=("$@"); fi
for kind in "${cases[@]}"; do
    log="$TEST_ROOT/$kind.log"
    code=0; ( set -e; run_case "$kind" ) > "$log" 2>&1 || code=$?
    control="$TEST_ROOT/$kind/control"
    old="$TEST_ROOT/$kind/source/SillyTavern"
    dest="$TEST_ROOT/$kind/destination/data/default-user"
    trace="$control/trace"
    [[ -s "$control/injected" && -f "$trace" ]] || { cat "$log"; fail "$kind did not reach the injection"; }
    if [[ "$kind" == *-time ]]; then
        [[ "$code" == 0 ]] && grep -Fxq source_removed=1 "$log" && [[ ! -e "$old" ]] &&
            [[ "$(cat "$dest/a-first.txt")" == before && "$(cat "$dest/state.txt")" == before ]] ||
            { cat "$log"; fail "$kind did not safely import and move the unchanged original (exit $code)"; }
        [[ "$kind" != copy-time || "$(grep -cx 'copy:empty' "$trace")" == 2 ]] || fail 'copy retry did not start from an empty tree'
    else
        expected=53
        [[ "$kind" != copy-* ]] || expected=55
        [[ "$kind" != *-cancel ]] || expected=130
        [[ "$code" == "$expected" && -d "$old" && "$(cat "$dest/state.txt")" == destination-original ]] ||
            { cat "$log"; fail "$kind did not fail safely (expected $expected, got $code)"; }
        if [[ "$kind" == *-body ]]; then [[ "$(cat "$old/data/default-user/a-first.txt")" == edited ]] || fail 'source edit lost'; fi
        if [[ "$kind" == *-members ]]; then [[ -f "$old/data/default-user/new-member" ]] || fail 'new member lost'; fi
        if [[ "$kind" == *-private || "$kind" == *-early ]]; then
            [[ "$(grep -c "^${kind%%-*}" "$trace")" == 1 ]] || fail "$kind was retried"
        fi
        (( $(cat "$control/injected") <= 2 )) || fail "$kind kept retrying"
    fi
    if grep -Fxq 'copy:dirty' "$trace"; then fail "$kind reused partial output"; fi
    echo "PASS: $kind (exit $code)"
done
