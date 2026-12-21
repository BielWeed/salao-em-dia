#!/usr/bin/env bash
# So o CI usa (roda em segundo plano durante os testes): a cada minuto, a memoria do runner e os 3 processos que mais
# ocupam RAM, para saber QUEM comeu a memoria se o runner cair de novo (21/12/2026: caiu duas vezes sem log).
# Uso: ./scripts/memoria-ci.sh &
while sleep 60; do
  free -m | awk 'NR==2{print "MEM usado="$3"MB disponivel="$7"MB"}'
  ps -eo rss=,args= --sort=-rss | head -3 | awk '{
    nome = $2
    if ($0 ~ /Gradle Test Executor/) nome = "java(processo de teste)"
    else if ($0 ~ /GradleDaemon|GradleWrapperMain|gradle-launcher/) nome = "java(gradle)"
    printf "MEM   top RSS=%dMB %s\n", $1 / 1024, nome
  }'
done
