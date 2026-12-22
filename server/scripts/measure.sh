#!/usr/bin/env bash
# TEMPORARY: RSS / startup measurement of the server (Linux only, reads /proc). Load: scripts/load-test.mjs.
# Usage: measure.sh <label> <port> <server command...>
# Env: JAVA_OPTS is passed through to the JVM start script. Prints one JSON line.
set -euo pipefail

label="$1"; port="$2"; shift 2
script_directory="$(cd "$(dirname "$0")" && pwd)"
data_directory="$(mktemp -d)"
base_url="http://127.0.0.1:${port}"

read_status_kb() { awk -v key="$2:" '$1 == key { print $2 }' "/proc/$1/status"; }
# utime + stime in clock ticks (fields 14 and 15 of /proc/<pid>/stat; the command name has no spaces here).
read_cpu_ticks() { awk '{ print $14 + $15 }' "/proc/$1/stat"; }
ticks_per_second=$(getconf CLK_TCK)

start_nanos=$(date +%s%N)
HIKI_PORT="$port" HIKI_DATA_DIR="$data_directory" "$@" > "$data_directory/server.log" 2>&1 &
server_pid=$!
trap 'kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; rm -rf "$data_directory"' EXIT

for attempt in $(seq 1 3000); do
    curl -s -o /dev/null "$base_url/api/v1/health" && break
    kill -0 "$server_pid" 2>/dev/null || { echo "{\"label\":\"$label\",\"error\":\"server exited\"}"; exit 1; }
    sleep 0.005
done
startup_millis=$(( ($(date +%s%N) - start_nanos) / 1000000 ))

idle_start_ticks=$(read_cpu_ticks "$server_pid")
sleep 3
idle_rss_kb=$(read_status_kb "$server_pid" VmRSS)
idle_cpu_ticks=$(( $(read_cpu_ticks "$server_pid") - idle_start_ticks ))

load_start_ticks=$(read_cpu_ticks "$server_pid")
token="$(tr -d '\n' < "$data_directory/server-token")"
timeout 300 node "$script_directory/load-test.mjs" "$base_url" "$token" "${POST_COUNT:-20000}" 10 16 > "$data_directory/load.json" &
load_pid=$!
peak_sampled_rss_kb=0
peak_threads=0
while kill -0 "$load_pid" 2>/dev/null; do
    current_rss_kb=$(read_status_kb "$server_pid" VmRSS)
    current_threads=$(read_status_kb "$server_pid" Threads)
    (( current_rss_kb > peak_sampled_rss_kb )) && peak_sampled_rss_kb=$current_rss_kb
    (( current_threads > peak_threads )) && peak_threads=$current_threads
    sleep 0.1
done
wait "$load_pid" || { echo "{\"label\":\"$label\",\"error\":\"load test failed or timed out\"}"; exit 1; }
load_cpu_ticks=$(( $(read_cpu_ticks "$server_pid") - load_start_ticks ))
after_load_rss_kb=$(read_status_kb "$server_pid" VmRSS)
high_water_kb=$(read_status_kb "$server_pid" VmHWM)
settle_start_ticks=$(read_cpu_ticks "$server_pid")
sleep 10
settled_rss_kb=$(read_status_kb "$server_pid" VmRSS)
settle_cpu_ticks=$(( $(read_cpu_ticks "$server_pid") - settle_start_ticks ))
threads=$(read_status_kb "$server_pid" Threads)
database_kb=$(du -sk "$data_directory" | cut -f1)
load_average=$(cut -d' ' -f1 /proc/loadavg)

printf '{"label":"%s","startupMs":%d,"idleRssMb":%.1f,"peakSampledRssMb":%.1f,"afterLoadRssMb":%.1f,"hwmMb":%.1f,"settled10sRssMb":%.1f,"threads":%d,"peakThreads":%d,"loadAverage":%s,"dataDirMb":%.1f,"idleCpuPercent":%.1f,"loadCpuSeconds":%.1f,"settleCpuPercent":%.1f,"load":%s}\n' \
    "$label" "$startup_millis" "$(bc -l <<< "$idle_rss_kb/1024")" "$(bc -l <<< "$peak_sampled_rss_kb/1024")" \
    "$(bc -l <<< "$after_load_rss_kb/1024")" "$(bc -l <<< "$high_water_kb/1024")" \
    "$(bc -l <<< "$settled_rss_kb/1024")" "$threads" "$peak_threads" "$load_average" "$(bc -l <<< "$database_kb/1024")" \
    "$(bc -l <<< "100*$idle_cpu_ticks/$ticks_per_second/3")" "$(bc -l <<< "$load_cpu_ticks/$ticks_per_second")" \
    "$(bc -l <<< "100*$settle_cpu_ticks/$ticks_per_second/10")" "$(cat "$data_directory/load.json")"
