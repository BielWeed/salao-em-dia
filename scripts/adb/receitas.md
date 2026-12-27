# Receitas testadas — adb-copiloto
Todo bloco de shell começa com: `source scripts/adb/_env.sh && garantir_1_dispositivo`.
Formato de cada receita: Objetivo / Pré-requisitos / Comandos / Verificação de sucesso / Fallback.

## R0 — Pré-voo e reconexão
- Objetivo: exatamente 1 aparelho acessível.
- Comandos: `adbc devices -l` | sem fio: `adbc connect <IP>:5555` (o IP muda a cada reboot do celular).
- Verificação: `adb devices` lista 1 linha com estado `device`.
- Fallback: `/adb-recv`; NUNCA agir com 0 ou 2+ (com 2, exportar ADB_SERIAL ou desconectar um transporte: `adbc disconnect <ip>:5555`).

## R1 — VER (capturar e entender a tela)
- Comandos: `ver <tag>` → gera `.adb/ver/<tag>.png|.xml|.idx|.txt|.foco`.
- Verificação: PNG > 0 bytes lido VISUALMENTE + TXT numerado + `.foco` na janela esperada.
- Fallback: dump falhou (animação)? ver.sh já tenta 5x; se ainda falhar, decida pelo screenshot (canal visual) — e `adbc_sh input keyevent 111` fecha teclado/diálogo que atrapalhe.

## R2 — Abrir o app do projeto
- Comandos: `adbc_sh am start -n "$MAIN"`
- Verificação: `.foco` contém `com.salaoemdia.app`; R1 mostra a tela inicial.
- Fallback: `adbc_sh monkey -p "$PKG" -c android.intent.category.LAUNCHER 1`.

## R3 — Toque seguro
- Por índice do último snapshot: `tocar_idx 3` (elemento `[3]` do TXT mais recente).
- Por coordenada do dump ATUAL: `X,Y=$(centro "(x1,y1)-(x2,y2)")` e `tocar $X $Y`.
- Verificação: VER seguinte mostra o efeito. Fallback: nada mudou? re-VER, recalcular, máx. 2 retentativas. NUNCA tap cego em cadeia (antipadrão A1).

