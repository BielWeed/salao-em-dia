#!/usr/bin/env bash
# Roda os 5 casos no simulado, cada um com o app instalado limpo. Uso: bash roda.sh controle|conserto
set -u
ALVO=$1
S=$(cd "$(dirname "$0")" && pwd)
A="adb -s emulator-5580"
P=com.salaoemdia.app
O=saida; mkdir -p "$O"

timeout 600 $A wait-for-device
for i in $(seq 1 200); do [ "$($A shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break; sleep 3; done
SDK=$($A shell getprop ro.build.version.sdk | tr -d '\r')
echo "imagem: API $SDK, Android $($A shell getprop ro.build.version.release | tr -d '\r'), $($A shell getprop ro.build.fingerprint | tr -d '\r')"
[ "$SDK" = 36 ] || { echo "FALHOU: a imagem nao e API 36"; exit 1; }
$A logcat -G 16M
$A shell svc power stayon true; $A shell input keyevent 224; $A shell wm dismiss-keyguard
for k in notification_cooldown_enabled notification_cooldown_all; do echo "ajuste $k = $($A shell settings get system $k | tr -d '\r') (null = padrao)"; done
echo "nao perturbe (zen_mode) = $($A shell settings get global zen_mode | tr -d '\r')"
sleep 90

for c in 1 2 3 4 5; do
  # Os 70 s entre avisos valem tambem na virada de um caso para o outro (fora do "descanso" de 60 s).
  [ $c = 1 ] || sleep 70
  echo; echo "######## caso $c"
  $A uninstall $P.test > /dev/null 2>&1; $A uninstall $P > /dev/null 2>&1
  $A install apk/app.apk | tail -1
  $A install apk/teste.apk | tail -1
  $A shell pm grant $P android.permission.POST_NOTIFICATIONS
  # So no caso 5: sem isto o Android recusa subir servico em primeiro plano com o app fechado.
  if [ $c = 5 ]; then $A shell cmd deviceidle whitelist +$P; fi
  $A logcat -b all -c; sleep 2
  $A logcat -v epoch -b events -s notification_alert:* notification_autogrouped:* notification_canceled:* > "$O/caso$c-eventos.log" &
  E=$!
  $A logcat -v epoch -s SOMENSAIO:I > "$O/caso$c-marcas.log" &
  M=$!
  timeout 420 $A shell am instrument -w -e class com.barberflow.app.messaging.SomAndroid16EnsaioTest#caso$c $P.test/androidx.test.runner.AndroidJUnitRunner > "$O/caso$c-instr.log" 2>&1 &
  I=$!
  lidos=0
  while kill -0 $I 2>/dev/null; do
    n=$(grep -c 'LEIA passo=' "$O/caso$c-marcas.log")
    if [ "$n" -gt "$lidos" ]; then lidos=$n; $A shell dumpsys notification --noredact > "$O/caso$c-dumpsys-passo$n.txt"; fi
    sleep 1
  done
  wait $I
  sleep 3
  kill $E $M 2>/dev/null
  cat "$O/caso$c-instr.log" | tr -d '\r' | grep -v '^$' | head -30
done
$A uninstall $P.test > /dev/null 2>&1; $A uninstall $P > /dev/null 2>&1

python3 "$S/veredito.py" "$ALVO" "$O"
