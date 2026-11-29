#!/usr/bin/env bash
# Uses the sandbox and ZIP archive helpers from test-manager-zip-regressions.sh.
encrypted_empty_restore() {
    local scenario="$1"
    zip_regression_setup "encrypted-$scenario"
    if [[ "$OSTYPE" == msys* ]]; then
        # NTFS cannot set POSIX mode bits; Linux CI uses real private modes.
        mkdir() { if [[ "${1:-}:${2:-}" == -m:700 ]]; then shift 2; fi; command mkdir "$@"; }
    fi
    local payload="$ZIP_CASE_ROOT/payload" name=SillyTavern-Import-Authenticated.zip
    if [[ "$scenario" == existing ]]; then
        zip_regression_install "$ST_HOME" original 1
    else
        rmdir "$ST_HOME"  # the empty directory just created by zip_regression_setup
    fi
    zip_regression_install "$payload" incoming 1
    if [[ "$scenario" == partial ]]; then zip_regression_manifest "$payload" user_data
    else zip_regression_manifest "$payload" full; fi
    zip_regression_archive "$payload" "$DOWNLOAD_DIR/$name"
    install_dependencies() { :; }
    import_backup "$name" '' empty-install-only
}

zip_regression_expect_exit 24 encrypted-existing encrypted_empty_restore existing
[[ "$(cat "$TEST_ROOT/zip-encrypted-existing/install/data/default-user/state.txt")" == original ]] ||
    fail "new-install-only restore touched a destination that appeared since consent"
zip_regression_expect_exit 24 encrypted-partial encrypted_empty_restore partial
[[ ! -e "$TEST_ROOT/zip-encrypted-partial/install" ]] || fail "data-only backup created a partial installation"
zip_regression_expect_exit 0 encrypted-full encrypted_empty_restore full
[[ "$(cat "$TEST_ROOT/zip-encrypted-full/install/data/default-user/state.txt")" == incoming ]] ||
    fail "valid full backup did not create a new installation"
for encrypted_case in existing partial full; do
    [[ ! -e "$TEST_ROOT/zip-encrypted-$encrypted_case/downloads/SillyTavern-Import-Authenticated.zip" ]] ||
        fail "concluded $encrypted_case restore left its plaintext transfer"
done
echo "PASS: authenticated empty-install restore refuses existing/partial targets, restores full backup, and cleans the transfer"