## R4 — Digitar texto (anti-corrupção em campos Compose)
- Pré-requisito: campo focado (VER confirmou).
- Comandos: `adbc_sh input text "texto%scom%sespacios"` — espaço é SEMPRE `%s`; aspas duplas obrigatórias; caracteres proibidos: `& < > ; " ' ( ) * \` — reescrever sem eles ou digitar em trechos; em Compose, digitar em TREÇOS CURTOS com VER entre eles.
- Preferencial (com acentos, atômico): se o ADBKeyboard estiver instalado e ativo (`ime set com.android.adbkeyboard/.AdbIME`): `adbc_sh am broadcast -a ADB_INPUT_TEXT --es msg 'Texto com acentos'`.
- Verificação: VER mostra o texto exato no campo (comparar trecho por trecho).
- Fallback: sobra/falta de char → `keyevent 123` (fim) + `keyevent 67` (del) por caractere; PROIBIDO apagar tudo e redigitar em rajada (foi o que corrompeu o campo na demo).

## R5 — Enviar mensagem no WhatsApp (receita principal)
- Pré-requisitos: conversa aberta ("Ikcous" no pessoal; bot roda no `com.whatsapp.w4b`).
- Ciclo: VER → tocar campo de mensagem → `input text` (R4) → `keyevent 111` (ESC fecha teclado) → VER → tocar botão ENVIAR (ENTER/66 NÃO envia).
- Verificação: campo vazio + a mensagem no fim da conversa (VER final).
- Fallback: botão enviar sumiu? tocar o campo de novo e repetir; máx. 3 ciclos.

## R6 — Teclas utilitárias
- 67 = del | 123 = fim da linha | 111 = ESC (fechar teclado/diálogo) | 66 = ENTER (só onde ENTER confirma, ex.: busca do WhatsApp — NUNCA para enviar mensagem).

## R7 — Reativar listener de notificações do projeto
- Comandos: `adbc_sh cmd notification disallow_listener "$LISTENER"`; sleep 2; `adbc_sh cmd notification allow_listener "$LISTENER"` (onde `$LISTENER` é `com.salaoemdia.app/com.barberflow.app.messaging.WhatsAppNotificationService`)
- **Na HyperOS, o cmd SÓ rebinda com o app em PRIMEIRO PLANO**: 1) `am start` do app; 2) ciclo disallow/allow; 3) `MSYS_NO_PATHCONV=1 cmd notification post -S bigtext -t teste tag "ping"` para forçar a conexão; 4) verificar. Se ainda não: toggle real em `android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS` → Salão em Dia (serviço "Salão em Dia — mensagens") → Desativar/Permitir (dialog "Perigo": radio + OK).
- A HyperOS pode MATAR o app em segundo plano (SmartPower) — antes de testar o bot, `am start` do app e considere `dumpsys deviceidle whitelist +com.salaoemdia.app`.
- Verificação: `dumpsys activity service $LISTENER` mostra `SERVICE ... pid=` (0 ServiceRecord em `dumpsys activity services` é normal quando o sistema ainda não conectou).
- Nota: às vezes o primeiro ciclo não rebinda na HyperOS — repetir uma vez (confiado em 20/09).

## R8 — Instalar o APK debug do projeto
- Comandos: `bash scripts/install-debug-apk.sh` (já exige 1 dispositivo e usa `install -r`).
- Verificação: `dumpsys package com.salaoemdia.app | grep -m1 versionName` + R2 abre a versão nova + `firstInstallTime` intacto.
- Fallback: falha de assinatura → relatar ao dono. PROIBIDO resolver com uninstall.

## R9 — Reabrir app após atualização (regra do listener)
- Após TODO `install -r`: R2 + verificar listener (dumpsys) → se 0 ServiceRecord: R7. Documentado em docs/VALIDATION_2026-09-19.md.

## R10 — Ciclo fechado de desenvolvimento (build → instala → abre → VER → log)
- Objetivo: dev autônomo — o agente compila, instala, testa e lê os logs sem abrir a IDE.
- Comandos (1 ciclo = 1 VER + 1 leitura de log; `ciclo.sh` já compila e instala via `scripts/install-debug-apk.sh` → `scripts/generate-debug-apk.sh`):
  1. (Opcional, para compilar separado antes) na raiz do repositório: `.\gradlew.bat :android-app:assembleDebug --console=plain` (no Git Bash: `./gradlew :android-app:assembleDebug --console=plain`)
  2. `bash scripts/adb/ciclo.sh` — limpa logcat, compila e faz `install -r` (valida 1 dispositivo), `am start`, regra do listener (R9/R7), VER `posdeploy` e triagem de log (AndroidRuntime:E, *:E com grep salaoemdia/barberflow/ANR).
- Verificação: `.foco` contém `com.salaoemdia.app`; log sem FATAL/crash; VER pós-deploy mostra a tela esperada.
- Fallback: crash no log → R11 ANTES de qualquer nova ação; erro de compilação → corrigir o Kotlin, nunca re-buildar em loop (máx. 3 ciclos).
- PROIBIDO: pular a leitura de log pós-instalação; re-buildar sem ler o erro.

## R11 — Triagem de crash/ANR
- Comandos: `adbc logcat -d -t 400 AndroidRuntime:E CRASH:E "*:S"` | se buffer perdido: `dumpsys dropbox --print | grep -A25 data_app_crash`.
- Fluxo: identificar a linha `com.barberflow.app` (namespace Kotlin) no stacktrace → mapear para o arquivo Kotlin → corrigir → voltar ao R10. Anexar o trecho do log ao relato.

## R12 — Emulador (quando existir AVD utilizável)
- Criar imagem/AVD via cmdline-tools do SDK (`sdkmanager "system-images;android-34;google_apis;x86_64"`; `avdmanager create avd`).
- Headless: `"$SDK/emulator/emulator.exe" -avd <nome> -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect` (janela só se o Gabriel quiser assistir — aí `scrcpy` serve de visor).
- Reset de estado: snapshots nomeados (`adb emu avd snapshot save/load base`). PROIBIDO `-wipe-data` e `avd snapshot del` no snapshot de base.
- PROIBIDO agir no emulador e no celular físico sem `-s`/ADB_SERIAL explícito quando os dois estiverem conectados (garantir_1_dispositivo não cobre emulador).

## R13 — Painel de decisão (comunicação com o Gabriel)
- Objetivo: pedir aprovação/escolha ao Gabriel por uma página HTML com botões (em vez de perguntas de chat).
- Comandos: `bash scripts/painel/abrir-painel.sh "Pergunta?" "Opção A" "Opção B" [--timeout N] [--port P]`
- Abre automaticamente no navegador do PC. Servidor TcpListener em `127.0.0.1` (loopback) com porta dinâmica por padrão (`-Port 0`, gravada em `-PortFile` e apagada após leitura), DETACHED fora da sandbox (via `Start-Process`). Autenticação em duas etapas por sessão: `POST /auth` valida `token=` no corpo (gravado em `-TokenFile` com ACL restrita e apagado após leitura) e emite cookie `painel_token` (`HttpOnly; SameSite=Lax`); `GET /` exige o cookie e injeta o token CSRF na página/header `X-Painel-Token`; `GET /decidir` exige o cookie e `X-Painel-Token`. (Não usa mais porta fixa `8777`, `?token=` nem `0.0.0.0`.)
- Verificação: saída JSON `{"decisao": "...", "hora": "..."}` (também em `.adb/painel/decisao.json`).
- Quando usar: ANTES de qualquer ação no celular físico que o Gabriel não tenha pedido explicitamente; decisões de produto (estilo, mensagens); aviso de teste final.
- Fallback: TIMEOUT → NÃO agir no celular; relatar no chat e seguir o trabalho no emulador.

## R14 — Build do APK debug (ativação offline)
- O `gradlew` no Git Bash exige `export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"` (ou JDK 17 compatível; sem isso falha com "Please set the JAVA_HOME").
- Não há variáveis de servidor: a chave pública de licenciamento fica versionada em `android-app/licensing-keys.json`.
- APK sai em `android-app/build/outputs/apk/debug/android-app-debug.apk` (nome do módulo, NÃO app-debug.apk).
- Verificação: o app abre direto na área de trabalho (sem login); a tela **Instalação › Ativação** exibe o código do aparelho e aceita o código gerado por `Gerar-Codigo-Salao-em-Dia.bat`.
- Instalar no alvo: `adb -s <serial> install -r <apk>` (install-debug-apk.sh exige 1 dispositivo só — com emulador + celular, usar -s direto).

