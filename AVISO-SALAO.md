# AVISO — este projeto é a base do futuro app de SALÃO

Esta pasta é uma **cópia** do Barber Flow (de `Documents\barber-flow`, versão 0.5.1, commit 26ea887),
feita em 16/12/2026 a pedido do dono. Ela vai ser **totalmente alterada para virar um aplicativo de
salão de beleza**: mesma estrutura e mesma lógica (agenda, clientes, serviços, robô de WhatsApp,
ativação offline), com textos, serviços, regras e visual de salão.

O Barber Flow original continua intacto na pasta dele. Nada feito aqui deve voltar para lá.

## Antes de qualquer versão do app de salão

- **Identidade própria:** trocar `applicationId`/`namespace` (`com.barberflow.app`), nome do app e ícone.
  Com o mesmo pacote, ele brigaria com o Barber Flow no celular.
- **Chaves próprias, nunca as do Barber Flow:** keystore de assinatura, chave de venda (ativação) e
  chave de atualização novas, num cofre próprio (não `Documents\BarberFlow-Licencas`).
  `android-app/licensing-keys.json` ainda tem a chave PÚBLICA de venda do Barber Flow: gerar uma nova.
- **Canal de atualização próprio:** o endereço do manifesto ainda aponta para `BielWeed/bgod`
  (`docs/UPDATE_CHANNEL.md`, `android-app/build.gradle.kts`). Trocar antes de publicar qualquer coisa.
- **Sem remoto:** esta cópia não tem `origin`. Nunca empurrar para o repositório do Barber Flow.
  Branch de trabalho: `salao`.
