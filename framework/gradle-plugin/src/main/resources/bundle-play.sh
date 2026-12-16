#!/usr/bin/env bash
# Self-contained Play 1 bundle launcher (written by `play bundle`).
#
# Mirrors the dev-time `play` shim's CLI surface for runtime commands —
# run / start / stop / restart / status / pid / out — plus `secret` for
# first-run setup and `aot-gen` for the JDK's AOT cache. Dispatches to a
# direct java exec instead of gradle.
# No gradle, no internet, no framework download required at runtime;
# java 25+ is the only dependency.

set -e
# dirname's answer without running dirname (PF-239: every start paid for the process).
# A $0 with a backslash still goes to dirname: it is a Windows path handed to Git Bash
# (bash.exe C:\apps\app\play), which Git Bash's dirname, like Cygwin's, cuts at a '\'.
case "$0" in
    *\\*) SCRIPT_DIR="$(dirname "$0")" ;;
    */*) SCRIPT_DIR="${0%/*}" ;;
    *) SCRIPT_DIR=. ;;
esac
SCRIPT_DIR="$(cd "${SCRIPT_DIR:-/}" && pwd)"
cd "$SCRIPT_DIR"

# Warnings are one line on stderr each, so stdout stays machine-readable
# (`pid`, `status`). `restart` re-runs this script for its stop and start
# halves and sets PLAY_LAUNCHER_REEXEC on both so nothing is reported twice
# (PF-183); un-exported here to keep it out of the JVM's environment. The
# trailing `|| :` is for a stderr that is closed: under `set -e` the failed
# echo would otherwise end the launcher over a warning.
export -n PLAY_LAUNCHER_REEXEC
warn() {
    [ -n "$PLAY_LAUNCHER_REEXEC" ] || echo "play: $*" >&2 || :
}

# PF-184: certs/.env carries what the app needs at runtime (PLAY_SECRET,
# CERT_KEY_PASSWORD, ...) in a gitignored file rather than committed config.
# It is read, never sourced, with the grammar of loadDotEnv in Play1Plugin.kt:
# KEY=VALUE per line, split at the first '=', both sides trimmed, one
# surrounding pair of "..." and then of '...' removed, last duplicate wins.
# The value is literal text -- `pa$$word`, $(...) and backticks arrive as
# written. A variable the host environment already defines is left alone,
# even when empty, so `docker run -e` beats the file.
#
# Entries are only collected here and exported by launch(), at the last
# moment: they are the application's environment, not the launcher's, so IFS,
# PATH or one of this script's own variable names in the file cannot change
# what the launcher does. The two it does read are picked up as the defaults
# below, which is why this runs first.
JVM_ENV=()

# Whether bash will carry $2 into the environment as $1 -- not for a name it
# keeps readonly (UID, EUID) or rewrites itself (_). Tried in a subshell: in
# POSIX mode a refused assignment ends the shell that attempted it.
exportable() (
    unset -v "$1" && export "$1=$2" && [ "${!1}" = "$2" ]
) 2>/dev/null

load_dotenv() {
    # Locals, so no host variable is overwritten; underscored because a local
    # also hides its namesake from the `declare -p` test below. The whitespace
    # set is spelled out (it includes the CR of a CRLF file): [[:space:]]
    # follows the locale and could clip a byte off a non-ASCII value.
    local _line _key _value _attrs _n=0 _ws=$' \t\r\f\v'
    [ -f certs/.env ] || return 0
    while IFS= read -r _line || [ -n "$_line" ]; do
        _n=$((_n + 1))
        _line="${_line#"${_line%%[!$_ws]*}"}"
        _line="${_line%"${_line##*[!$_ws]}"}"
        # Comment, nothing before the '=', or no '=' at all (blank included).
        case "$_line" in '#'*|=*) continue ;; *=*) ;; *) continue ;; esac
        _key="${_line%%=*}"
        _key="${_key%"${_key##*[!$_ws]}"}"
        _value="${_line#*=}"
        _value="${_value#"${_value%%[!$_ws]*}"}"
        case "$_value" in \"*\") _value="${_value#\"}"; _value="${_value%\"}" ;; esac
        case "$_value" in \'*\') _value="${_value#\'}"; _value="${_value%\'}" ;; esac
        # Every letter is listed: before bash 5 a range such as A-Z follows the
        # locale's collation, and the Estonian one leaves T to Y out of it.
        case "$_key" in
            [0-9]*|*[!ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_]*)
                # The line number is all it says: the line may hold a secret.
                warn "certs/.env line $_n ignored: the text before '=' is not a variable name (KEY=VALUE lines only, no 'export')"
                continue ;;
        esac
        # Exported means inherited from the host: the script itself exports
        # nothing before launch().
        _attrs=$(declare -p "$_key" 2>/dev/null) || _attrs=""
        _attrs="${_attrs#declare -}"
        case "${_attrs%% *}" in *x*) continue ;; esac
        if ! exportable "$_key" "$_value"; then
            warn "certs/.env line $_n ignored: bash reserves that variable name"
            continue
        fi
        JVM_ENV+=("$_key=$_value")
        case "$_key" in
            PLAY_ID)       PLAY_ID="$_value" ;;
            PLAY_PID_FILE) PLAY_PID_FILE="$_value" ;;
        esac
    done < certs/.env
}
load_dotenv

FW_VERSION="__FW_VERSION__"
FW_JAR="framework/play-${FW_VERSION}.jar"
PID_FILE="${PLAY_PID_FILE:-server.pid}"
PLAY_ID="${PLAY_ID:-prod}"
# PF-180: the JDK's AOT cache for this bundle -- written by `aot-gen`, used by
# `run` and `start` when it is there. In the bundle root and never in the zip: a
# cache fits one JDK build, one set of JVM options and the jars of one unpacked
# bundle, so it is made where the bundle runs. Relative, like the .classpath
# entries, so a native Windows JVM resolves it without translation.
AOT_CACHE="app.aot"

# Git Bash / MSYS2 / Cygwin drive a *native* Windows JVM from a POSIX shell,
# so values handed to java must be in Windows form even though the shell is
# not. Two of them differ: java.exe splits -classpath on ';' rather than ':',
# and it cannot resolve '/c/Users/...' (it reads the leading slash as the
# current drive's root and looks for C:\c\Users\...). Relative values need no
# translation and are deliberately left alone -- the .classpath entries below
# resolve against this script's own `cd "$SCRIPT_DIR"`, which the native
# process inherits already translated. Where a relative path will
# do, it is the portable answer (PF-171).
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) WINDOWS_JVM=1; CP_SEP=';' ;;
    *)                    WINDOWS_JVM=0; CP_SEP=':' ;;
esac

# Absolute POSIX path -> native form. No-op off Windows.
native_path() {
    if [ "$WINDOWS_JVM" = 1 ]; then cygpath -w "$1"; else printf '%s\n' "$1"; fi
}

CMD="${1:-help}"
[ $# -gt 0 ] && shift

# 64-char [A-Za-z0-9] secret from /dev/urandom.
generate_secret() {
    LC_ALL=C tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 64
}

cmd_secret() {
    local conf="conf/application.conf"
    [ -f "$conf" ] || { echo "play: $conf not found at $SCRIPT_DIR" >&2; exit 1; }

    # Extract VAR from `application.secret = ${VAR}` line. The framework
    # rejects literal secrets — only ${VAR} placeholders are accepted.
    # Default to PLAY_SECRET if conf doesn't pin a specific var.
    local var
    var=$(awk '
        /^[[:space:]]*application\.secret[[:space:]]*=[[:space:]]*\$\{[^}:]+\}[[:space:]]*$/ {
            match($0, /\$\{[^}]+\}/)
            print substr($0, RSTART+2, RLENGTH-3)
            exit
        }
    ' "$conf")
    [ -z "$var" ] && var="PLAY_SECRET"

    local secret
    secret=$(generate_secret)

    mkdir -p certs
    local envfile="certs/.env"
    if [ -f "$envfile" ] && grep -qE "^[[:space:]]*${var}[[:space:]]*=" "$envfile" 2>/dev/null; then
        local tmp="${envfile}.tmp"
        awk -v var="$var" -v val="$secret" '
            $0 ~ "^[[:space:]]*"var"[[:space:]]*=" { print var"="val; next }
            { print }
        ' "$envfile" > "$tmp" && mv "$tmp" "$envfile"
    else
        printf '%s=%s\n' "$var" "$secret" >> "$envfile"
    fi
    chmod 600 "$envfile"

    local example="certs/.env.example"
    if [ ! -f "$example" ]; then
        cat > "$example" <<EXAMPLE
# Environment variables for this Play application.
#
# Copy this file to \`certs/.env\` (which is gitignored) and fill in real values:
#     cp certs/.env.example certs/.env

$var=
EXAMPLE
    fi

    echo "~ $var written to $SCRIPT_DIR/$envfile"
    echo "~ Keep this value secret and consistent across all instances of your app."
}

# Forward dev-shim flag forms into JVM args + app args. Same translation
# table as framework/play, extended with the module, preview and assertion
# switches (PF-183). Anything unrecognized is dropped with a warning --
# Gradle-specific flags like --info / --stacktrace have no analog at runtime,
# but a JVM option dropped without a word is one the operator believes is in
# effect.
JVM_EXTRA=()
APP_ARGS=()
for arg in "$@"; do
    case "$arg" in
        --%*)                                              PLAY_ID="${arg#--%}" ;;
        --http.port=*|--https.port=*)                      APP_ARGS+=("$arg") ;;
        --pid-file=*)                                      PID_FILE="${arg#--pid-file=}" ;;
        -X*|-D*|-XX:*|-Xlog:*|-javaagent:*|-agentlib:*)    JVM_EXTRA+=("$arg") ;;
        # Long options in their =-joined form only: the launcher cannot tell
        # that the word after a bare --add-opens belongs to it.
        --add-modules=*|--add-opens=*|--add-exports=*|--add-reads=*|\
        --enable-native-access=*|--enable-preview|\
        -ea|-ea:*|-da|-da:*|-esa|-dsa|\
        -enableassertions|-enableassertions:*|-disableassertions|-disableassertions:*|\
        -enablesystemassertions|-disablesystemassertions)  JVM_EXTRA+=("$arg") ;;
        *)  warn "ignoring unrecognized argument '$arg' (see './play help' for what is forwarded)" ;;
    esac
done

# PF-243: the file a stop writes for the JVM PID_FILE tracks (server.pid.stop
# for server.pid). Under Git Bash, MSYS2 and Cygwin start names it to the JVM
# in -Dplay.stopFile and stop writes it, because kill ends a native java.exe at
# once, before any shutdown hook, and the JVM (play.server.StopFile) stops as at
# a SIGTERM once it appears. Everywhere else start names none and stop still
# sends SIGTERM, so that only the JVM's own user or root can stop it: a stop
# file can be made by anyone who may create a file in the pid file's folder.
# playStopFile and startStopFile in Play1Plugin.kt decide alike.
PLAY_STOP_FILE="$PID_FILE.stop"
STOP_JVM=()

# PF-212: a bundle whose frontend sets ssr: true carries Nuxt's server at
# frontend/.output, built by playFrontendSpa (PF-210), and runs it beside Play.
# run and start start Play, wait until it listens, then start Nuxt's server,
# whose pages fetch from Play as they render; stop stops Nuxt's server first.
# It runs as `node frontend/.output/play1-server.mjs`, which checks the Node it
# runs on against what the build needs (play1.json). Under Git Bash, MSYS2 and
# Cygwin it is given a stop file and stops gracefully when that appears, because
# kill ends a native node.exe at once there. Everywhere else it gets none and is
# stopped with the SIGTERM Nitro handles, so that only its own user or root can
# stop it (PF-259): a stop file can be made by anyone who may create a file in
# the pid file's folder. Its pid file sits beside Play's (server.pid ->
# server.frontend.pid), so --pid-file instances keep theirs apart.
FRONTEND_OUT="frontend/.output"
FRONTEND_START="$FRONTEND_OUT/play1-server.mjs"
FRONTEND_PID_FILE="${PID_FILE%.pid}.frontend.pid"
FRONTEND_STOP_FILE="$FRONTEND_PID_FILE.stop"
FRONTEND_LOG="logs/frontend.out"
# The Node to run it with: PLAY_NODE from the environment, else node on PATH.
NODE_CMD="${PLAY_NODE:-node}"

frontend_bundled() { [ -f "$FRONTEND_OUT/server/index.mjs" ]; }

# Fail before anything starts when Nuxt's server cannot run on this host.
frontend_preflight() {
    local required
    if [ ! -f "$FRONTEND_START" ] || [ ! -f "$FRONTEND_OUT/play1.json" ]; then
        echo "play: $FRONTEND_OUT holds Nuxt's server but not $FRONTEND_START; build the bundle again with play bundle" >&2
        exit 1
    fi
    if ! command -v "$NODE_CMD" >/dev/null 2>&1; then
        required=$(sed -n 's/.*"node"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$FRONTEND_OUT/play1.json")
        if [ -n "$PLAY_NODE" ]; then
            echo "play: this bundle runs Nuxt's server, which needs Node${required:+ $required}, and PLAY_NODE names '$PLAY_NODE', which is not there" >&2
        else
            echo "play: this bundle runs Nuxt's server, which needs Node${required:+ $required}, and there is no node on PATH (or name one with PLAY_NODE)" >&2
        fi
        exit 1
    fi
    "$NODE_CMD" "$FRONTEND_START" --check || exit 1
}

# Where Play listens, which is where Nuxt's server is to reach it: --http.port
# (the last one), else http.port in application.conf, else 9000, on
# http.address, else 127.0.0.1. Then Nuxt's own address, frontend.port and
# frontend.host in application.conf (3000 and 127.0.0.1 unless set: behind the
# reverse proxy), and the environment it gets on top of certs/.env.
frontend_env() {
    local arg port host
    PLAY_PORT=""
    for arg in "${APP_ARGS[@]}"; do
        case "$arg" in --http.port=*) PLAY_PORT="${arg#--http.port=}" ;; esac
    done
    [ -n "$PLAY_PORT" ] || PLAY_PORT=$(conf_value http.port)
    [ -n "$PLAY_PORT" ] || PLAY_PORT=9000
    PLAY_HOST=$(conf_value http.address)
    [ -n "$PLAY_HOST" ] || PLAY_HOST=127.0.0.1
    port=$(conf_value frontend.port)
    [ -n "$port" ] || port=3000
    host=$(conf_value frontend.host)
    [ -n "$host" ] || host=127.0.0.1
    FRONTEND_ADDRESS="$host:$port"
    FRONTEND_ENV=(
        "NITRO_PORT=$port"
        "NITRO_HOST=$host"
        "NUXT_PLAY_BACKEND_URL=http://$PLAY_HOST:$PLAY_PORT"
    )
    [ "$WINDOWS_JVM" != 1 ] || FRONTEND_ENV+=("PLAY1_STOP_FILE=$FRONTEND_STOP_FILE")
}

# Wait until Play ($1 is its pid) listens: the first page Nuxt's server renders
# fetches from it. Up to PLAY_FRONTEND_WAIT seconds (default 120), after which
# Nuxt's server starts anyway and its pages show what an unreachable /api gives
# until Play is up. Fails when Play exits first.
wait_for_play() {
    local timeout="${PLAY_FRONTEND_WAIT:-120}" deadline
    case "$timeout" in
        ''|*[!0123456789]*)
            echo "play: PLAY_FRONTEND_WAIT is a number of seconds, not '$timeout'" >&2
            return 1 ;;
    esac
    deadline=$((SECONDS + 10#$timeout))
    until port_open "$PLAY_HOST" "$PLAY_PORT"; do
        if ! kill -0 "$1" 2>/dev/null; then
            echo "play: Play stopped before it was listening on $PLAY_HOST:$PLAY_PORT, so Nuxt's server was not started" >&2
            return 1
        fi
        if [ "$SECONDS" -ge "$deadline" ]; then
            echo "play: Play was not listening on $PLAY_HOST:$PLAY_PORT after ${timeout}s (PLAY_FRONTEND_WAIT); starting Nuxt's server anyway" >&2
            return 0
        fi
        sleep 0.2
    done
}

# PF-219: how long stop waits for Play, and for Nuxt's server, before giving up: 35 s, past the
# jobs drain budget (play.jobs.stop.timeout, default 30s). PLAY_TEST_STOP_WAIT_SECONDS replaces
# it when it holds a positive whole number. That is a test hook, so that the tests of a stop that
# gives up do not wait 35 s, and not an operator setting: the H2 shutdown fallback is timed to fit
# inside the 35 s. stopWaitSeconds in Play1Plugin.kt reads it the same way; keep the two in step.
stop_wait_seconds() {
    local seconds="${PLAY_TEST_STOP_WAIT_SECONDS:-}"
    # Digits only, at most nine of them, so that bash's arithmetic and Kotlin's Long agree.
    case "$seconds" in
        ''|*[!0-9]*|??????????*) echo 35; return ;;
    esac
    # 10#: a leading zero is not octal.
    seconds=$((10#$seconds))
    if [ "$seconds" -gt 0 ]; then echo "$seconds"; else echo 35; fi
}

# Stop Nuxt's server (pid $1) and wait for it, as stop waits for Play: under
# Git Bash, MSYS2 and Cygwin through its stop file, elsewhere with a SIGTERM,
# unless $2 is "signalled", when run's trap has sent it already. After
# stop_wait_seconds it gets kill: a terminate under Git Bash, a second SIGTERM
# elsewhere. Returns 1 when it is still running after that.
stop_frontend_pid() {
    local deadline
    if [ "$WINDOWS_JVM" = 1 ]; then
        : > "$FRONTEND_STOP_FILE"
    elif [ "$2" != signalled ]; then
        kill "$1" 2>/dev/null || :
    fi
    deadline=$((SECONDS + $(stop_wait_seconds)))
    while kill -0 "$1" 2>/dev/null && [ "$SECONDS" -le "$deadline" ]; do
        sleep 0.02
    done
    if kill -0 "$1" 2>/dev/null; then
        kill "$1" 2>/dev/null || :
        deadline=$((SECONDS + 5))
        while kill -0 "$1" 2>/dev/null && [ "$SECONDS" -le "$deadline" ]; do
            sleep 0.02
        done
    fi
    rm -f "$FRONTEND_STOP_FILE"
    ! kill -0 "$1" 2>/dev/null
}

# PF-243: stop Play (pid $1) and wait $wait_seconds for it to exit, as stopPlay
# in Play1Plugin.kt does; keep the two in step. Off Windows with kill, a SIGTERM:
# returns 1 when it is still draining after the wait, which is left to finish.
# Under Git Bash, MSYS2 and Cygwin through PLAY_STOP_FILE instead, since kill
# there ends a native java.exe before any shutdown hook runs; a JVM still running
# after the wait is then terminated, with a line that says whether it had taken
# the stop file (one started by a framework before PF-243 watches none): returns
# 2 once it is gone, 3 when it is still running after that.
stop_play_pid() {
    local deadline taken
    if [ "$WINDOWS_JVM" = 1 ]; then : > "$PLAY_STOP_FILE"; else kill "$1"; fi
    # PF-199: a check every 20 ms notices the exit within about 20 ms, and a
    # restart's outage includes that wait. The wait is elapsed time, not a
    # number of checks, which would also count the start of every sleep.
    # SECONDS counts whole seconds, so -le waits 35 to 36 s, never less.
    deadline=$((SECONDS + wait_seconds))
    while kill -0 "$1" 2>/dev/null && [ "$SECONDS" -le "$deadline" ]; do
        sleep 0.02
    done
    if ! kill -0 "$1" 2>/dev/null; then
        # PF-269: off Windows there is no stop file to remove, as stopPlay leaves
        # it alone there, and a spawn after the idle wait cost about 10 ms.
        [ "$WINDOWS_JVM" != 1 ] || rm -f "$PLAY_STOP_FILE"
        return 0
    fi
    [ "$WINDOWS_JVM" = 1 ] || return 1
    taken=1
    [ ! -f "$PLAY_STOP_FILE" ] || taken=0
    kill -9 "$1" 2>/dev/null || :
    deadline=$((SECONDS + 5))
    while kill -0 "$1" 2>/dev/null && [ "$SECONDS" -le "$deadline" ]; do
        sleep 0.02
    done
    rm -f "$PLAY_STOP_FILE"
    if kill -0 "$1" 2>/dev/null; then
        echo "~ Play (pid $1) is still running after its stop file and a forced terminate"
        return 3
    fi
    if [ "$taken" = 1 ]; then
        echo "~ Play (pid $1) was still stopping ${wait_seconds}s after it took its stop file; terminated it before its shutdown finished"
    else
        echo "~ Play (pid $1) did not take its stop file in ${wait_seconds}s, which a JVM started by an older framework does not watch; terminated it, so no shutdown hook ran"
    fi
    return 2
}

# stop's first half: Nuxt's server, when its pid file says it was started.
stop_frontend() {
    local pid
    [ -f "$FRONTEND_PID_FILE" ] || return 0
    pid=$(cat "$FRONTEND_PID_FILE")
    if ! kill -0 "$pid" 2>/dev/null; then
        echo "~ Nuxt's server was not running (pid $pid not found); removing stale pid file"
        rm -f "$FRONTEND_PID_FILE" "$FRONTEND_STOP_FILE"
    elif stop_frontend_pid "$pid"; then
        rm -f "$FRONTEND_PID_FILE"
        echo "~ OK, Nuxt's server is stopped"
    elif [ "$WINDOWS_JVM" = 1 ]; then
        echo "~ Nuxt's server (pid $pid) is still running after its stop file and a forced terminate; leaving its pid file"
    else
        echo "~ Nuxt's server (pid $pid) is still running after two SIGTERMs; leaving its pid file"
    fi
}

# run's trap: Ctrl-C, or a SIGTERM or SIGHUP for the launcher. Play gets a
# SIGTERM, and Nuxt's server is told to stop at the same time, as
# stop_frontend_pid tells it: under Git Bash its stop file, elsewhere a SIGTERM,
# once it has started, which "signalled" then records so that it is sent only
# once. Reads and sets run_with_frontend's locals.
run_interrupted() {
    kill -TERM "$jvm" 2>/dev/null
    if [ "$WINDOWS_JVM" = 1 ]; then
        : > "$FRONTEND_STOP_FILE"
    elif [ -n "$frontend" ]; then
        kill "$frontend" 2>/dev/null
        signalled=signalled
    fi
}

# run, for a bundle with Nuxt's server: the launcher stays in the foreground
# and supervises both. Ctrl-C and a SIGTERM or SIGHUP for the launcher stop
# both (run_interrupted), because the two run in the background of a script,
# which leaves them ignoring SIGINT. The launcher exits with Play's status once
# both are down.
run_with_frontend() {
    local jvm frontend status signalled=""
    frontend_preflight
    frontend_env
    ( launch "${JVM_ENV[@]}" -- "${JAVA_CMD[@]}" ) &
    jvm=$!
    trap run_interrupted INT TERM HUP
    echo "~ Waiting for Play on $PLAY_HOST:$PLAY_PORT before starting Nuxt's server"
    if wait_for_play "$jvm"; then
        ( launch "${JVM_ENV[@]}" "${FRONTEND_ENV[@]}" -- "$NODE_CMD" "$FRONTEND_START" ) &
        frontend=$!
        echo "~ Nuxt's server (pid $frontend) on $FRONTEND_ADDRESS, reaching Play at http://$PLAY_HOST:$PLAY_PORT"
    fi
    while :; do
        wait "$jvm" && status=0 || status=$?
        kill -0 "$jvm" 2>/dev/null || break
    done
    [ -z "$frontend" ] || stop_frontend_pid "$frontend" "$signalled" || :
    exit "$status"
}

# start's second half, for a bundle with Nuxt's server: Play ($1) is up.
start_frontend() {
    frontend_env
    echo "~ Waiting for Play on $PLAY_HOST:$PLAY_PORT before starting Nuxt's server"
    wait_for_play "$1" || return 1
    ( launch "${JVM_ENV[@]}" "${FRONTEND_ENV[@]}" -- nohup "$NODE_CMD" "$FRONTEND_START" ) >> "$FRONTEND_LOG" 2>&1 &
    echo $! > "$FRONTEND_PID_FILE"
    echo "~ OK, Nuxt's server is started (pid: $(cat "$FRONTEND_PID_FILE")) on $FRONTEND_ADDRESS, reaching Play at http://$PLAY_HOST:$PLAY_PORT"
    echo "~ its output (stdout/stderr) -> $SCRIPT_DIR/$FRONTEND_LOG"
}

# Build JAVA_CMD lazily inside run/start so config-mutation commands like
# `secret` don't require the framework jar / classpath to exist yet.
# $1, when given, is the AOT option to start with -- aot-gen's
# -XX:AOTCacheOutput. Otherwise the cache is used if the bundle has one.
build_java_cmd() {
    [ -f "$FW_JAR" ]   || { echo "play: $FW_JAR not found (run from bundle root)" >&2; exit 1; }
    [ -f .classpath ]  || { echo "play: .classpath not found at $SCRIPT_DIR" >&2; exit 1; }
    # The lines joined with CP_SEP, as `tr '\n' "$CP_SEP" | sed "s/$CP_SEP\$//"` joined
    # them, without the two processes (PF-239).
    local entry first=1
    CP=""
    while IFS= read -r entry || [ -n "$entry" ]; do
        if [ "$first" = 1 ]; then CP="$entry"; first=0; else CP="$CP$CP_SEP$entry"; fi
    done < .classpath
    conf_jvm_args
    if [ $# -gt 0 ]; then AOT_JVM=("$1"); else aot_cache_arg; fi
    JAVA_CMD=(
        java
        --enable-native-access=ALL-UNNAMED
        # No -javaagent for the framework jar (PF-239): the agent is Play's HotSwap in DEV
        # mode, and a bundle runs precompiled, which is PROD. Loading it cost every start
        # java.instrument and the agent's premain, about 10 ms. An agent the application
        # asks for (javaagent.path, or -javaagent: on the command line) is still passed.
        -Dapplication.path="$(native_path "$SCRIPT_DIR")"
        # Pin frameworkPath to the bundle's framework/ subdir so it stays
        # distinct from application.path (= $SCRIPT_DIR). Without this,
        # Play.init's auto-detect computes frameworkPath from the play jar
        # location (jar.parent.parent), which for a bundle whose jar
        # lives at framework/play-X.jar collapses to $SCRIPT_DIR. The
        # path collision then tags every app file (conf/routes,
        # conf/messages, ...) with the {play} prefix in
        # VirtualFile.relativePath() and the runtime fails to load
        # precompiled template "from_play/conf/routes" because precompile
        # produced "conf/routes". Server.main reads this property and
        # sets Play.frameworkPath before Play.init runs.
        -Dframework.path="$(native_path "$SCRIPT_DIR/framework")"
        -Dplay.id="$PLAY_ID"
        -Dplay.version="$FW_VERSION"
        -Dprecompiled=true
        -Dfile.encoding=utf-8
        # PF-243: start's -Dplay.stopFile on Windows; nothing for run and aot-gen, which have no pid file.
        "${STOP_JVM[@]}"
        # PF-180: ahead of the conf and command-line flags, like the JUL
        # manager below and for the same reason.
        "${AOT_JVM[@]}"
        # PF-175: route java.util.logging into log4j2 (log4j-jul ships in
        # framework/lib). Same value as JUL_LOG_MANAGER_ARG in Play1Plugin.kt.
        # Ahead of the conf and command-line flags so a
        # -Djava.util.logging.manager=... given in either wins -- the JVM
        # honours the last -D for a key. Conf before command line, for the
        # same reason: what the operator types overrides application.conf.
        -Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager
        # PF-189: Play stops log4j itself once the application has stopped;
        # log4j's own hook ran beside Play's and dropped what onApplicationStop
        # logged. Same value, place and reason as LOG4J_SHUTDOWN_HOOK_ARG in
        # Play1Plugin.kt; a later =true from conf or command line turns it back on.
        -Dlog4j2.shutdownHookEnabled=false
        "${CONF_JVM[@]}"
        "${JVM_EXTRA[@]}"
        -classpath "$CP"
        play.server.Server
        "${APP_ARGS[@]}"
    )
}

# launch NAME=VALUE... -- command...: export the certs/.env entries and become
# the command (PF-184). Exported, not handed to env(1): an env command line
# would show the secrets to ps and to execve auditing. Positional on purpose --
# no variable of this script is read once the first entry lands, so no name in
# the file can derail the loop or the exec. The unset drops whatever the name
# already is in this shell (a launcher array, bash's RANDOM), so the file's
# value is the one that arrives.
launch() {
    while [ "$1" != -- ]; do
        unset -v "${1%%=*}"
        export "$1"
        shift
    done
    shift
    exec "$@"
}

# PF-176: the value of application.conf key $1 in effect for $PLAY_ID -- its
# %<id>. entry ahead of the bare key, the way confValue() in Play1Plugin.kt
# resolves it for the Gradle launch paths. Prints nothing when neither is set.
conf_value() {
    local value
    value=$(conf_values "$1")
    value="${value#=}"
    [ -z "$value" ] || printf '%s\n' "$value"
}

# PF-239: conf_value for each key given, in one pass over application.conf: a
# line per key, in order, "=" and then the value, so that an unset key is a line
# too. conf_value ran awk twice per key, and conf_jvm_args reads eleven keys on
# every start. For each key the first line naming %<id>.key and the first naming
# the bare key are kept, and the first of the two that is not empty wins.
conf_values() {
    local conf="conf/application.conf"
    [ -f "$conf" ] || return 0
    awk -v id="$PLAY_ID" '
        BEGIN {
            n = ARGC - 2
            for (i = 1; i <= n; i++) { key[i] = ARGV[i]; ARGV[i] = "" }
        }
        {
            for (i = 1; i <= n; i++) {
                for (j = 1; j <= 2; j++) {
                    k = j == 1 ? "%" id "." key[i] : key[i]
                    if (!((i, j) in v) && index($0, k) == 1 && substr($0, length(k) + 1) ~ /^[[:space:]]*=/) {
                        s = substr($0, length(k) + 1)
                        sub(/^[[:space:]]*=[[:space:]]*/, "", s)
                        sub(/[[:space:]]+$/, "", s)
                        v[i, j] = s
                    }
                }
            }
        }
        END {
            for (i = 1; i <= n; i++) print "=" (v[i, 1] != "" ? v[i, 1] : v[i, 2])
        }
    ' "$@" "$conf"
}

