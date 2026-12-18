# Canal de atualização dentro do app

Sem canal configurado no build, a aba **Instalação → Atualizações** informa que as atualizações automáticas ainda não foram ligadas neste aparelho e nenhuma requisição de rede é feita. O build exige as duas variáveis públicas juntas (ou nenhuma):

```powershell
$env:SALAO_EM_DIA_UPDATE_MANIFEST_URL = 'https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json'
$env:SALAO_EM_DIA_UPDATE_PUBLIC_KEY = '<chave pública X.509 SPKI em base64 gerada por atualizacao-chaves>'
.\scripts\salao-em-dia.ps1 build
```

A chave do manifesto de atualização é independente da chave de ativação (`chave-venda.pk8`) e da chave de assinatura Android (`release.keystore`). **Nunca** coloque a chave privada no repositório, em variáveis de build ou no APK.

## Hospedagem

O repositório GitHub `BielWeed/salao-em-dia` é público:

- **Manifesto assinado:** `https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json`
  - Responde HTTP 200 diretamente. `UpdateClient` **não** segue redirecionamentos, limita a resposta a 16 KiB, usa `User-Agent: SalaoEmDia`, aplica timeouts e não envia identificadores do salão nem dos clientes.
- **APK release:** anexo de um GitHub Release (o GitHub redireciona para o CDN de assets; `UpdateDownloader` segue manualmente até 5 redirecionamentos exclusivamente HTTPS na porta 443).

## Como funciona dentro do app

1. **Checagem automática silenciosa:** ao abrir o app (no máximo 1 vez a cada 1 hora, somente quando o canal está configurado), `UpdateAutoChecker` consulta o manifesto fora da thread principal; com o robô ligado, `UpdateBackgroundCheck` também consulta em segundo plano no máximo 1 vez a cada 1 hora (aproveitando o vigia do robô). Se houver versão mais nova válida, exibe um aviso discreto na tela inicial (e uma notificação única por versão quando detectada em segundo plano); qualquer falha de rede, validade ou segurança é ignorada silenciosamente na checagem automática e nenhum download começa sozinho.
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
   - No Android 10+, se o app estiver em segundo plano quando `STATUS_PENDING_USER_ACTION` chegar, o `UpdateRuntime` guarda o `confirmIntent` e abre a tela de confirmação do Android uma única vez quando o usuário retornar ao painel de Atualizações (`ON_RESUME`) ou tocar no botão da tela.

## Formato do manifesto

```json
{"payload":"<base64 padrão do JSON abaixo>","signature":"<base64 padrão da assinatura SHA256withECDSA ASN.1 DER>"}
```

Payload UTF-8 (datas em Unix milissegundos):

```json
{"packageName":"com.salaoemdia.app","versionCode":6,"versionName":"0.5.0","issuedAt":1700000000000,"expiresAt":1710368000000,"downloadUrl":"https://github.com/BielWeed/salao-em-dia/releases/download/v0.5.0/android-app-release.apk","sha256":"<64 caracteres hexadecimais minúsculos do APK>"}
```

## Ferramenta de publicação (`license-tool`)

As chaves e o manifesto são gerados localmente pelo módulo `:license-tool`, usando a mesma pasta de cofre da chave de venda (`%USERPROFILE%\Documents\SalaoEmDia-Licencas`, ou `--pasta <diretorio>`):

1. **Criar o par de chaves de atualização (uma única vez):**

```powershell
.\gradlew.bat --no-daemon :license-tool:run --args="atualizacao-chaves"
```

- Grava a chave privada EC P-256 em `chave-atualizacao.pk8` dentro do cofre (recusa sobrescrever se já existir).
- Imprime **apenas** a chave pública X.509 SPKI em base64 (o valor exato para `SALAO_EM_DIA_UPDATE_PUBLIC_KEY`).

2. **Gerar e assinar `manifest.json` a partir do APK release e do `output-metadata.json` do Gradle:**

```powershell
.\gradlew.bat --no-daemon :license-tool:run --args="atualizacao-manifesto --apk android-app/build/outputs/apk/release/android-app-release.apk --metadata android-app/build/outputs/apk/release/output-metadata.json --url https://github.com/BielWeed/salao-em-dia/releases/download/v0.5.0/android-app-release.apk --dias 120 --anterior atualizacao/manifest.json --saida atualizacao/manifest.json"
```

- Lê `applicationId`, `versionCode` e `versionName` direto do `output-metadata.json` gerado pelo Android Gradle Plugin.
- Calcula o SHA-256 do APK exato.
- Define `issuedAt = agora - 24h` (tolerância a relógios ligeiramente atrasados) e `expiresAt = issuedAt + dias` (padrão 120, máximo 180).
- Recusa publicar se `--anterior` tiver `versionCode >= novo`.
- Assina com `chave-atualizacao.pk8` (`SHA256withECDSA`) e **auto-confere** o arquivo salvo reabrindo com a chave pública e rodando a mesma regra de validação do app.

## O que acontece se a chave do manifesto se perder

A chave pública (`SALAO_EM_DIA_UPDATE_PUBLIC_KEY`) fica embutida dentro de cada APK instalado. Se o arquivo privado `chave-atualizacao.pk8` for perdido:

- Os aparelhos já instalados **não aceitarão** manifestos assinados por uma chave nova — a atualização dentro do app deixará de funcionar nesses aparelhos.
- A única maneira de recuperar o canal nos aparelhos já instalados é **reinstalação/atualização manual** enviando um novo APK compilado com a nova chave pública (desde que assinado com a mesma `release.keystore` do Android, os dados locais são preservados na atualização manual; se a `release.keystore` também se perder, o Android exigirá desinstalar antes de instalar).
- Por isso, faça cópia de segurança da pasta inteira `Documents\SalaoEmDia-Licencas` (`release.keystore`, `keystore.properties`, `chave-venda.pk8`, `chave-venda.kid` e `chave-atualizacao.pk8`) em mídia externa guardada fora do computador.

Debug e release assinados com chaves Android diferentes não se atualizam mutuamente. Hospedagem/IP e metadados de acesso precisam constar da política de privacidade.
