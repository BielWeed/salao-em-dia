# AVISO — Salão em Dia (app de salão derivado do Barber Flow)

Esta pasta (`salao-app`) é uma **cópia** do Barber Flow (de `Documents\barber-flow`, versão 0.5.1,
commit 26ea887), feita em 16/12/2026 a pedido do dono, adaptada para o aplicativo de salão de beleza
**Salão em Dia**: mesma estrutura e mesma lógica (agenda, clientes, serviços, profissionais, robô de
WhatsApp, ativação offline), com identidade, visual, vocabulário e chaves próprias de salão.

O Barber Flow original continua intacto na pasta dele. Nada feito aqui deve voltar para lá.

## O que a frente F3 já resolveu

- **Identidade própria:** `applicationId = "com.salaoemdia.app"` (os pacotes Kotlin internos e o
  `namespace` continuam `com.barberflow.app`, invisíveis ao usuário), nome do app **"Salão em Dia"**,
  serviço **"Salão em Dia — mensagens"**, ícone adaptativo `@mipmap/ic_launcher` /
  `@mipmap/ic_launcher_round` (camadas `@drawable/ic_launcher_background`,
  `@drawable/ic_launcher_foreground` e `@drawable/ic_launcher_monochrome`, preservando o vetor
  legado `@drawable/ic_salao_em_dia`) e `User-Agent: SalaoEmDia` — não briga mais com o Barber Flow
  no mesmo celular.
- **Paleta de cores de salão:** tema claro vinho/nude/berinjela (`#A23B5F`, `#FAF6F4`, `#2A1E26` e
  apoios) aplicado em `BarberTheme.kt`, `styles.xml` e cores fixas de telas/componentes (sem alterar
  as cores que imitam o WhatsApp no exemplo de conversa).
- **Cofre, variáveis de build e trava anti-mistura:**
  - Pasta padrão de chaves trocada para `%USERPROFILE%\Documents\SalaoEmDia-Licencas` em
    `license-tool/`, `scripts/criar-keystore-release.ps1` (alias `salaoemdia`,
    `CN=Salao em Dia, O=Salao em Dia, C=BR`, `SALAO_EM_DIA_KS_PASS`), `.gitignore` e
    `Gerar-Codigo-Salao-em-Dia.bat`.
  - Variáveis de build trocadas para `SALAO_EM_DIA_RELEASE_DIR`,
    `SALAO_EM_DIA_UPDATE_MANIFEST_URL` e `SALAO_EM_DIA_UPDATE_PUBLIC_KEY`.
  - Trava no `android-app/build.gradle.kts`: o build **recusa** qualquer `SALAO_EM_DIA_RELEASE_DIR`
    cujo caminho contenha `BarberFlow` (sem diferenciar maiúsculas), impedindo assinar o Salão em Dia
    com a chave do Barber Flow.
- **Canal de atualização e documentação:** endereço padrão do manifesto apontado para
  `https://raw.githubusercontent.com/BielWeed/salao-em-dia/canal-atualizacao/manifest.json` e
  documentação principal atualizada para o Salão em Dia e `BielWeed/salao-em-dia`.

## Estado atual e pendências

- **Chave de assinatura da versão (dono):** a chave de venda (`sed-venda-2026-12`, já
  embutida em `android-app/licensing-keys.json`), a chave de atualização e `release.keystore` /
  `keystore.properties` já existem em `Documents\SalaoEmDia-Licencas` — **não gere de novo**, senão
  os códigos de ativação já vendidos e a assinatura das atualizações deixam de valer (mantenha o
  backup da pasta inteira no pen drive). Na criação inicial, `.\scripts\criar-keystore-release.ps1`
  gera senha aleatória de 32 bytes, restringe a ACL ao dono, usa pasta temporária `.tmp-ks-*` quando
  o diretório já existe e grava `keystore.properties` via `FileStream` atômico.
- **Repositório no GitHub e canal de atualização:** `BielWeed/salao-em-dia`, o remoto `origin`
  desta cópia e a branch `canal-atualizacao` (com o `manifest.json`) já existem. A versão no ar em
  `canal-atualizacao` é `0.5.71` (`versionCode = 77`), enquanto o código atual está em `0.5.92` /
  `versionCode = 96`. Nunca empurrar para o repositório do Barber Flow.
- **Validar o robô no WhatsApp real (pendente):** testar o funcionamento operacional completo no
  WhatsApp Business em aparelho físico.