## R15 — (Obsoleta em 15/12/2026)
- Removida: o produto passou a venda única sem servidor (ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`).

## R16 — Stack Linux+GUI+ZCode no celular (20/09/2026)
- Arquitetura: Termux (bot Baileys detached, `bash /sdcard/phone-stack/01-start-bot.sh`, pid em ~/.bot-logs/bot.pid) + Debian proot (XFCE + TigerVNC + noVNC). Scripts em /sdcard/phone-stack/ (fonte: projeto/termux/phone-stack/).
- GUI: `bash /sdcard/phone-stack/12-start-gui.sh` → Chrome do celular em `http://127.0.0.1:6080/vnc.html?autoconnect=1`, senha VNC `bf2026` (usuário Debian `xfce-user`/`bf2026`).
- ZCode 3.14.0 arm64 (.deb oficial zcode.z.ai) instalado no Debian; lançar: `bash /sdcard/phone-stack/04b-run-zcode.sh` (wrapper /usr/local/bin/start-zcode com --no-sandbox --disable-gpu, DISPLAY=:1).
- Controle agente→celular: `input text` + keyevent 62/66 no Termux (apenas `bash /sdcard/...sh`); leitura = screenshot; entrega = adb push. Ctrl+C NÃO chega (keycombination falha); parar foreground = force-stop com.termux.
- Bloqueios HyperOS encontrados: instalar APK via ADB = INSTALL_FAILED_USER_RESTRICTED (precisa toggle "Instalar via USB" do dono); pm disable-user idem. Termux:X11 APK ficou bloqueado → rota noVNC no Chrome (funciona sem APK nenhum).
- Otimização aplicada: animações 0.5, AOD off, trim-caches, whitelist Termux (reversível: settings put global X 1.0 / doze_always_on 1).
