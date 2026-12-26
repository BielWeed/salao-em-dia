# Canal de atualização dentro do app

Sem chave pública configurada no build, a aba **Instalação → Atualizações** informa que as atualizações automáticas ainda não foram ligadas neste aparelho e nenhuma requisição de rede é feita. As regras variam conforme o build e a distribuição em `android-app/build.gradle.kts`:

- **Variante Google Play (`-Pdistribuicao=play`):** desliga o atualizador próprio por completo (`BuildConfig.SELF_UPDATE_ENABLED = false`), zera `UPDATE_MANIFEST_URL` e `UPDATE_PUBLIC_KEY` nos dois `buildTypes`, dispensa `chave-atualizacao.pub` e remove `INTERNET`, `REQUEST_INSTALL_PACKAGES`, `UpdateInstallReceiver` e `UpdateCheckReceiver` do manifesto mesclado (`src/play/AndroidManifest.xml`).
- **Build `debug` (APK direto):** nunca lê `chave-atualizacao.pub` de `SALAO_EM_DIA_RELEASE_DIR`; permanece sem canal configurado, salvo quando `SALAO_EM_DIA_UPDATE_PUBLIC_KEY` é informada explicitamente (usando a URL padrão fixa do manifesto ou `SALAO_EM_DIA_UPDATE_MANIFEST_URL`, se definida):

```powershell
$env:SALAO_EM_DIA_UPDATE_PUBLIC_KEY = '<chave pública X.509 SPKI em base64 gerada por atualizacao-chaves>'
# Opcional — se omitida, usa a URL padrão fixa do canal:
# $env:SALAO_EM_DIA_UPDATE_MANIFEST_URL = 'https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json'
.\scripts\salao-em-dia.ps1 build
```

- **Build `release` (APK direto):** usa a URL padrão fixa (sobrescrevível por `SALAO_EM_DIA_UPDATE_MANIFEST_URL`) e lê `chave-atualizacao.pub` diretamente de `SALAO_EM_DIA_RELEASE_DIR` (com fallback para `SALAO_EM_DIA_UPDATE_PUBLIC_KEY`). O build `release` do APK direto **falha** se não encontrar `release.keystore`/`keystore.properties` nem a chave pública de atualização (e recusa qualquer caminho em `SALAO_EM_DIA_RELEASE_DIR` que contenha `BarberFlow`).

A chave do manifesto de atualização é independente da chave de ativação (`chave-venda.pk8`) e da chave de assinatura Android (`release.keystore`). **Nunca** coloque a chave privada no repositório, em variáveis de build ou no APK.

## Hospedagem

O repositório GitHub `BielWeed/salao-em-dia` é público:

- **Manifesto assinado:** `https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json`
  - Responde HTTP 200 diretamente. `UpdateClient` **não** segue redirecionamentos, limita a resposta a 16 KiB, usa `User-Agent: SalaoEmDia`, aplica timeouts e não envia identificadores do salão nem dos clientes.
- **APK release:** anexo de um GitHub Release (o GitHub redireciona para o CDN de assets; `UpdateDownloader` segue manualmente até 5 redirecionamentos exclusivamente HTTPS na porta 443).

## Como funciona dentro do app

1. **Checagem automática silenciosa:**
   - **Ao abrir o app (`UpdateAutoChecker`):** consulta o manifesto fora da thread principal no máximo 1 vez a cada **1 hora** após uma checagem bem-sucedida, ou após **15 minutos** de espera depois de uma falha (`FAILURE_RETRY_INTERVAL_MS = 15m`), somente quando `SELF_UPDATE_ENABLED = true` e o canal está configurado.
   - **Em segundo plano (`UpdateCheckReceiver` + `UpdateBackgroundCheck`):** o app arma um alarme inexato próprio (`AlarmManager.setInexactRepeating`, `ELAPSED_REALTIME_WAKEUP`) a cada **~4 horas** (`ALARM_INTERVAL_MS = 4h`), rearmado na abertura do app e em `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` via `UpdateCheckReceiver`, **rodando mesmo com o robô desligado** (e o vigia `RobotWatchdog` também chama `UpdateBackgroundCheck.runIfDue` quando ativo). Respeita teto de 1 vez a cada 1 hora após leitura aceita e nova tentativa em **15 minutos** após falha (`last_background_failure_ms`), sem queimar a janela de 1 hora.
   - Se houver versão mais nova válida, exibe um aviso discreto na tela inicial e posta uma notificação por versão na bandeja (`UpdateNotification`); qualquer falha de rede, validade ou segurança é ignorada silenciosamente na checagem automática e nenhum download começa sozinho.
