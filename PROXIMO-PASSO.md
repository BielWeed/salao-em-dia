# Salão em Dia — por onde continuar

Atualizado em 16/12/2026 para o produto **Salão em Dia** (`com.salaoemdia.app`), derivado do Barber Flow.
O histórico anterior continua no git (`git log -- PROXIMO-PASSO.md`).

## Como o produto funciona agora (ativação offline, sem servidor)

- Não existe login nem servidor. O salão ativa o aparelho com um código (licença definitiva de
  compra única ou plano pago de 1, 3 ou 6 meses, além do teste grátis).
- O app abre direto na agenda. O **robô do WhatsApp** só liga depois que o app é **ativado**.
- Ativar = o salão manda o **código do aparelho** para você, e você devolve um **código de
  ativação**. Esse código só funciona **naquele celular** — o código de venda permanente vale para
  sempre, e também há códigos com prazo (teste grátis de 7 dias no `.bat` ou 1 a 30 dias na
  ferramenta, e planos pagos de 1, 3 ou 6 meses).
- Quem emite os códigos é só você, com a **pasta de chaves** `SalaoEmDia-Licencas`
  (`%USERPROFILE%\Documents\SalaoEmDia-Licencas`). Essa pasta **nunca** vai para o git, para o
  WhatsApp nem para a internet — e nunca deve ser misturada com a pasta do Barber Flow.

## Receita 1 — vender: gerar o código de ativação

1. O salão instala o **APK de venda** (receita 2) no celular e abre o app.
2. Quem está configurando abre **Instalação › Ativação** (pílula **Instalação**, no alto à direita;
   o primeiro item da lista, "Ativar o aparelho", também leva lá) e toca em **Enviar pelo WhatsApp**
   (ou **Copiar**). Isso manda para você o código do aparelho, parecido com
   `GR9T-PAS9-3J6K-Q96N-01C6-M800-V8QA`.
3. No seu computador, abra a pasta do projeto `salao-app` e dê **duplo clique** em
   `Gerar-Codigo-Salao-em-Dia.bat`.
4. Na janela preta: primeiro escolha o tipo digitando de **1** a **5** e apertando **Enter**
   (`1` = Permanente, `2` = Teste grátis de 7 dias, `3` = Mensal de 1 mês, `4` = Trimestral de
   3 meses, `5` = Semestral de 6 meses). Depois cole o código do aparelho e aperte **Enter**, e
   digite o nome do cliente (opcional, pode deixar em branco) e aperte **Enter**. Nos planos
   `3`, `4` e `5`, se o aparelho já tiver plano pago válido no registro, ele pergunta se o novo
   código soma (`S`) ou conta de hoje (`N`).
5. Aparece **"PRONTO! O codigo ... foi COPIADO"**. Abra o WhatsApp do cliente, cole (**Ctrl + V**) e
   envie. É um texto longo, e está certo ser longo.
6. No celular do salão, copie a mensagem, abra **Instalação › Ativação**, toque em **Colar** e
   depois em **Ativar**. Pode colar a mensagem inteira, com "Pronto, tá liberado" junto: o app acha
   o código sozinho. Deve aparecer **"Pronto! Salão em Dia ativado neste aparelho."**
7. Cada código emitido fica anotado em `SalaoEmDia-Licencas\registro.csv` (`data`, `cliente`,
   `codigo_aparelho`, `license_id`, `codigo_ativacao`, `tipo` e `vence`).

Se aparecer **"Este código é de outro aparelho"**: o código de ativação foi feito para outro
celular. Peça o código do aparelho de novo (em **Instalação › Ativação** do celular certo) e gere outro.

Na primeira vez depois de uma atualização do projeto, o `.bat` escreve "Atualizando a ferramenta"
e demora alguns segundos. É normal.

## Receita 2 — montar o APK de venda

No PowerShell, dentro da pasta do projeto `salao-app`:

```powershell
$env:JAVA_HOME = 'C:/Program Files/Android/Android Studio/jbr'
$env:ANDROID_HOME = 'C:/Users/Gabriel/Documents/android_RN14/android'
$env:SALAO_EM_DIA_RELEASE_DIR = "$env:USERPROFILE\Documents\SalaoEmDia-Licencas"
.\gradlew.bat --no-daemon --max-workers=1 :android-app:assembleRelease
```

