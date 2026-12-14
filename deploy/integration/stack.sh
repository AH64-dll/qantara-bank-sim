#!/usr/bin/env bash
# Loopback D2 stack helpers: start/stop/restart DayServer against isolated local PostgreSQL + Keycloak.
# Enforces simulated-only adapters and loopback-only binding.
set -euo pipefail

[[ "${PAYMENT_ADAPTER-simulated}" = simulated && "${MESSAGE_ADAPTER-simulated}" = simulated && -z "${PAYMENT_URL:-}" && -z "${MESSAGE_URL:-}" ]] || {
    echo 'Only simulated adapters are supported' >&2
    exit 2
}

start_day_server() {
    local runtime_dir="$1"
    local cp="$2"
    local web_dir="$3"
    local pause_after_roll="${4:-false}"
    local port_file="$runtime_dir/http.port"
    local pid_file="$runtime_dir/server.pid"
    local log_file="$runtime_dir/server.log"

    rm -f "$port_file"
    BANK_KEY_DIR="$runtime_dir/keys" \
    BANK_WEB_DIR="$web_dir" \
    BANK_HTTP_PORT="${BANK_HTTP_PORT:-0}" \
    BANK_PORT_FILE="$port_file" \
    BANK_CLOSE_PAUSE_AFTER_ROLL="$pause_after_roll" \
    java -cp "$cp" bank.bootstrap.DayServer >>"$log_file" 2>&1 &
    local pid=$!
    echo "$pid" >"$pid_file"

    for ((i = 0; i < 60; i++)); do
        if [[ -s "$port_file" ]]; then
            local port
            port=$(cat "$port_file")
            if curl -fsS --max-time 2 "http://127.0.0.1:$port/health" >/dev/null 2>&1; then
                export BANK_HTTP_PORT="$port"
                export BANK_ORIGIN="http://127.0.0.1:$port"
                return 0
            fi
        fi
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "DayServer exited early; see $log_file" >&2
            tail -n 40 "$log_file" >&2 || true
            return 1
        fi
        sleep 0.25
    done
    echo "Timed out waiting for DayServer readiness" >&2
    return 1
}

stop_day_server() {
    local runtime_dir="$1"
    local signal="${2:-TERM}"
    local pid_file="$runtime_dir/server.pid"
    if [[ -f "$pid_file" ]]; then
        local pid
        pid=$(cat "$pid_file")
        if kill -0 "$pid" 2>/dev/null; then
            kill "-$signal" "$pid" 2>/dev/null || true
            for ((i = 0; i < 30; i++)); do
                kill -0 "$pid" 2>/dev/null || break
                sleep 0.1
            done
            kill -9 "$pid" 2>/dev/null || true
        fi
        rm -f "$pid_file"
    fi
}