2. **Verificação do manifesto (`UpdateVerifier`):**
   - Envelope JSON com exatamente `payload` e `signature` em Base64 padrão.
   - Assinatura `SHA256withECDSA` (ASN.1 DER, curva EC P-256 / `secp256r1`) sobre os bytes UTF-8 exatos do `payload`.
   - Campos exatos do `payload`: `packageName`, `versionCode`, `versionName`, `issuedAt`, `expiresAt`, `downloadUrl`, `sha256`.
   - **Validade máxima:** 180 dias (`expiresAt - issuedAt <= 180 dias`).
   - Se assinatura, estrutura, `packageName`, URL HTTPS ou hash falharem (ou `expiresAt - issuedAt > 180 dias`), a atualização é recusada com aviso de segurança.
   - Se a assinatura e todos os campos forem íntegros, mas o manifesto estiver fora da janela de validade (expirado ou `issuedAt` no futuro por relógio atrasado), a consulta manual exibe mensagem neutra (*"Não deu para confirmar a atualização agora. Tente mais tarde."*) sem tom de alarme.
3. **Download dentro do app (`UpdateDownloader`):** após toque explícito em **Atualizar agora**, o app baixa o APK para `filesDir/updates/<versionCode>.apk.part` (somente HTTPS, até 5 redirects HTTPS, limite de 150 MB, prazo de 10 minutos, `User-Agent: SalaoEmDia`), calcula o **SHA-256** em streaming (comparação em tempo constante contra o hash do manifesto assinado) e só renomeia para `<versionCode>.apk` se o hash bater. Em qualquer falha o `.part` é apagado. Ao abrir o app, `UpdateCleanup` apaga `.part` antigos e APKs com versão menor ou igual à instalada.
4. **Conferência do APK antes de instalar (`UpdateApkValidator`):** antes de entregar o arquivo ao sistema, o app lê o APK baixado e exige:
   - mesmo `packageName` do app instalado;
   - `versionCode` maior que o instalado **e** igual ao do manifesto assinado;
   - **mesmo certificado de assinatura** do app instalado (API 28+: `GET_SIGNING_CERTIFICATES`, com fallback para `GET_SIGNATURES` caso `signingInfo` venha nulo no `getPackageArchiveInfo`; API 26–27: `GET_SIGNATURES`).
   - Qualquer divergência apaga o APK baixado imediatamente.
5. **Instalação via `PackageInstaller` (`UpdateInstaller`):**
   - Se o aparelho ainda não liberou "Instalar apps desconhecidos" para o Salão em Dia, a tela leva o usuário para o ajuste do Android e retoma ao voltar.
   - Abandona qualquer sessão pendente anterior (`abandonSession`) antes de criar a nova sessão `MODE_FULL_INSTALL` com `USER_ACTION_REQUIRED` (sempre exige confirmação explícita do usuário na tela oficial do Android; nunca há instalação silenciosa).
   - No Android 10–16, se o painel de Atualizações não estiver em primeiro plano e interativo (`canLaunchConfirmationFromReceiver` falso) ou se o diálogo de confirmação do sistema não puder ser aberto na hora em que `STATUS_PENDING_USER_ACTION` chegar, o `UpdateRuntime` guarda o `confirmIntent` e o abre uma única vez quando o usuário retornar ao painel de Atualizações (`ON_RESUME`, dentro da validade da oferta) ou tocar no botão da tela.

## Formato do manifesto

```json
{"payload":"<base64 padrão do JSON abaixo>","signature":"<base64 padrão da assinatura SHA256withECDSA ASN.1 DER>"}
```

Payload UTF-8 (datas em Unix milissegundos):

```json
{"packageName":"com.salaoemdia.app","versionCode":6,"versionName":"0.5.0","issuedAt":1700000000000,"expiresAt":1710368000000,"downloadUrl":"https://github.com/BielWeed/salao-em-dia/releases/download/v0.5.0/SalaoEmDia-0.5.0.apk","sha256":"<64 caracteres hexadecimais minúsculos do APK>"}
```

## Ferramenta de publicação (`license-tool`)

As chaves e o manifesto são gerados localmente pelo módulo `:license-tool`, usando a mesma pasta de cofre da chave de venda (`%USERPROFILE%\Documents\SalaoEmDia-Licencas`, ou `--pasta <diretorio>`):