# PF-183: the JVM flags application.conf asks for -- javaagent.path, agentlib,
# jvm.memory, the jmx.* keys and java.enablePreview -- a bash port of confJvmArgs() in
# Play1Plugin.kt, which does this for the Gradle launch paths. Keep the two in
# step (BundleLauncherTest compares their output): a bundle that skipped these
# keys ran without options the app's own conf requests.
conf_jvm_args() {
    local value port host ssl auth name line i
    local -a flags conf
    CONF_JVM=()
    # Every key below in one pass over application.conf (PF-239), in this order.
    while IFS= read -r line; do conf+=("${line#=}"); done <<EOF
$(conf_values javaagent.path agentlib jvm.memory jmx.port jmx.hostname jmx.ssl jmx.authenticate \
    jmx.ssl.config.file jmx.password.file jmx.access.file java.enablePreview)
EOF
    value=${conf[0]}
    [ -z "$value" ] || CONF_JVM+=("-javaagent:$value")
    value=${conf[1]}
    [ -z "$value" ] || CONF_JVM+=("-agentlib:$value")
    # A whitespace-separated bag of flags. read -a splits without globbing, so
    # a `*` in a flag is not expanded against the bundle directory.
    value=${conf[2]}
    if [ -n "$value" ]; then
        IFS=$' \t' read -r -a flags <<< "$value"
        CONF_JVM+=("${flags[@]}")
    fi
    # Both keys or nothing. The agent demands a login and TLS unless the conf
    # turns one off with the literal word false -- the JDK reads anything but
    # "true" as off, so a typo passed through would open the agent. The files
    # hold the credentials and the keystore settings; files because a -D is
    # readable in `ps`. The registry follows jmx.ssl: left plain it would hand
    # out the connector stub unencrypted.
    port=${conf[3]}
    host=${conf[4]}
    if [ -n "$port" ] && [ -n "$host" ]; then
        case "${conf[5]}" in [Ff][Aa][Ll][Ss][Ee]) ssl=false ;; *) ssl=true ;; esac
        case "${conf[6]}" in [Ff][Aa][Ll][Ss][Ee]) auth=false ;; *) auth=true ;; esac
        CONF_JVM+=(
            -Dcom.sun.management.jmxremote
            "-Dcom.sun.management.jmxremote.port=$port"
            "-Dcom.sun.management.jmxremote.ssl=$ssl"
            "-Dcom.sun.management.jmxremote.authenticate=$auth"
            -Dcom.sun.management.jmxremote.local.only=false
            "-Dcom.sun.management.jmxremote.host=$host"
            "-Djava.rmi.server.hostname=$host"
            "-Dcom.sun.management.jmxremote.registry.ssl=$ssl"
        )
        i=7
        for name in ssl.config.file password.file access.file; do
            value=${conf[$i]}
            i=$((i + 1))
            [ -z "$value" ] || CONF_JVM+=("-Dcom.sun.management.jmxremote.$name=$value")
        done
    fi
    # PF-229: an application that sets java.enablePreview=true was compiled with
    # --enable-preview, and the JVM loads such a class only when started with it
    # too. The word true in any case, as Play reads it when it compiles.
    case "${conf[10]}" in [Tt][Rr][Uu][Ee]) CONF_JVM+=(--enable-preview) ;; esac
}

