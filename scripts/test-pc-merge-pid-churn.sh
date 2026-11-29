#!/usr/bin/env bash
# Real Linux process lifetimes, limited to children this test starts. No /proc
# enumeration, no captured environments, and no identifiers in the output.
set -Eeuo pipefail
if [[ "$OSTYPE" != linux* ]]; then echo 'SKIP: real process churn requires Linux /proc'; exit 0; fi
if [[ "${1:-}" != --bounded ]]; then exec timeout -k 2s 40s bash "$0" --bounded; fi
assets="$(cd "$(dirname "$0")/../app/src/main/assets" && pwd)"
box="$(mktemp -d "${TMPDIR:-/tmp}/st-pc-churn.XXXXXXXX")"
cleanup() {
    if [[ -n "${child_fd:-}" ]]; then printf 'end\n' >&"$child_fd" || :; fi
    if [[ -n "${writer_fd:-}" ]]; then printf 'end\n' >&"$writer_fd" || :; fi
    wait || :
    case "$box" in */st-pc-churn.*) rm -rf -- "$box";; esac
}
trap cleanup EXIT
export ST_HOME="$box/install" ST_LAUNCHER_HOME="$box/launcher" ST_DOWNLOAD_DIR="$box/downloads"
source "$assets/manager.sh"
mkfifo "$box/ready" "$box/writer" "$box/child"
exec {ready_fd}<>"$box/ready" {writer_fd}<>"$box/writer" {child_fd}<>"$box/child"
own="$(id -u)"; earliest="$(process_start_ticks "$$")"
t="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
[[ "$t" =~ ^[0-9a-f]{32}$ && "$earliest" =~ ^[1-9][0-9]*$ ]]
declare -A tokens=(["$t"]=1) termux_ancestors=()
# The acknowledgement is emitted after exec, so a live writer must have the
# fixture token in its initial environment. Parent and children never exchange PIDs.
job='printf "ready\n"; IFS= read -r -t 35 release'
ready() { local reply; IFS= read -r -t 3 reply <&"$ready_fd" && [[ "$reply" == ready ]]; }
reaped_quiet() {
    # Never examine an unrelated replacement. PID reuse is separately exercised
    # with controlled stat/environment snapshots in test-transaction-pid-race.sh.
    [[ ! -d "/proc/$1" ]] || { echo 'unexpected recycled fixture PID' >&2; return 1; }
    transaction_process_quiet "/proc/$1" "$own" "$earliest"
}
ST_LAUNCHER_WRITER_TOKEN="$t" bash -c "$job" <&"$writer_fd" >&"$ready_fd" & writer=$!
ready
for ((cycle=0; cycle<50; cycle++)); do
    env -u ST_LAUNCHER_WRITER_TOKEN bash -c "$job" <&"$child_fd" >&"$ready_fd" & child=$!
    ready
    transaction_process_quiet "/proc/$child" "$own" "$earliest"
    printf 'end\n' >&"$child_fd"
    # As the untagged child exits, the real tagged writer must still block.
    TRANSACTION_QUIET_REASON=""
    if transaction_process_quiet "/proc/$writer" "$own" "$earliest" 2>/dev/null; then exit 1; fi
    [[ "$TRANSACTION_QUIET_REASON" == writer_active ]]
    wait "$child"; reaped_quiet "$child"
done
printf 'end\n' >&"$writer_fd"; wait "$writer"; reaped_quiet "$writer"
echo 'PASS: 50 real child lifetimes; live tagged writer blocked until exit'
