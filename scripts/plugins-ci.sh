#!/usr/bin/env bash
# Resolve os plugins do Gradle antes de compilar, com repeticao. De vez em quando o repositorio nao responde a um deles
# ("Plugin [id: 'com.google.devtools.ksp'...] was not found") e a rodada inteira caia por isso. Depois de achados, ficam
# guardados na maquina. Se nao der em 4 vezes, o passo falha e mostra o motivo.
set -eu
cd "$(dirname "$0")/.." || exit 1
# Copia do Maven Central em primeiro lugar, para este passo e para os seguintes. Fora da CI nao mexe na pasta do usuario.
if [ "${CI:-}" = true ]; then
  mkdir -p "$HOME/.gradle/init.d"
  cp scripts/espelho-maven.init.gradle "$HOME/.gradle/init.d/espelho-maven.init.gradle"
fi
PLUGINS=nao
for volta in 1 2 3 4; do
  if ./gradlew help -q --console=plain; then echo "plugins ok (volta $volta)"; PLUGINS=sim; break; fi
  if [ "$volta" -lt 4 ]; then echo "volta $volta falhou, tentando de novo"; sleep $((volta * 15)); fi
done
if [ "$PLUGINS" != sim ]; then exit 1; fi
# As bibliotecas tambem: o Maven recusa (429) quando varias maquinas pedem o mesmo arquivo juntas, e a rodada caia no meio.
# Se nao der, a compilacao tenta de novo sozinha e mostra o erro: este passo nao derruba nada.
for volta in 1 2 3 4 5; do
  if ./gradlew -I scripts/baixar-bibliotecas.init.gradle :android-app:baixarBibliotecas -q --console=plain; then
    echo "bibliotecas ok (volta $volta)"; exit 0
  fi
  if [ "$volta" -lt 5 ]; then echo "volta $volta das bibliotecas falhou, tentando de novo"; sleep $((volta * 15 + RANDOM % 20)); fi
done
echo "bibliotecas: nao deu em 5 voltas; a compilacao vai tentar"
