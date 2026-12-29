#!/usr/bin/env bash
# Baixa as imagens Android que o Robolectric usa ANTES dos testes, com repeticao, dois enderecos e conferencia do sha512.
# Sem isto o proprio Robolectric baixa durante os testes, sem repetir: em 16 e 22/12/2026 um tropeco do Maven Central
# reprovou rodadas inteiras ("Failed to fetch maven artifact"). O cache do Actions nao resolvia: um ramo novo nao enxerga
# o cache dos outros, e so ficava guardado o que a primeira fatia a terminar tinha usado.
# Faltando alguma versao aqui (outro sdk num teste, Robolectric novo), o Robolectric baixa sozinho, como antes.
set -u
# Sem --retry do curl: com resposta 429 (pedidos demais) ele obedece ao Retry-After e ficou parado mais de 30 minutos (22/12).
# O espelho do Google vem primeiro porque e o Maven Central que responde 429 as maquinas do GitHub.
ENDERECOS="https://maven-central.storage-download.googleapis.com/maven2 https://repo1.maven.org/maven2"
PASTA=org/robolectric/android-all-instrumented
VERSOES="8.0.0_r4-robolectric-r1-i7 8.1.0-robolectric-4611349-i7 9-robolectric-4913185-2-i7 11-robolectric-6757853-i7
12-robolectric-7732740-i7 13-robolectric-9030017-i7 14-robolectric-10818077-i7 15-robolectric-12650502-i7"

sha512_valido() { # arquivo arquivo_sha512
  local arq=$1 sha=$2 hash
  [ -f "$arq" ] && [ -f "$sha" ] || return 1
  hash=$(tr -d '\r\n' < "$sha" | cut -c1-128)
  [ "${#hash}" -eq 128 ] || return 1
  printf '%s  %s\n' "$hash" "$arq" | sha512sum -c --status -
}

baixa() { # versao
  local v=$1 d="$HOME/.m2/repository/$PASTA/$1" nome="android-all-instrumented-$1" base f ok
  mkdir -p "$d"
  for f in "$nome.pom" "$nome.jar"; do
    if sha512_valido "$d/$f" "$d/$f.sha512"; then continue; fi
    ok=nao
    for volta in 1 2 3; do
      for base in $ENDERECOS; do
        curl -fsS --connect-timeout 15 --max-time 120 -o "$d/$f.sha512" "$base/$PASTA/$v/$f.sha512" || continue
        curl -fsS --connect-timeout 15 --max-time 120 -o "$d/$f.parte" "$base/$PASTA/$v/$f" || continue
        if sha512_valido "$d/$f.parte" "$d/$f.sha512"; then
          mv "$d/$f.parte" "$d/$f"; ok=sim; break 2
        fi
        echo "$f de $base veio diferente do sha512"
      done
      sleep $((volta * 10))
    done
    if [ $ok = nao ]; then rm -f "$d/$f.parte" "$d/$f.sha512"; echo "NAO BAIXOU $f"; return 1; fi
  done
  echo "ok $v"
}

pids=""
for v in $VERSOES; do baixa "$v" & pids="$pids $!"; done
falhou=0
for p in $pids; do wait "$p" || falhou=1; done
exit $falhou