1. **Criar o par de chaves de atualização (uma única vez):**

```powershell
.\gradlew.bat --no-daemon :license-tool:run --args="atualizacao-chaves"
```

- Grava a chave privada EC P-256 em `chave-atualizacao.pk8` e a chave pública X.509 SPKI Base64 em `chave-atualizacao.pub` dentro do cofre (recusa sobrescrever se qualquer uma já existir).
- Imprime **apenas** a chave pública X.509 SPKI em base64 (o valor exato para `SALAO_EM_DIA_UPDATE_PUBLIC_KEY` ou conferência).

2. **Gerar e assinar `manifest.json` a partir do APK release e do `output-metadata.json` do Gradle:**

A Release `v<versão>`, com o APK, já tem de estar no GitHub. A referência de `--anterior` é o manifesto que está no ar, lido de um clone novo da branch `canal-atualizacao`. Use caminhos completos: a ferramenta roda com a pasta atual em `license-tool`, e um caminho relativo não acha o arquivo. O caminho não pode ter espaço (se a pasta do repositório tiver, copie o APK e o `output-metadata.json` para uma que não tenha e ajuste `$apk`).

```powershell
$versao = '0.5.47'                                # a versão que vai ao ar
$base   = Join-Path $env:SystemDrive 'salao-em-dia-tmp'
$apk    = (Resolve-Path 'android-app\build\outputs\apk\release').Path
if ("$base$apk" -match '\s') { throw "Use pastas sem espaço no nome: $base | $apk" }
New-Item -ItemType Directory -Force $base | Out-Null
$canal  = "$base\canal"
if (Test-Path $canal) { Remove-Item -Recurse -Force $canal }
git clone --branch canal-atualizacao --single-branch https://github.com/BielWeed/salao-em-dia.git $canal
$a = $apk -replace '\\','/'
$b = $base -replace '\\','/'
.\gradlew.bat --no-daemon :license-tool:run --args="atualizacao-manifesto --apk $a/android-app-release.apk --metadata $a/output-metadata.json --url https://github.com/BielWeed/salao-em-dia/releases/download/v$versao/SalaoEmDia-$versao.apk --dias 120 --anterior $b/canal/manifest.json --saida $b/novo.json"
```

Logo antes de subir, atualize o clone e confira o carimbo contra o canal de agora:

```powershell
git -C $canal pull --ff-only
function Get-Carimbo($arq) {
  $b64 = (Get-Content $arq -Raw | ConvertFrom-Json).payload
  [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($b64)) | ConvertFrom-Json
}
$velho = Get-Carimbo "$canal\manifest.json"
$novo  = Get-Carimbo "$base\novo.json"
"canal: versionCode $($velho.versionCode) issuedAt $($velho.issuedAt)"
"novo : versionCode $($novo.versionCode) issuedAt $($novo.issuedAt)"
if ($novo.issuedAt -gt $velho.issuedAt -and $novo.versionCode -gt $velho.versionCode) { 'OK: pode subir' } else { 'PARE: assine de novo' }
```

(Reassinando a MESMA versão com `--canal`, o `versionCode` é igual e o bloco responde `PARE`: nesse caso confira só que o `issuedAt` novo é maior.)

Só com `OK: pode subir`:

```powershell
Copy-Item -Force "$base\novo.json" "$canal\manifest.json"
git -C $canal add manifest.json
git -C $canal commit -m "Canal: $versao"
git -C $canal push origin canal-atualizacao
```

