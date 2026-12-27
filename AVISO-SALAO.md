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

## Pendente antes de qualquer versão distribuída

- **Chave de assinatura da versão (dono):** a chave de venda (`sed-venda-2026-12`, já
  embutida em `android-app/licensing-keys.json`) e a chave de atualização já existem em
  `Documents\SalaoEmDia-Licencas` — **não gere de novo**, senão os códigos de ativação já vendidos
  deixam de valer. Falta só a `release.keystore` (`.\scripts\criar-keystore-release.ps1`, que gera
  uma senha aleatória de 32 bytes e grava em `keystore.properties`) e o backup da pasta inteira no
  pen drive.
- **Criar o repositório no GitHub (dono):** criar `BielWeed/salao-em-dia` (incluindo a branch
  `canal-atualizacao` para o `manifest.json`) e configurar o remoto `origin` desta cópia. Nunca
  empurrar para o repositório do Barber Flow. Branch de trabalho: `salao`.
- **Validar o robô no WhatsApp real:** testar o funcionamento operacional completo no WhatsApp
  Business em aparelho físico (junto com a frente de textos de telas/robô).
