#!/usr/bin/env bash
set -Eeuo pipefail
source "$(dirname "$0")/_common.sh"
# TEST_SOMENTE (so o CI usa; local roda tudo): "android" = so os testes unitarios do app (o CI os divide em fatias
# com TEST_SHARD/TEST_SHARDS, ver android-app/build.gradle.kts); "outros" = o resto (licensing-core, license-tool e
# os testes de contrato). Sem a variavel, roda tudo, como sempre.
contratos() {
  local cand py=""
  while IFS= read -r cand; do
    case "$cand" in
      */Microsoft/WindowsApps/*) continue ;;
    esac
    if "$cand" -c 'import sys; raise SystemExit(0 if sys.version_info[0] == 3 else 1)' >/dev/null 2>&1; then
      py="$cand"
      break
    fi
  done < <(type -aP python python3 2>/dev/null || true)
  if [[ -n "$py" ]]; then
    "$py" -B -m unittest discover -s "$ROOT_DIR/contracts/tests" -v
  elif command -v py >/dev/null 2>&1 && py -3 -c 'import sys; raise SystemExit(0 if sys.version_info[0] == 3 else 1)' >/dev/null 2>&1; then
    py -3 -B -m unittest discover -s "$ROOT_DIR/contracts/tests" -v
  else
    die "Python was not found. Install Python 3 to run contract tests."
  fi
}
case "${TEST_SOMENTE:-}" in
  "")
    run_gradle :licensing-core:test :license-tool:test testDebugUnitTest
    contratos
    ;;
  android)
    run_gradle :android-app:testDebugUnitTest
    ;;
  outros)
    run_gradle :licensing-core:test :license-tool:test
    contratos
    ;;
  *)
    die "TEST_SOMENTE invalido: '${TEST_SOMENTE}'. Use 'android', 'outros' ou deixe vazio."
    ;;
esac
