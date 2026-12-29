#!/usr/bin/env bash
# adb-copiloto — passo VER. Uso: bash scripts/adb/ver.sh [tag]
# Gera .adb/ver/<tag>.png | .xml | .txt (numerado p/ humano) | .idx (numerado p/ tocar_idx) | .foco
set -Eeuo pipefail
source "$(dirname "$0")/_env.sh"
garantir_1_dispositivo

tag="${1:-$(date +%H%M%S)}"; mkdir -p "$DIR_VER"

# 1) Screenshot (exec-out evita corrupção de binário por CRLF no Git Bash)
tmp_png="$(mktemp "$DIR_VER/.screencap.XXXXXX")"
trap 'rm -f "${tmp_png:-}"' EXIT
trap 'rm -f "${tmp_png:-}"; trap - INT; kill -INT $$' INT
trap 'rm -f "${tmp_png:-}"; trap - TERM; kill -TERM $$' TERM
if ! adbc exec-out screencap -p > "$tmp_png" || [[ ! -s "$tmp_png" ]]; then
  echo "ERRO: falha ao capturar screenshot (adb falhou ou PNG vazio)." >&2
  exit 1
fi
mv -f "$tmp_png" "$DIR_VER/$tag.png"
tmp_png=""

# 2) Dump de UI com retentativas (falha com "null root node" em animação — padrão conhecido)
rm -f "$DIR_VER/$tag.xml" "$DIR_VER/$tag.idx" "$DIR_VER/$tag.txt"
ok=0
adbc_sh "rm -f /sdcard/adb-copiloto-uidump.xml" >/dev/null 2>&1 || true
for i in 1 2 3 4 5; do
  adbc_sh "rm -f /sdcard/adb-copiloto-uidump.xml" >/dev/null 2>&1 || true
  out="$(adbc_sh "uiautomator dump /sdcard/adb-copiloto-uidump.xml" 2>&1 || true)"
  if echo "$out" | grep -qi "null root node\|could not get idle state"; then sleep 1; continue; fi
  if ! echo "$out" | grep -qiE "UI (hierchary|hierarchy) dumped to"; then sleep 1; continue; fi
  if adbc_sh "cat /sdcard/adb-copiloto-uidump.xml" 2>/dev/null > "$DIR_VER/$tag.xml" \
     && [[ -s "$DIR_VER/$tag.xml" ]]; then ok=1; break; fi
  sleep 1
done
adbc_sh "rm -f /sdcard/adb-copiloto-uidump.xml" >/dev/null 2>&1 || true
[[ "$ok" = "1" ]] || echo "AVISO: dump indisponível (tela em animação). Decida pelo screenshot." >&2

# 3) Extração: linhas numeradas "n|texto|desc|bounds|cx|cy" — só elementos com texto/desc (anti-ruído)
if [[ "$ok" = "1" && -s "$DIR_VER/$tag.xml" ]]; then
  perl -pe 's/>\s*</>\n</g' "$DIR_VER/$tag.xml" \
    | perl -ne '
        if (/(?:^|\s)text="([^"]*)"/)         { $t=$1 } else { $t="" }
        if (/(?:^|\s)content-desc="([^"]*)"/) { $d=$1 } else { $d="" }
        $t =~ s/\r//g; $d =~ s/\r//g;
        $t =~ tr/|/\//; $d =~ tr/|/\//;
        if (/(?:^|\s)bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/) {
          $cx=int(($1+$3)/2); $cy=int(($2+$4)/2);
          printf "%d|%s|%s|(%d,%d)-(%d,%d)|%d|%d\n",++$n,$t,$d,$1,$2,$3,$4,$cx,$cy if $t ne "" or $d ne ""
        }' > "$DIR_VER/$tag.idx"
fi
# TXT legível (mesma ordem)
if [[ -s "$DIR_VER/$tag.idx" ]]; then
  awk -F'|' '{gsub(/\r/,""); printf "[%s] t=%s d=%s %s (%s,%s)\n",$1,$2,$3,$4,$5,$6}' "$DIR_VER/$tag.idx" > "$DIR_VER/$tag.txt"
fi

# 4) Foco atual (prova em qual app/tela estamos)
dumpsys_out="$(adbc_sh dumpsys window)"
foco=""
rc=0
foco="$(grep -m1 mCurrentFocus <<< "$dumpsys_out")" || rc=$?
if [[ "$rc" -gt 1 ]]; then
  exit "$rc"
fi
if [[ "$rc" -eq 0 ]]; then
  printf '%s\n' "$foco" > "$DIR_VER/$tag.foco"
else
  : > "$DIR_VER/$tag.foco"
fi

echo "$DIR_VER/$tag.png"
