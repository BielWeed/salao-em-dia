#!/usr/bin/env bash
# Resolve os plugins do Gradle antes de compilar, com repeticao. De vez em quando o repositorio nao responde a um deles
# ("Plugin [id: 'com.google.devtools.ksp'...] was not found") e a rodada inteira caia por isso. Depois de achados, ficam
# guardados na maquina. Se nao der em 4 vezes, o passo falha e mostra o motivo.
set -u
for volta in 1 2 3 4; do
  if ./gradlew help -q --console=plain; then echo "plugins ok (volta $volta)"; exit 0; fi
  if [ "$volta" -lt 4 ]; then echo "volta $volta falhou, tentando de novo"; sleep $((volta * 15)); fi
done
exit 1