- Lê `applicationId`, `versionCode` e `versionName` direto do `output-metadata.json` gerado pelo Android Gradle Plugin.
- Calcula o SHA-256 do APK exato.
- **Assine na hora de publicar.** Um manifesto assinado ANTES de uma retirada e publicado DEPOIS dela sai com o carimbo `issuedAt` mais velho que o do canal: a partir da 0.5.37, o aparelho que já conhece a oferta mais nova o recusa sem aviso, até a oferta vencer ou ser instalada (da 0.5.40 em diante: até sair um manifesto de carimbo igual ou maior que o mais novo que ele já leu). A ferramenta confere o carimbo antes de assinar e de gravar, mas só contra o arquivo que você passou e só naquele momento: uma retirada feita depois ela não vê. Por isso, em TODA publicação, confira o carimbo de novo logo antes do push, com o canal atualizado (bloco acima). Ela exige `--anterior <manifest.json>` (`versionCode` e `issuedAt` maiores), `--canal <manifest.json>` (confere pacote e exige `issuedAt` maior sem comparar `versionCode`, para retirada ou para reassinar a MESMA versão, por exemplo com a validade vencendo) ou ambos; sem nenhum dos dois recusa, salvo com `--primeira` (apenas na primeira publicação de um canal).
- **Validação ECDSA das referências e `--chave-publica`:** antes de assinar o novo manifesto, o `UpdateManifestPublisher` também valida a assinatura `SHA256withECDSA` do manifesto passado em `--anterior` e/ou `--canal` contra `chave-atualizacao.pub` (sem exigir janela de validade temporal, pois uma referência antiga pode já ter expirado). A opção `--chave-publica <base64>` permite exigir que a chave pública da pasta (`chave-atualizacao.pub`) coincida exatamente com o valor esperado.
- Define `issuedAt = agora - 24h` (tolerância a relógios ligeiramente atrasados) e `expiresAt = issuedAt + dias` (padrão 120, máximo 180).
- Recusa publicar se `--anterior` tiver `versionCode >= novo` ou `issuedAt >= novo`. Para **retirar** uma versão o `versionCode` é, de propósito, menor que o do canal, e então usa-se `--canal` em vez de `--anterior` (ver "Retirar uma versão do canal").
- Confere criptograficamente que `chave-atualizacao.pub` forma par com `chave-atualizacao.pk8`, assina com `chave-atualizacao.pk8` (`SHA256withECDSA`) e **auto-confere** o arquivo salvo reabrindo com a chave pública e rodando a mesma regra de validação do app.

## Retirar uma versão do canal

Para tirar do ar a versão N (a que está no canal) para quem ainda não atualizou, **publique um manifesto NOVO, assinado agora, da versão anterior (N-1)**. **Nunca** use `git revert` (nem volte um commit) na branch `canal-atualizacao`: isso devolve o manifesto antigo com o carimbo `issuedAt` ANTIGO. A retirada começa SEMPRE apagando a Release da versão retirada (passo R0): enquanto o APK dela existir, um aparelho que leu o manifesto dela na última hora ainda a instala pelo botão "Atualizar agora".

Por quê: o app só tira o aviso "Nova versão" da bandeja quando o manifesto que ele leu prova que a versão saiu do canal, e a prova é o `issuedAt` do manifesto lido ser igual ou posterior ao `issuedAt` guardado junto com o aviso (`clearIfWithdrawn`). Ao limpar por retirada, o app preserva `last_notified_version_code` e `last_notified_manifest_issued_at` (para os fallbacks de carimbo) e grava `last_notified_withdrawn_issued_at` com o `issuedAt` do manifesto que retirou a oferta; se essa **mesma versão** for republicada depois com `issuedAt` estritamente maior que `last_notified_withdrawn_issued_at` e `last_notified_manifest_issued_at`, a notificação volta a aparecer na bandeja (`UpdateNotification.notifyIfNew`). Com o carimbo antigo de volta, porém, a leitura parece "mais velha que o aviso" (é o mesmo que um CDN atrasado servindo o manifesto antigo), o aviso da versão retirada fica preso na bandeja, a oferta da versão retirada (com o APK baixado) fica na tela e a dona ainda pode instalá-la. Com um manifesto novo, o app lê um manifesto sem versão nova e de carimbo posterior, tira o aviso da bandeja e a oferta da tela (em até 1 hora, na abertura do app ou em "Procurar atualização").

**A partir da 0.5.40** o aparelho guarda também o MAIOR `issuedAt` de manifesto válido que já leu (`max_manifest_issued_at`), que sobrevive à retirada e ao fim do processo. Todo manifesto mais velho que essa marca é ignorado por inteiro: não oferece versão, não retira, não conta como consulta feita (a próxima abertura lê de novo) e, em "Procurar atualização", a tela fica com a oferta conhecida mais nova ou diz para tentar mais tarde. Por isso o `issuedAt` publicado no canal só pode crescer: um manifesto com carimbo menor que o anterior não faz efeito nenhum nesses aparelhos. Então: assine na hora de publicar, com o relógio do computador certo; nunca use `--primeira` num canal que já existe (ela pula a conferência do carimbo); e, se sair um carimbo menor por engano, assine outro agora, maior que **todos** os já publicados (`--canal` só compara com o que está no ar).