# PF-180: -XX:AOTCache for `run` and `start`, when aot-gen has left a cache.
# It goes ahead of the operator's own options, so a second -XX:AOTCache or an
# -XX:AOTMode=off still decides: the JVM keeps the last value. That is not
# enough for the options below. Next to -XX:AOTCache the JVM does not pick one,
# it refuses to start -- so where application.conf or the command line carries
# one of them, the operator's option wins by the launcher leaving its own out.
aot_cache_arg() {
    local opt
    AOT_JVM=()
    [ -f "$AOT_CACHE" ] || return 0
    for opt in "${CONF_JVM[@]}" "${JVM_EXTRA[@]}"; do
        case "$opt" in
            -Xshare:*|-XX:SharedArchiveFile=*|-XX:SharedClassListFile=*|-XX:DumpLoadedClassList=*|\
            -XX:AOTCacheOutput=*|-XX:AOTConfiguration=*|-XX:AOTMode=record|-XX:AOTMode=create) return 0 ;;
        esac
    done
    AOT_JVM=("-XX:AOTCache=$AOT_CACHE")
}

# Whether something accepts connections on host $1, port $2. bash's own
# /dev/tcp: the launcher must not need curl or nc. In a subshell, so the
# descriptor is closed again and a refused connection ends nothing else.
port_open() (
    exec 3<>"/dev/tcp/$1/$2"
) 2>/dev/null

