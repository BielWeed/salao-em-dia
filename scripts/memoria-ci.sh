#!/usr/bin/env bash
# So o CI usa (roda em segundo plano durante os testes): a cada minuto, a memoria do runner e os 3 processos que mais
# ocupam RAM, para saber QUEM comeu a memoria se o runner cair de novo (21/12/2026: caiu duas vezes sem log).
# Se um Gradle Test Executor ficar vivo com RSS estavel (<= 2 MB) por >= 4-5 min (5 checagens consecutivas), captura threads/jstack 1x por PID.
# Uso: ./scripts/memoria-ci.sh &
INTERVAL_SECS="${MEMORIA_CI_INTERVAL:-60}"
STALL_CHECKS="${MEMORIA_CI_STALL_CHECKS:-5}"
STALL_DELTA_KB=$(( ${MEMORIA_CI_STALL_DELTA_MB:-2} * 1024 ))

SLEEP_PID=""
trap 'if [[ -n "$SLEEP_PID" ]]; then kill "$SLEEP_PID" 2>/dev/null || true; wait "$SLEEP_PID" 2>/dev/null || true; fi; exit 0' TERM INT

declare -A RSS_BASE=()
declare -A STALL_COUNT=()
declare -A STALL_DUMPED=()

capturar_stall_pid() {
  local pid="$1"
  local rss_mb="$2"
  local checks="$3"
  local ps_threads="" jstack_out=""

  ps_threads="$(ps -L -p "$pid" -o tid,stat,comm 2>/dev/null || true)"
  if command -v jstack >/dev/null 2>&1; then
    if command -v timeout >/dev/null 2>&1; then
      jstack_out="$(timeout -k 5 15 jstack -l "$pid" 2>/dev/null || true)"
    else
      jstack_out="$(jstack -l "$pid" 2>/dev/null || true)"
    fi
  fi

  if [[ -n "$ps_threads" || -n "$jstack_out" ]]; then
    printf 'MEM STALL pid=%s rss=%sMB checks=%s\n' "$pid" "$rss_mb" "$checks"
    if [[ -n "$ps_threads" ]]; then
      printf '%s\n' "$ps_threads"
    fi
    if [[ -n "$jstack_out" ]]; then
      printf '%s\n' "$jstack_out"
    fi
  fi
}

while true; do
  sleep "$INTERVAL_SECS" </dev/null >/dev/null 2>&1 &
  SLEEP_PID=$!
  wait "$SLEEP_PID" || break
  SLEEP_PID=""

  free -m 2>/dev/null | awk 'NR==2{print "MEM usado="$3"MB disponivel="$7"MB"}' || true
  ps_out="$(ps -eo pid=,rss=,args= -ww --sort=-rss 2>/dev/null || true)"
  printf '%s\n' "$ps_out" | head -3 | awk 'NF >= 3 {
    nome = $3
    if ($0 ~ /Gradle Test Executor/) nome = "java(processo de teste)"
    else if ($0 ~ /GradleDaemon|GradleWrapperMain|gradle-launcher/) nome = "java(gradle)"
    printf "MEM   top RSS=%dMB %s\n", $2 / 1024, nome
  }'

  unset seen_pids
  declare -A seen_pids=()
  while read -r pid rss_kb; do
    [[ -n "$pid" && -n "$rss_kb" ]] || continue
    seen_pids["$pid"]=1

    if [[ -z "${RSS_BASE[$pid]:-}" ]]; then
      RSS_BASE["$pid"]="$rss_kb"
      STALL_COUNT["$pid"]=1
    else
      diff_kb=$(( rss_kb - RSS_BASE["$pid"] ))
      if (( diff_kb < 0 )); then
        diff_kb=$(( -diff_kb ))
      fi
      if (( diff_kb <= STALL_DELTA_KB )); then
        STALL_COUNT["$pid"]=$(( STALL_COUNT["$pid"] + 1 ))
      else
        RSS_BASE["$pid"]="$rss_kb"
        STALL_COUNT["$pid"]=1
      fi
    fi

    # Dispara uma unica vez apos >= 4-5 min (5 checagens consecutivas) com RSS estavel.
    if (( STALL_COUNT["$pid"] >= STALL_CHECKS )) && [[ -z "${STALL_DUMPED[$pid]:-}" ]]; then
      STALL_DUMPED["$pid"]=1
      capturar_stall_pid "$pid" "$(( rss_kb / 1024 ))" "${STALL_COUNT[$pid]}"
    fi
  done < <(printf '%s\n' "$ps_out" | awk '($3 ~ /(^|\/)java$/ || $0 ~ /org\.gradle\.process\.internal\.worker\.GradleWorkerMain/) && /Gradle Test Executor/ && $1 ~ /^[0-9]+$/ && $2 ~ /^[0-9]+$/ { print $1, $2 }')

  for pid in "${!RSS_BASE[@]}"; do
    if [[ -z "${seen_pids[$pid]:-}" ]]; then
      unset "RSS_BASE[$pid]" "STALL_COUNT[$pid]" "STALL_DUMPED[$pid]"
    fi
  done
  unset seen_pids
done