Quem **já** instalou a N continua com ela: o Android não aceita instalar por cima uma versão com `versionCode` menor. A correção para esses aparelhos é sempre publicar uma versão com `versionCode` maior.

Por que **`--canal` em vez de `--anterior`**: a ferramenta compara o `versionCode` do APK com o do manifesto passado em `--anterior` e recusa menor ou igual (`UpdateManifestPublisher.publish`: "A versão nova ... precisa ser maior que a do manifesto anterior"). Na retirada o `versionCode` é MENOR que o do canal; com `--canal` (o manifesto que está no ar), a ferramenta não compara `versionCode`, confere o pacote e exige `issuedAt` novo maior que o do canal antes de assinar.

Precisa do APK da N-1 (o mesmo que está na Release `v<versionName da N-1>`) e da chave de atualização, como numa publicação normal. Nenhum caminho de chave entra nestes comandos: a ferramenta usa a pasta de cofre padrão.

```powershell
$retirada = '0.5.31'                              # versão com defeito, a tirar do canal
$ant   = '0.5.30'                                 # versão a voltar a oferecer (a que tem Release v$ant)
# Caminho SEM espaço: o `--args` do R3 vai numa linha só e o Gradle a parte em cada espaço. `$env:TEMP` costuma ficar dentro da
# pasta do usuário, que pode ter espaço no nome ("C:\Users\Maria Souza\..."), e aí o caminho do APK vira dois argumentos.
$base  = Join-Path $env:SystemDrive 'salao-em-dia-tmp'
if ($base -match '\s') { throw "Use uma pasta sem espaço no nome: $base" }
$ret   = "$base\retirada"                           # pasta vazia só para isto
if (Test-Path $ret) { Remove-Item -Recurse -Force $ret }
New-Item -ItemType Directory -Force $ret | Out-Null
$canal = "$base\canal"
if (Test-Path $canal) { Remove-Item -Recurse -Force $canal }
git clone --branch canal-atualizacao --single-branch https://github.com/BielWeed/salao-em-dia.git $canal
```

**R0. Apagar a Release da versão retirada, ANTES de tudo.** O app guarda por até 1 hora a versão que leu no canal e, ao toque em "Atualizar agora", baixa o APK direto da Release, sem consultar o canal de novo. Com a Release apagada, esse download dá 404 (um 301, 302, 303, 307 ou 308 é redirecionamento e é seguido, até 5 vezes; qualquer outra resposta diferente de 200 é `UpdateDownloadFailure.HTTP_ERROR`, que vira `DOWNLOAD_UNAVAILABLE`); essa falha apaga a oferta e a versão guardada na tela e a ação secundária da tela de falha consulta o canal de novo. Com a Release de pé, quem leu o manifesto da versão retirada na última hora ainda a instalaria:

```powershell
gh release delete "v$retirada" --repo BielWeed/salao-em-dia --cleanup-tag --yes
```

