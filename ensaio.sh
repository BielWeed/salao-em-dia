#!/usr/bin/env bash
# Instala a versao no ar, cadastra dados inventados, atualiza por cima e confere que nada se perdeu.
. ./versoes.sh
export PATH="$ANDROID_HOME/platform-tools:$PATH"
P=com.salaoemdia.app; RUIM=0
a() { adb -s emulator-5580 "$@"; }
sh() { a shell "$@" | tr -d '\r'; }
foto() { a exec-out screencap -p > "saida/$1.png"; }
tela() { sh uiautomator dump /sdcard/u.xml > /dev/null 2>&1; sh cat /sdcard/u.xml; }
textos() { tela | grep -o 'text="[^"]\+"' | sed 's/^text=//'; }
toca() { B=$(tela | grep -o "text=\"$1\"[^>]*bounds=\"[^\"]*\"" | ${2:-tail} -1 | grep -o 'bounds="[^"]*"' | grep -o '[0-9]\+' | tr '\n' ' '); set -- $B; if [ -z "$4" ]; then echo "nao achei"; return; fi; sh input tap $((($1+$3)/2)) $((($2+$4)/2)); }
abre() { sh monkey -p $P -c android.intent.category.LAUNCHER 1 > /dev/null 2>&1; sleep "${1:-12}"; }
versao() { sh dumpsys package $P | grep -m1 versionName | tr -d ' '; }
conta() { for t in services professionals professional_services clients appointments; do echo -n "$t=$(sh "sqlite3 /data/data/$P/databases/$BANCO 'select count(*) from $t' 2>&1" | tail -1) "; done; echo; }
confere() { if [ "$2" = "$3" ]; then echo "CERTO $1: $2"; else echo "ERRADO $1: veio '$2', esperado '$3'"; RUIM=1; fi; }
tem() { if textos | grep -qF "$2"; then echo "CERTO $1: aparece '$2'"; else echo "ERRADO $1: falta '$2'"; RUIM=1; textos | head -30; fi; }
novo_servico() { toca "+ Adicionar" head; sleep 3; toca "Nome do serviço"; sleep 2; sh input text "Corte"; sleep 2; sh input keyevent 4; sleep 2; toca "Adicionar serviço"; sleep 4; }
linhas() { for t in services professionals professional_services; do sh "sqlite3 /data/data/$P/databases/$BANCO 'select * from $t order by 1,2' 2>&1"; done; }

timeout 300 adb -s emulator-5580 wait-for-device
for i in $(seq 1 120); do [ "$(sh getprop sys.boot_completed 2>/dev/null)" = 1 ] && break; sleep 3; done
confere "celular ligado" "$(sh getprop sys.boot_completed)" 1
[ $RUIM = 0 ] || { echo "PARE: sem celular simulado"; exit 1; }
sh wm size; sh wm density; sleep 15; a root > /dev/null; sleep 5; a wait-for-device
a install "apk/velho/SalaoEmDia-$VELHA.apk" | tail -1
confere "versao antiga" "$(versao)" "versionName=$VELHA"
abre 20; foto 1-aberto; textos | head -20
echo "== cadastro na versao antiga"
toca "Salão"; sleep 3; novo_servico
foto 1b-servico; toca "+ Adicionar"; sleep 3; toca "Nome do profissional"; sleep 2; sh input text "Juliana"; sleep 2; sh input keyevent 4; sleep 2; foto 1c-equipe; toca "Adicionar profissional"; sleep 4
foto 2-cadastro; tem "antes de atualizar" "Corte"; tem "antes de atualizar" "Juliana"
sh ls /data/data/$P/databases
BANCO=$(sh ls /data/data/$P/databases | grep -E '^barber.*\.db$' | head -1); echo "banco $BANCO"; ANTES=$(conta); echo "antes $ANTES"; DADOS=$(linhas); echo "$DADOS"
if echo "$ANTES" | grep -qE '^services=[1-9][0-9]* professionals=[1-9][0-9]* professional_services=[1-9][0-9]* clients=[0-9]+ appointments=[0-9]+ ?$'; then echo "CERTO contagem lida"; else echo "ERRADO nao consegui contar o banco"; RUIM=1; fi
echo "== atualizacao por cima"
a logcat -c; a logcat -b crash -c
a install -r "apk/novo/SalaoEmDia-$NOVA.apk" | tail -1
confere "versao nova" "$(versao)" "versionName=$NOVA"
abre 20; toca "Salão"; sleep 4; foto 3-atualizado
tem "depois de atualizar" "Corte"; tem "depois de atualizar" "Juliana"
confere "linhas do banco" "$(conta)" "$ANTES"
confere "conteudo gravado" "$(linhas)" "$DADOS"
echo "== servico repetido"
novo_servico
tem "servico repetido" "Já existe um serviço com esse nome."; foto 4-repetido
sh input keyevent 4; sleep 3; tem "ao voltar" "Sair sem salvar?"; toca "Sair sem salvar"; sleep 3
echo "== fechar e abrir de novo"
sh am force-stop $P; abre 12; toca "Salão"; sleep 4; tem "reaberto" "Juliana"; foto 5-reaberto
confere "travamentos" "$(a logcat -d -b crash | grep -c "$P")" 0
confere "congelamentos" "$(a logcat -d | grep -c "ANR in $P")" 0
[ $RUIM = 0 ] && echo "ENSAIO PASSOU" || echo "ENSAIO COM ERRO"
exit $RUIM