# GET $4 on host $1, port $2, waiting up to $3 seconds for the answer. Prints
# the status line; the rest of the response is read and dropped, so the
# request is served to its end before the application is stopped.
http_get() (
    exec 3<>"/dev/tcp/$1/$2" || exit 1
    printf 'GET %s HTTP/1.1\r\nHost: %s:%s\r\nConnection: close\r\n\r\n' "$4" "$1" "$2" >&3
    IFS= read -r -t "$3" line <&3 || exit 1
    printf '%s\n' "${line%$'\r'}"
    while IFS= read -r -t 5 line <&3; do :; done
) 2>/dev/null

# The EXIT trap of aot-gen, so it also runs when the launcher is interrupted.
# A training run that is still up is stopped and waited for, and whatever it
# was writing goes: `run` and `start` must never find a partial cache. The JVM
# keeps its recording in <output>.config until the cache is assembled.
aot_gen_cleanup() {
    if [ -n "$AOT_PID" ] && kill "$AOT_PID" 2>/dev/null; then
        wait "$AOT_PID" 2>/dev/null || :
    fi
    rm -f "$AOT_NEW" "$AOT_NEW.config"
}

# Say why there is no cache, show the end of the application's output -- the
# reason is usually there -- and leave through aot_gen_cleanup. Without the
# JVM's own [aot] warnings: an application that gives up while starting still
# exits normally, so the JVM assembles a cache for that run too (discarded by
# the cleanup) and logs a few hundred of them after the error that matters.
# Its [aot] errors stay: they are how it says that assembling the cache failed.
aot_gen_fail() {
    echo "play: aot-gen: $1. No cache was kept from this run." >&2
    if [ -s "$AOT_OUT" ]; then
        echo "play: the last lines of $SCRIPT_DIR/$AOT_OUT:" >&2
        grep -v -e '\[warning\]\[aot' -e '^Picked up JAVA_TOOL_OPTIONS' "$AOT_OUT" | tail -n 20 >&2
    fi
    exit 1
}