Ressalva: um APK da versão retirada que já foi **baixado por inteiro** e ainda não instalado continua no aparelho (`filesDir/updates/<versionCode>.apk`) e, enquanto a oferta estiver na tela, é conferido pelo SHA-256 e instalado do disco, sem rede (`beginDownloadVerifyAndInstallLocked`). Apagar a Release não alcança esse aparelho. Num aparelho com o app **0.5.33 ou maior**, o que o alcança é uma consulta **bem-sucedida** (abertura do app, vigia em segundo plano ou "Procurar atualização"; até 1 hora) que leia o manifesto novo sem a versão retirada: `UpdateRuntime.applyNoUpdateAvailable` trata como retirada toda oferta que a tela ainda mostra, em quatro estados: disponível ("Atualizar agora"), à espera da permissão de instalar, **falha de instalação que se resolve repetindo** (instalação cancelada, download sem rede ou com tempo esgotado, memória cheia, Ajustes indisponíveis: o botão "Tentar de novo" dessas reinstalava o APK do disco sem consultar o canal) e à espera da confirmação (a sessão do diálogo do sistema é abandonada). Nos quatro, a oferta, a versão guardada e o APK saem e a tela vai para "atualizado". Sobram estes casos, que a retirada **não** resolve na hora: (0) as falhas de instalação que já apagam o APK e consultam o canal no "Tentar de novo" (`refetchReasons`: integridade, pacote inválido, download bloqueado ou indisponível, instalação incompatível, bloqueada ou que falhou) ficam na tela com o erro; o botão delas não instala nada; (a) uma operação em curso (preparando, baixando, conferindo): ela termina e a consulta seguinte decide; (b) uma consulta que falhou (sem rede, manifesto inválido): não prova nada e a oferta fica; (c) o instalador do sistema que já recebeu o commit da sessão (a dona já tocou em "Instalar"): o abandono da sessão pode não alcançá-lo; (d) a oferta guarda o `issuedAt` do manifesto que a trouxe, e só uma leitura com `issuedAt` igual ou maior a retira: um manifesto lido do cache atrasado do CDN (mais velho que o da oferta), ou de uma consulta que começou antes de o vigia anunciar a versão, não apaga a oferta, o cache nem o APK. É por isso que o manifesto de retirada (R3) tem de ter `issuedAt` MAIOR que o do que está no canal (conferido em R4). **Daqui até o fim das regras do carimbo, vale a partir da 0.5.37** (na 0.5.36 e nas anteriores, por exemplo, o vigia com o app fechado limpa a oferta guardada, mas não apaga o APK). O carimbo da oferta que está na tela fica na memória do processo, por versão: uma versão mais nova que sobrescreve o cache (que guarda uma só) não faz a da tela perder o carimbo, e a retirada de uma versão nunca apaga o cache de outra. Uma oferta SEM carimbo (a que a 0.5.33 e as anteriores deixaram no cache) usa de reserva o carimbo do aviso da bandeja quando ele é da MESMA versão; sem isso não há como comparar, e a primeira consulta bem-sucedida sem a versão a retira, como antes. "Procurar atualização" segue a mesma regra do carimbo (sem a prova, a oferta volta à tela) e, quando retira, apaga também o APK baixado; o vigia acordado com o app fechado também apaga o APK da versão retirada, menos com uma operação em curso. Qualquer versão DIFERENTE de uma oferta que o app já conhece (a da tela ou do aviso e a do cache), menor ou maior, só a troca com um manifesto de `issuedAt` igual ou maior que o dela (`isStaleAgainstKnownOffers`): um CDN atrasado que ainda serve a versão anterior, ou a retirada, não rebaixa nem troca a oferta, e uma leitura atrasada da versão da tela não sobrescreve no cache uma versão mais nova. Com a prova (a volta do canal para uma versão MENOR), a oferta que saiu perde o APK, e a sessão do diálogo do sistema só é abandonada se a versão dela é MAIOR que a nova e o carimbo dela é provado: a tela passa a oferecer a versão anterior. O carimbo de cada oferta fica na memória do processo (e volta do disco quando a oferta é hidratada), por versão. O vigia só avisa na bandeja de uma oferta ACEITA. A falha de instalação que manda consultar o canal de novo e o "Tentar de novo" dela só apagam o cache se ele ainda é da versão que falhou. Por isso o manifesto de uma versão se assina **na hora de publicar**: um manifesto assinado antes de uma retirada e publicado depois dela tem carimbo velho, e quem já conhece a oferta mais nova o recusa. Num aparelho com o app 0.5.32 ou anterior, o "Tentar de novo" de uma falha fora de `refetchReasons` ainda instala do disco o APK retirado. Fora esses casos, um arquivo que sobrar só é apagado quando o aparelho instalar uma versão igual ou maior (`UpdateCleanup`).

**R1. Baixar o APK da versão anterior** (o arquivo que os aparelhos baixariam; o manifesto amarra o SHA-256 dele, então não serve recompilar: o APK sairia diferente byte a byte):

```powershell
gh release download "v$ant" --repo BielWeed/salao-em-dia --pattern "SalaoEmDia-$ant.apk" --dir $ret
Rename-Item "$ret\SalaoEmDia-$ant.apk" android-app-release.apk
# O projeto usa compileSdk = 36; ajuste o número para a pasta de build-tools instalada.
& "$env:ANDROID_HOME\build-tools\36.0.0\aapt2.exe" dump badging "$ret\android-app-release.apk" | Select-String '^package:'
```

Tem de aparecer `name='com.salaoemdia.app'` e o `versionCode`/`versionName` da versão anterior (use a pasta de `build-tools` instalada no seu Android SDK; referência atual: `compileSdk = 36`). Anote os dois.

