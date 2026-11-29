#!/usr/bin/env bash
# Exercise the real gate ordering and fixed diagnostic protocol without a phone.
set -Eeuo pipefail
assets="$(cd "$(dirname "$0")/../app/src/main/assets" && pwd)"
source "$assets/transaction-recovery.sh"
source "$assets/pc-merge.sh"
box="$(mktemp -d "${TMPDIR:-/tmp}/st-pc-cleanup.XXXXXXXX")"
trap 'case "$box" in */st-pc-cleanup.*) rm -rf -- "$box";; esac' EXIT
ST_HOME="$box/install"; BACKUP_DIR="$box/backups"; pending="$BACKUP_DIR/pc-merge-pending"
mkdir -p "$pending" "$ST_HOME"
printf 'unchanged\n' > "$ST_HOME/data"; : > "$pending/committed.json"
record_processing() { printf '%s\n' "$1" >> "$box/log"; }
pc_merge_data() {
    printf '%s\n' "$1" >> "$box/calls"
    case "$1" in verify-recorded-commit) [[ "$stage" != receipt ]];; discard-work) [[ "$stage" != discard ]];; *) exit 1;; esac
}
check_blocked() {
    local reason="$1" expected_calls="$2" code=0
    : > "$box/calls"; : > "$box/log"
    pc_merge_rollback_pending >"$box/out" 2>"$box/err" || code=$?
    [[ "$code" == 153 && "$PC_CLEANUP_REASON" == "$reason" && ! -s "$box/out" ]]
    grep -Fxq "pc_cleanup_reason=$reason" "$box/err"
    grep -Fq "pc_cleanup_reason=$reason" "$box/log"
    [[ "$(cat "$box/calls")" == "$expected_calls" && -f "$pending/committed.json" && "$(cat "$ST_HOME/data")" == unchanged ]]
}
t=abcdef0123456789abcdef0123456789; stage=ok
printf 'malformed-private-field\n' > "$pending/writer-$t.env"
check_blocked writer_record ''
if grep -Fqe "$t" -e malformed-private-field "$box/err" "$box/log"; then exit 1; fi
# Change only this test's synthetic marker; live holders are independently
# exercised by the manager scenario with the genuine PID gate.
rm -- "$pending/writer-$t.env"
for repeat in 1 2; do
    stage=receipt; check_blocked receipt_unverified verify-recorded-commit
    stage=discard; check_blocked cleanup_io $'verify-recorded-commit\ndiscard-work'
done
stage=ok; pc_merge_rollback_pending
[[ ! -e "$pending" && -z "$PC_CLEANUP_REASON" && "$(cat "$ST_HOME/data")" == unchanged ]]
echo 'PASS: repeated writer, receipt and cleanup failures preserve files; reason clears on success'