# PF-258: the paths aot-gen's training run requests, in order, into AOT_PATHS:
# aot.training.paths from application.conf, a comma-separated list, else / as
# before. A cache holds what the training run loaded and ran, so a path the
# application answers with its real work trains more than a / that only
# redirects or is not routed. Each path starts with / and holds no whitespace;
# anything else ends the command before a JVM is started. playAotGen reads the
# key alike (trainingPaths in Play1Plugin.kt): change the two together.
aot_training_paths() {
    local configured p list
    configured=$(conf_value aot.training.paths)
    AOT_PATHS=()
    IFS=, read -r -a list <<< "$configured"
    for p in ${list[@]+"${list[@]}"}; do
        p="${p#"${p%%[![:space:]]*}"}"
        p="${p%"${p##*[![:space:]]}"}"
        [ -n "$p" ] || continue
        case "$p" in
            *[[:space:]]*)
                echo "play: aot.training.paths: '$p' holds whitespace; give the paths separated by commas" >&2
                exit 1 ;;
            /*) AOT_PATHS+=("$p") ;;
            *)
                echo "play: aot.training.paths: '$p' is not a path: each one starts with /" >&2
                exit 1 ;;
        esac
    done
    [ "${#AOT_PATHS[@]}" -gt 0 ] || AOT_PATHS=(/)
}

# PF-180: `aot-gen` -- a training run that leaves the JDK's AOT cache behind.
# It starts the application for real, with the JVM options `run` would use plus
# -XX:AOTCacheOutput, waits until it listens, has it serve the training requests
# (aot_training_paths) and
# stops it: the JVM writes the cache on its way out, and only out of a normal
# exit.
#
# The cache is written beside the one in use and moved over it once complete.
# Nothing here reads or writes the pid file: that is `start`'s, and the
# instance it tracks may be running.
cmd_aot_gen() {
    local port="" host timeout arg status size deadline

    # A training run cannot be ended gracefully here: for a native java.exe,
    # kill from these shells is TerminateProcess whatever the signal.
    if [ "$WINDOWS_JVM" = 1 ]; then
        echo "play: aot-gen is not available from Git Bash, MSYS2 or Cygwin. The JVM writes the" >&2
        echo "play: AOT cache when it exits normally, and kill ends a native java.exe at once." >&2
        echo "play: run and start still use $AOT_CACHE when the bundle has one." >&2
        exit 1
    fi

    # The port to wait on: --http.port, else http.port in application.conf,
    # else Play's default. It is also passed on, so the application listens
    # where the launcher looks whatever the rest of its configuration says.
    for arg in "${APP_ARGS[@]}"; do
        case "$arg" in --http.port=*) port="${arg#--http.port=}"; break ;; esac
    done
    if [ -z "$port" ]; then
        port=$(conf_value http.port)
        [ -n "$port" ] || port=9000
        case "$port" in
            *[!0123456789]*)
                echo "play: aot-gen cannot read a port from http.port=$port in conf/application.conf." >&2
                echo "play: Pass it: ./play aot-gen --http.port=<port>" >&2
                exit 1 ;;
        esac
        APP_ARGS+=("--http.port=$port")
    fi
    host=$(conf_value http.address)
    [ -n "$host" ] || host=127.0.0.1
    timeout="${PLAY_AOT_TIMEOUT:-120}"
    case "$timeout" in
        ''|*[!0123456789]*)
            echo "play: PLAY_AOT_TIMEOUT is a number of seconds, not '$timeout'" >&2
            exit 1 ;;
    esac
    # Decimal whatever its leading zeros: bash arithmetic reads 08 as bad octal.
    timeout=$((10#$timeout))
    aot_training_paths

    if port_open "$host" "$port"; then
        echo "play: aot-gen: $host:$port is already in use. The training run starts the application" >&2
        echo "play: itself: stop the one that is running, or pass --http.port=<free port>." >&2
        exit 1
    fi

    AOT_NEW="$AOT_CACHE.new"
    AOT_OUT="logs/aot-gen.out"
    AOT_PID=""
    build_java_cmd "-XX:AOTCacheOutput=$AOT_NEW"
    mkdir -p logs
    trap aot_gen_cleanup EXIT
    trap 'exit 130' INT
    trap 'exit 143' TERM HUP

    echo "~ Training run for the AOT cache: starting $SCRIPT_DIR on port $port"
    echo "~ its output (stdout/stderr) -> $SCRIPT_DIR/$AOT_OUT"
    ( launch "${JVM_ENV[@]}" -- "${JAVA_CMD[@]}" ) > "$AOT_OUT" 2>&1 &
    AOT_PID=$!

    deadline=$((SECONDS + timeout))
    until port_open "$host" "$port"; do
        if ! kill -0 "$AOT_PID" 2>/dev/null; then
            AOT_PID=""
            aot_gen_fail "the application stopped before it was listening on $host:$port"
        fi
        [ "$SECONDS" -lt "$deadline" ] \
            || aot_gen_fail "nothing was listening on $host:$port after ${timeout}s (PLAY_AOT_TIMEOUT)"
        sleep 0.2
    done

    for arg in "${AOT_PATHS[@]}"; do
        status=$(http_get "$host" "$port" "$timeout" "$arg") \
            || aot_gen_fail "the application did not answer GET $arg on $host:$port"
        echo "~ GET $arg -> $status"
    done

    # No time limit from here on: the shutdown has the application's own, and
    # how long the JVM then takes to assemble the cache depends on its size.
    echo "~ Stopping it; the JVM writes the cache as it exits"
    kill "$AOT_PID" 2>/dev/null || :
    wait "$AOT_PID" || :
    AOT_PID=""
    # The JVM assembles the cache in a child process and removes its recording
    # once that has succeeded. A recording still there means the child died
    # part way -- out of memory in a container, say -- and what it wrote is a
    # truncated file, not a cache. The exit status cannot tell the two apart:
    # it is that of the SIGTERM either way.
    [ -s "$AOT_NEW" ] && [ ! -e "$AOT_NEW.config" ] \
        || aot_gen_fail "the JVM exited without completing the cache"
    mv -f "$AOT_NEW" "$AOT_CACHE"

    size=$(wc -c < "$AOT_CACHE")
    echo "~ OK, the AOT cache is at: $SCRIPT_DIR/$AOT_CACHE ($((size / 1048576)) MB)"
    echo "~ run and start use it from now on. Generate it again after a JDK update,"
    echo "~ a change of JVM options or a redeploy: a cache that no longer fits is ignored."
}

case "$CMD" in
    run)
        build_java_cmd
        frontend_bundled && run_with_frontend
        launch "${JVM_ENV[@]}" -- "${JAVA_CMD[@]}"
        ;;
    start)
        if [ -f "$PID_FILE" ]; then
            existing=$(cat "$PID_FILE")
            if kill -0 "$existing" 2>/dev/null; then
                echo "~ Already started (pid: $existing). Stop it first or delete $PID_FILE." >&2
                exit 1
            fi
            echo "~ Removing pid file $PID_FILE for not running pid $existing"
            rm -f "$PID_FILE"
        fi
        if frontend_bundled; then
            frontend_preflight
            if [ -f "$FRONTEND_PID_FILE" ]; then
                existing=$(cat "$FRONTEND_PID_FILE")
                if kill -0 "$existing" 2>/dev/null; then
                    echo "~ Nuxt's server is still running (pid: $existing). Stop it first or delete $FRONTEND_PID_FILE." >&2
                    exit 1
                fi
                rm -f "$FRONTEND_PID_FILE"
            fi
        fi
        if [ "$WINDOWS_JVM" = 1 ]; then
            # PF-243: a stop file left behind would stop the JVM as soon as it watched.
            rm -f "$PLAY_STOP_FILE"
            STOP_JVM=("-Dplay.stopFile=$(native_path "$PLAY_STOP_FILE")")
        fi
        build_java_cmd
        mkdir -p logs
        # A subshell, so the entries are exported for the JVM only; exec keeps
        # $! the JVM's pid.
        ( launch "${JVM_ENV[@]}" -- nohup "${JAVA_CMD[@]}" ) >> logs/system.out 2>&1 &
        echo $! > "$PID_FILE"
        echo "~ OK, $SCRIPT_DIR is started"
        echo "~ pid is $(cat "$PID_FILE")"
        # Same two lines as outputBanner() in Play1Plugin.kt (PF-176): name
        # system.out as console output, and the log4j2 config as what governs
        # where the application log goes.
        echo "~ console output (stdout/stderr) -> $SCRIPT_DIR/logs/system.out"
        log_config=$(conf_value application.log.path)
        if [ -n "$log_config" ]; then
            echo "~ application logging follows $log_config"
        else
            echo "~ application logging follows the default log4j2 configuration (application.log.path is unset)"
        fi
        if frontend_bundled; then
            start_frontend "$(cat "$PID_FILE")" || exit 1
        fi
        ;;
    stop)
        stop_frontend
        if [ ! -f "$PID_FILE" ]; then
            echo "~ $SCRIPT_DIR is already stopped"
            exit 0
        fi
        pid=$(cat "$PID_FILE")
        if kill -0 "$pid" 2>/dev/null; then
            # Wait past the jobs drain budget (play.jobs.stop.timeout, default 30s)
            # so a clean-but-slow shutdown finishes instead of being truncated
            # mid job-drain. Mirrors PlayStopTask in Play1Plugin.kt — keep the two
            # copies in sync (PF-120 / PF-128). No SIGKILL off Windows: once SIGTERM
            # is sent we leave reaping to the OS rather than hard-killing in-flight work.
            wait_seconds=$(stop_wait_seconds)
            stopped=0
            stop_play_pid "$pid" || stopped=$?
            case "$stopped" in
                0)
                    rm -f "$PID_FILE"
                    echo "~ OK, $SCRIPT_DIR is stopped" ;;
                1)
                    # Still draining: leave the pid file so status/pid keep tracking
                    # the live process, mirroring PlayStopTask's timeout return.
                    echo "~ SIGTERM sent; process (pid $pid) still draining after ${wait_seconds}s. Leaving it to the OS to reap." ;;
                2)
                    rm -f "$PID_FILE"
                    echo "~ $SCRIPT_DIR is stopped, by a forced terminate" ;;
                *)
                    echo "~ Leaving its pid file" ;;
            esac
        else
            echo "~ Play was not running (pid $pid not found); removing stale pid file"
            rm -f "$PID_FILE" "$PLAY_STOP_FILE"
        fi
        ;;
    restart)
        # PF-183: both halves re-run this script and would repeat every
        # warning this invocation has already printed.
        PLAY_LAUNCHER_REEXEC=1 "$0" stop
        PLAY_LAUNCHER_REEXEC=1 "$0" start "$@"
        ;;
    status)
        # PF-212: for a bundle with Nuxt's server, a second line for it, and
        # exit 0 only when both run.
        down=0
        if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
            echo "Running (pid: $(cat "$PID_FILE"))"
        else
            echo "Not running"
            down=1
        fi
        if frontend_bundled; then
            if [ -f "$FRONTEND_PID_FILE" ] && kill -0 "$(cat "$FRONTEND_PID_FILE")" 2>/dev/null; then
                echo "Nuxt's server running (pid: $(cat "$FRONTEND_PID_FILE"))"
            else
                echo "Nuxt's server not running"
                down=1
            fi
        fi
        exit "$down"
        ;;
    pid)
        if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
            cat "$PID_FILE"
            # PF-212: Nuxt's server's pid on a second line, when it runs.
            if [ -f "$FRONTEND_PID_FILE" ] && kill -0 "$(cat "$FRONTEND_PID_FILE")" 2>/dev/null; then
                cat "$FRONTEND_PID_FILE"
            fi
        else
            echo "~ The application is not running"
            exit 1
        fi
        ;;
    out)
        if frontend_bundled && [ -f "$FRONTEND_LOG" ]; then
            exec tail -f logs/system.out "$FRONTEND_LOG"
        fi
        exec tail -f logs/system.out
        ;;
    secret)
        cmd_secret
        ;;
    aot-gen)
        cmd_aot_gen
        ;;
    help|--help|-h|"")
        cat <<EOF
Usage: ./play <command> [args]

Runtime commands:
  run                    Run the application in foreground
  start                  Start in background (writes pid file)
  stop                   Stop the running application
  restart                Restart the application
  status                 Print whether the application is running
  pid                    Print the pid of the running application
  out                    Tail logs/system.out

Setup commands:
  secret                 Generate application secret -> certs/.env
  aot-gen                Write the JDK's AOT cache (app.aot) for a faster start

Argument forwarding (same shape as the dev-time \`play\` shim):
  --%<id>                Set play.id (default: prod)
  --http.port=X          HTTP listen port
  --https.port=X         HTTPS listen port
  --pid-file=<path>      Override pid file (default: server.pid)

JVM options, forwarded to the spawned JVM in the order given:
  -X*  -XX:*  -Xlog:*  -D*  -javaagent:*  -agentlib:*
  --add-modules=*  --add-opens=*  --add-exports=*  --add-reads=*
  --enable-native-access=*  --enable-preview
  -ea[:*]  -da[:*]  -esa  -dsa
  -enableassertions[:*]  -disableassertions[:*]
  -enablesystemassertions  -disablesystemassertions
Long options are forwarded in the joined form only (--add-modules=a,b, not
--add-modules a,b). Any other argument is ignored, with a warning on stderr.
JVM flags are also taken from conf/application.conf, ahead of the command
line so that the command line wins: jvm.memory, javaagent.path, agentlib,
and jmx.port with jmx.hostname (a %<id>. entry beats the bare key). The JMX
agent requires a login and TLS (jmx.password.file, jmx.access.file,
jmx.ssl.config.file) unless jmx.authenticate=false / jmx.ssl=false.

AOT cache: aot-gen starts the application for real, with the arguments above
and its real configuration, waits until it listens (--http.port, else
http.port in application.conf, else 9000), has it serve GET / (or each path
of aot.training.paths, a comma-separated list) and stops it; the JVM writes
app.aot as it exits. run and start then pass -XX:AOTCache, ahead
of your own options so that those win. The cache fits one JDK build, one set
of JVM options and this bundle's jars: generate it on the host or in the image
build, and again after a JDK update, a JVM option change or a redeploy. A
cache that no longer fits is ignored with a warning. Not available from Git
Bash on Windows.

Nuxt's server: a bundle whose frontend sets ssr: true carries it at
frontend/.output and runs it beside Play. run and start start Play, wait until
it listens, then start `node frontend/.output/play1-server.mjs` on
frontend.host:frontend.port from application.conf (default 127.0.0.1:3000),
pointed at Play by NUXT_PLAY_BACKEND_URL; stop stops it first, through its
stop file, and status, pid and out cover it. Its pid file is <pid file
name>.frontend.pid, its output logs/frontend.out. It needs Node on PATH, of the
version the build named; run and start check that before starting anything.

Environment:
  PLAY_ID                Default play.id (overridden by --%<id>)
  PLAY_PID_FILE          Default pid file path
  PLAY_AOT_TIMEOUT       Seconds aot-gen waits for the application to listen
                         (default: 120)
  PLAY_FRONTEND_WAIT     Seconds run and start wait for Play to listen before
                         starting Nuxt's server anyway (default: 120)
  PLAY_NODE              The Node that runs Nuxt's server (default: node on PATH)
Variables the environment does not define are taken from certs/.env: one
KEY=VALUE per line, read as literal text (no shell expansion).

This bundle is self-contained: java 25+ is the only runtime dependency, and
Node as well for a bundle that carries Nuxt's server.
EOF
        ;;
    *)
        echo "play: unknown command '$CMD'. Run './play help' for usage." >&2
        exit 1
        ;;
esac