**R2. Metadados.** A ferramenta lê `output-metadata.json` ao lado do APK. O do build antigo costuma não estar guardado (a partir da próxima publicação, copie-o junto do APK: `Copy-Item android-app\build\outputs\apk\release\output-metadata.json $out`). Sem ele, escreva o mínimo com os valores do `aapt2` acima (troque `36` e `0.5.30` pelos da versão anterior):

```powershell
@'
{"applicationId":"com.salaoemdia.app","elements":[{"outputFile":"android-app-release.apk","versionCode":36,"versionName":"0.5.30"}]}
'@ | Set-Content -Encoding UTF8 "$ret\output-metadata.json"
```

**R3. Gerar e assinar** (a mesma ferramenta de sempre, com o APK e os metadados de `$ret`, com **`--canal`** apontando para o manifesto no ar em vez de `--anterior`, e com a `--url` da Release da versão anterior):

```powershell
.\gradlew.bat --no-daemon :license-tool:run --args="atualizacao-manifesto --apk $($ret -replace '\\','/')/android-app-release.apk --metadata $($ret -replace '\\','/')/output-metadata.json --url https://github.com/BielWeed/salao-em-dia/releases/download/v$ant/SalaoEmDia-$ant.apk --dias 120 --canal $($canal -replace '\\','/')/manifest.json --saida $($ret -replace '\\','/')/manifest.json"
```

Saída esperada: `Manifesto gerado e auto-conferido com sucesso`, com a versão anterior.

**R4. Conferir o carimbo antes de subir.** O manifesto novo tem de ter `issuedAt` MAIOR que o do que está no canal (o da versão retirada) e `versionCode` MENOR; se não for, o aviso não sai da bandeja:

```powershell
function Get-Carimbo($arq) {
  $b64 = (Get-Content $arq -Raw | ConvertFrom-Json).payload
  [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($b64)) | ConvertFrom-Json
}
$velho = Get-Carimbo "$canal\manifest.json"
$novo  = Get-Carimbo "$ret\manifest.json"
"canal: versionCode $($velho.versionCode) issuedAt $($velho.issuedAt)"
"novo : versionCode $($novo.versionCode) issuedAt $($novo.issuedAt)"
if ($novo.issuedAt -gt $velho.issuedAt -and $novo.versionCode -lt $velho.versionCode) { 'OK: carimbo novo e versao anterior' } else { 'PARE: nao suba este manifesto' }
```

**R5. Subir e conferir:**

```powershell
Copy-Item -Force "$ret\manifest.json" "$canal\manifest.json"
git -C $canal add manifest.json
git -C $canal commit -m "Canal: retirada da versao posterior a $ant"
git -C $canal push origin canal-atualizacao
```

Depois do cache de uns 5 minutos do `raw.githubusercontent.com`, o conteúdo do canal tem de ser igual ao de `$ret\manifest.json`. Aparelho que já tinha o aviso da versão retirada gravado por uma versão do app **anterior à 0.5.32** (sem o carimbo guardado) não tira o aviso por retirada: ele sai quando o aparelho instalar uma versão igual ou maior que a avisada ou quando sair uma versão maior ainda.

## O que acontece se a chave do manifesto se perder

A chave pública (`SALAO_EM_DIA_UPDATE_PUBLIC_KEY`) fica embutida dentro de cada APK instalado. Se o arquivo privado `chave-atualizacao.pk8` for perdido:

- Os aparelhos já instalados **não aceitarão** manifestos assinados por uma chave nova — a atualização dentro do app deixará de funcionar nesses aparelhos.
- A única maneira de recuperar o canal nos aparelhos já instalados é **reinstalação/atualização manual** enviando um novo APK compilado com a nova chave pública (desde que assinado com a mesma `release.keystore` do Android, os dados locais são preservados na atualização manual; se a `release.keystore` também se perder, o Android exigirá desinstalar antes de instalar).
- Por isso, faça cópia de segurança da pasta inteira `Documents\SalaoEmDia-Licencas` (`release.keystore`, `keystore.properties`, `chave-venda.pk8`, `chave-venda.kid`, `chave-atualizacao.pk8` e `chave-atualizacao.pub`) em mídia externa guardada fora do computador. O arquivo `chave-atualizacao.pub` também é exigido pelo build `release` do APK direto (`SALAO_EM_DIA_RELEASE_DIR`) e pela validação de par no `atualizacao-manifesto`.

Debug e release assinados com chaves Android diferentes não se atualizam mutuamente. Hospedagem/IP e metadados de acesso precisam constar da política de privacidade.
