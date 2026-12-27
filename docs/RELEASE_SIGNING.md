# Assinatura controlada pelo proprietário

A chave que assina o **Salão em Dia** de venda fica **só com o dono**, na pasta `%USERPROFILE%\Documents\SalaoEmDia-Licencas` (a mesma da chave que assina os códigos de ativação). Nada disso entra no repositório, no chat, no Gradle ou no `.env`. O APK debug usa outra chave (`~/.android/debug.keystore`) e não é a versão de venda.

**1. Criar a chave de assinatura (uma única vez).** Na raiz do projeto, PowerShell:

```powershell
.\scripts\criar-keystore-release.ps1
```

O script procura o `keytool` primeiro em `$env:JAVA_HOME`, depois no JBR do Android Studio e por fim no `PATH`, cria `release.keystore` (RSA 4096, validade de 10000 dias, alias `salaoemdia`, `CN=Salao em Dia, O=Salao em Dia, C=BR`) e `keystore.properties` com uma senha aleatória de 32 bytes, que fica só nesse arquivo e nunca é impressa. Em volumes NTFS/com suporte a ACL, aplica ACL restrita ao dono (owner-only) na pasta criada e nos arquivos; quando a pasta já existe, gera a keystore em diretório temporário `.tmp-ks-*` antes de movê-la e grava `keystore.properties` por `FileStream` atômico (`CreateNew`). Ele **recusa sobrescrever**: se a pasta já tiver chave, nada muda. `-Pasta <diretório>` escolhe outra pasta (útil em teste).

**2. Guardar cópia.** Copie a pasta inteira para um pen drive guardado fora do computador. Sem a `release.keystore` não dá para atualizar apps já instalados com essa assinatura; sem a `chave-venda.pk8` não dá para gerar códigos de ativação.

**3. Gerar o APK de venda.** Antes, revise `versionCode`/`versionName` em `android-app/build.gradle.kts`; o código deve ser maior que o da versão já instalada. Configure só campos públicos de atualização (`UPDATE_CHANNEL.md`). O Gradle assina o release sozinho quando a variável `SALAO_EM_DIA_RELEASE_DIR` aponta para a pasta das chaves:

```powershell
$env:SALAO_EM_DIA_RELEASE_DIR = "$env:USERPROFILE\Documents\SalaoEmDia-Licencas"
.\gradlew.bat --no-daemon --max-workers=1 :android-app:testDebugUnitTest :android-app:lintDebug :android-app:assembleRelease
```

Sem `SALAO_EM_DIA_RELEASE_DIR`, pedir `assembleRelease` ou `bundleRelease` **falha** com uma mensagem clara; `assembleDebug` não depende da variável. O build também **recusa** qualquer caminho em `SALAO_EM_DIA_RELEASE_DIR` que contenha `BarberFlow` (sem diferenciar maiúsculas), para impedir assinar o Salão em Dia com a chave do Barber Flow.

Para a variante Google Play (AAB sem permissão `INTERNET` e sem autoatualizador, com `targetSdk = 36`):

```powershell
$env:SALAO_EM_DIA_RELEASE_DIR = "$env:USERPROFILE\Documents\SalaoEmDia-Licencas"
.\gradlew.bat --no-daemon --max-workers=1 -Pdistribuicao=play :android-app:bundleRelease
```

A variante Play gera `android-app-play-release.aab` e exige `release.keystore`/`keystore.properties`, mas dispensa `chave-atualizacao.pub`.

**Atenção ao rodar testes localmente:** `:android-app:testDebugUnitTest` local roda a suíte inteira sem fatiamento (no CI ela é dividida por `TEST_GRUPO`, `TEST_SHARD` e `TEST_SHARDS`, como em `.github/workflows/ci.yml`). A trava de keystore Release (`SALAO_EM_DIA_RELEASE_DIR` e, no APK direto, `chave-atualizacao.pub` ou `SALAO_EM_DIA_UPDATE_PUBLIC_KEY`) é acionada por tarefas de empacotamento, assinatura, instalação ou publicação `Release` (como `assembleRelease` e `bundleRelease`), e não por `check`, `test` ou `lintVitalRelease`.

**4. Conferir a assinatura e registrar o hash.**

```powershell
# O projeto usa compileSdk = 36; ajuste o número caso outra versão de build-tools esteja instalada.
$sdkTools = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0'
& "$sdkTools/apksigner.bat" verify --verbose --print-certs android-app/build/outputs/apk/release/android-app-release.apk
Get-FileHash android-app/build/outputs/apk/release/android-app-release.apk -Algorithm SHA256
```

Use a versão de Build Tools instalada (compatível com `compileSdk = 36`) caso diferente. A saída `verify` e o hash devem ser arquivados pelo responsável antes de publicar.

**Arquivamento do `mapping.txt` (quando R8/minificação estiver ativo).** Hoje `isMinifyEnabled` permanece desligado; quando `isMinifyEnabled = true` for ligado no futuro, é obrigatório arquivar `android-app/build/outputs/mapping/release/mapping.txt` junto de cada release do APK direto (identificado por `versionName`/`versionCode`) para desofuscação de stack traces via `retrace`. O AAB da Google Play já embute `proguard.map`.

**Atenção ao código do aparelho.** O Android 8 ou superior deriva o identificador do aparelho também da chave que assinou o app. Por isso o código do aparelho (e o código de ativação gerado para ele) de um APK debug **não vale** no APK de venda: gere o código de ativação com o app já na versão final, assinado com a chave de venda.

Teste atualização de release anterior assinado pela mesma identidade, preservando dados e migrações. Debug usa outra chave; não se deve apagar uma instalação com dados sem exportar e testar restauração. Android pode rejeitar troca de certificado ou downgrade. Migração de dados não é revertida ao instalar APK antigo; suporte deve conservar backup exportado e orientar recuperação, sem apagar banco automaticamente.

Publicação e canal de atualização continuam exigindo autorização do proprietário e validações externas; nenhum desses passos é executado pelos scripts do projeto.