O APK pronto fica em `android-app\build\outputs\apk\release\android-app-release.apk`. É esse arquivo
que você manda para o salão.

- Sem a linha do `SALAO_EM_DIA_RELEASE_DIR`, o Gradle **para** com a mensagem "Para gerar o APK de
  venda, defina SALAO_EM_DIA_RELEASE_DIR...". É a trava de segurança: nunca sai APK de venda sem a
  sua assinatura.
- Para o APK de venda (`distribuicao=apk`, padrão de `assembleRelease`), a pasta `SALAO_EM_DIA_RELEASE_DIR`
  também precisa conter `chave-atualizacao.pub` (ou `SALAO_EM_DIA_UPDATE_PUBLIC_KEY` definida); sem
  ela, o build bloqueia `assembleRelease`. Na variante Google Play (`-Pdistribuicao=play`), o
  autoatualizador fica desligado, `chave-atualizacao.pub` não é exigida e `targetSdk` já sai como `36`.
- Se `SALAO_EM_DIA_RELEASE_DIR` apontar para uma pasta com `BarberFlow` no caminho, o Gradle também
  **recusa** imediatamente: a chave do Barber Flow nunca pode assinar o Salão em Dia.
- O APK de venda é assinado com o `release.keystore` da pasta `SalaoEmDia-Licencas`. **Todas as
  atualizações futuras** precisam ser assinadas com ele, senão o Android recusa atualizar por cima.

## Aviso importante — APK de teste não é APK de venda

O código do aparelho **muda** conforme a assinatura do APK. O mesmo celular mostra um código no
**APK de teste** (debug, o que sai de `assembleDebug`) e **outro código** no **APK de venda**.
Portanto, um código de ativação gerado para o APK de teste **não funciona** no APK de venda (e o
contrário também). Para vender, sempre peça o código **depois** de instalar o APK de venda.

## Receita 3 — backup da pasta de chaves no pen drive (faça assim que gerar as chaves)

**Perder a pasta `SalaoEmDia-Licencas` = não conseguir mais emitir códigos de ativação e nem
atualizar o app dos clientes.** Não existe segunda cópia em lugar nenhum. Faça pelo menos uma cópia
em pen drive e guarde em local seguro (não deixe o pen drive plugado e não mande a pasta por
WhatsApp, e-mail ou nuvem).

1. Espetar o pen drive e descobrir a letra dele (por exemplo `E:`):

   ```powershell
   Get-PSDrive -PSProvider FileSystem
   ```

2. Copiar a pasta inteira (troque `E:` pela letra do seu pen drive):

   ```powershell
   $origem  = "$env:USERPROFILE\Documents\SalaoEmDia-Licencas"
   $destino = "E:\SalaoEmDia-Licencas"
   New-Item -ItemType Directory -Force $destino | Out-Null
   Copy-Item -Recurse -Force "$origem\*" $destino
   ```

3. Conferir que tudo chegou igual:

   ```powershell
   $falhas = 0
   Get-ChildItem -Recurse -File $origem | ForEach-Object {
       $relativo = $_.FullName.Substring($origem.Length)
       $copia = Join-Path $destino $relativo
       $igual = (Test-Path $copia) -and ((Get-FileHash $_.FullName).Hash -eq (Get-FileHash $copia).Hash)
       if (-not $igual) { $falhas++ }
       '{0}  {1}' -f $(if ($igual) { 'OK    ' } else { 'FALTOU' }), $relativo
   }
   if ($falhas -eq 0) { 'TUDO CERTO: todos os arquivos chegaram iguais.' } else { "ATENCAO: $falhas arquivo(s) nao chegaram. Repita a copia." }
   ```

   Tem que aparecer **TUDO CERTO** e a lista com `chave-venda.pk8`, `chave-venda.kid`,
   `chave-atualizacao.pk8`, `chave-atualizacao.pub`, `keystore.properties`, `release.keystore` e
   `registro.csv` (mais a pasta `bin`). Se aparecer `FALTOU` em algum, repita o passo 2.
4. Repita o passo 2 e 3 sempre que o `registro.csv` crescer (a cada venda), para a cópia não
   ficar velha.

## O que já está pronto

- Ativação offline por código (permanente, teste grátis de 1–30 dias ou plano pago de 1, 3 ou 6
  meses) no app, com a tela **Instalação › Ativação**; o app abre sem login.
