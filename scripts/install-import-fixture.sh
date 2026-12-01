# Common isolated manager setup for the install validation and shared-storage suites.
setup_case() {
    export ST_HOME="$TEST_ROOT/$1/destination" ST_LAUNCHER_HOME="$TEST_ROOT/$1/launcher" ST_DOWNLOAD_DIR="$TEST_ROOT/$1/downloads" PREFIX="$TEST_ROOT/$1/prefix"
    source "$ROOT_DIR/app/src/main/assets/manager.sh"
    # Network, server probes and lock owners are isolated stubs. Real copy,
    # validation, restore transaction and source cleanup functions remain used.
    is_running() { return 1; }
    installation_server_running() { return 1; }
    curl() { return 1; }
    ensure_import_runtime() { return 0; }
    begin_operation() { CURRENT_OPERATION="$1"; OPERATION_STARTED_EPOCH="$(date +%s)"; }
    if [[ "$OSTYPE" == msys* ]]; then
        # Git Bash cannot set POSIX directory modes on some Windows ACLs.
        # Keep real exclusive creation/collision behavior; Linux CI checks modes.
        mkdir() { if [[ "${1:-}" == -m ]]; then shift 2; fi; command mkdir "$@"; }
    fi
}
make_install() {
    local target="$1" manifest="${2:-$TEST_ROOT/ranges/missing/package.json}"
    mkdir -p "$target/data/default-user"
    cp "$manifest" "$target/package.json"
    printf '// offline fixture\n' > "$target/server.js"
    printf '# fixture\n' > "$target/start.sh"
    printf before > "$target/data/default-user/state.txt"
    git -c init.defaultBranch=release init -q "$target"
    git -C "$target" -c core.autocrlf=false add --all
    git -C "$target" -c user.name='Install Test' -c user.email=test@example.invalid -c commit.gpgsign=false -c core.hooksPath=/dev/null commit -qm fixture
}