- Identidade própria do **Salão em Dia**: `applicationId = com.salaoemdia.app`, nome e ícone novos,
  paleta clara em vinho/nude/berinjela, `User-Agent: SalaoEmDia`.
- Variáveis `SALAO_EM_DIA_*` com trava no Gradle que bloqueia qualquer caminho contendo `BarberFlow`,
  cofre padrão `Documents\SalaoEmDia-Licencas`, `scripts\criar-keystore-release.ps1` e
  `Gerar-Codigo-Salao-em-Dia.bat`.
- Cofre `Documents\SalaoEmDia-Licencas` já populado: a chave de venda (`sed-venda-2026-12`, já
  embutida em `android-app/licensing-keys.json`), a chave de atualização, `release.keystore` e
  `keystore.properties` **já existem** — **não gere de novo**, senão os códigos de ativação já
  vendidos e a assinatura das atualizações deixam de valer (`scripts\criar-keystore-release.ps1`
  fica apenas como referência histórica da criação inicial ou caso excepcional em cofre novo,
  **nunca** para sobrescrever arquivos existentes).
- Repositório `BielWeed/salao-em-dia` no GitHub, remoto `origin` desta cópia e branch
  `canal-atualizacao` (com o `manifest.json`) **já existem**, com canal de atualização apontado
  por padrão para
  `https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json` (nunca
  empurrar para o repositório do Barber Flow).
- A chave pública de teste antiga (`bf-teste-2026-09-a`) continua **aposentada**: o build recusa
  qualquer APK que a contenha.

## O que ainda falta

1. **Manter o backup da pasta `SalaoEmDia-Licencas` no pen drive (dono):** manter a cópia da
   pasta inteira atualizada no pen drive conforme a Receita 3 (não gerar novamente
   `release.keystore`, `keystore.properties` nem as chaves existentes).
2. **Validar o robô no WhatsApp real:** testar em aparelho físico com WhatsApp Business real o fluxo
   completo de atendimento do salão (matriz de mensagens C3/C1, reteste D1 após fechar das recentes,
   onboarding guiado sem ADB).
3. **Revisão jurídica e preço da venda:** decisão do dono.
4. **Conta de desenvolvedor Google Play (US$ 25, taxa única)** para entregar pela Play Store: tira o
   aviso do Play Protect e o "Acesso negado ao app". Decisão do dono em 16/12/2026: pagar em
   janeiro/2027. Contexto: desde 30/09/2026 o Brasil exige desenvolvedor cadastrado nas lojas
   participantes; para app instalado por arquivo o Google prevê a exigência em 2027
   (developer.android.com/developer-verification). A Play exige `targetSdk` 36 (já aplicado no build
   quando compilado com `-Pdistribuicao=play`).
5. **Guia de instalação com fotos** dos avisos do Android para mandar ao salão junto com o APK.

## Ambiente de trabalho (Windows, PowerShell)

Este é um app Android em Kotlin/Compose. Não há `npm` nem servidor para subir.

```powershell
$env:JAVA_HOME = 'C:/Program Files/Android/Android Studio/jbr'
$env:ANDROID_HOME = 'C:/Users/Gabriel/Documents/android_RN14/android'
.\gradlew.bat --no-daemon --max-workers=1 :licensing-core:test :license-tool:test :android-app:testDebugUnitTest :android-app:lintDebug :android-app:assembleDebug
```

- Rode **um Gradle por vez** (o PC tem pouca memória) e não com o emulador ligado.
- O APK de teste (debug) tem que ser assinado com a chave debug original
  (`C:\Users\Gabriel\.android\debug.keystore`), senão o `adb install -r` recusa atualizar por cima.
- Instalar no celular de uso: **só** `adb install -r`. Nunca `uninstall`, `pm clear` ou
  `connectedDebugAndroidTest` nesse aparelho (apagam a agenda e a ativação).
- Quem desenvolve testa no **emulador** (`Pixel_3a_API_34_extension_level_7_x86_64`).
- Documentos de referência: `AVISO-SALAO.md`, o desenho em
  `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md` e o plano em
  `docs/superpowers/plans/2026-12-15-ativacao-offline.md`.
- Repositório: `https://github.com/BielWeed/salao-em-dia.git` (remoto `origin`, branch padrão
  `main` e branch `canal-atualizacao` já existentes; nunca empurrar para o repositório do Barber
  Flow).
