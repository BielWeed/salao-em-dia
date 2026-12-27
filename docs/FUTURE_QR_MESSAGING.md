# Mensageria por dispositivo vinculado — investigação futura

Data: 16/09/2026.
Estado: **ADIADO por decisão do proprietário. Não implementado nem validado no Android.**

## Decisão vigente

Concluir o Salão em Dia usando o adaptador atual de notificações do WhatsApp Business e resposta por RemoteInput. Não adicionar Evolution, Baileys, dependências, servidores ou vínculo por QR Code nesta etapa. Preservar a interface MessagingAdapter para permitir uma investigação isolada no futuro.

O interesse futuro é oferecer menus clicáveis por enquetes nativas, mantendo, se tecnicamente viável, a sessão de mensageria e o processamento no próprio celular. Processamento local não significa operação sem internet: a conexão com os serviços do WhatsApp permanece necessária. O licenciamento é offline (código de ativação, sem servidor) e não faz parte desta hipótese de mensageria local.

## O que foi pesquisado

- A Evolution documenta POST /message/sendPoll/{instanceName}, com destinatário, pergunta, opções e quantidade de escolhas permitidas. A existência do endpoint não comprova funcionamento de ponta a ponta no nosso projeto.
- A instalação documentada da Evolution usa uma arquitetura de servidor com serviços como PostgreSQL e Redis. Não foi identificada nessa documentação uma distribuição pronta como biblioteca Android embarcável.
- Baileys é uma biblioteca JavaScript/TypeScript para conexão ao WhatsApp Web. Seu código inclui tratamento e agregação de votos. Isso torna pertinente investigar um adaptador menor, sem embarcar toda a Evolution.
- Uma notificação personalizada com mais botões não amplia as operações que o WhatsApp disponibiliza via RemoteInput. Enquetes exigiriam outro mecanismo de mensageria.
- O Android restringe execução e rede em segundo plano. Serviço em primeiro plano e configuração de bateria não substituem testes de repouso, retomada e reconexão.

**Conclusão técnica preliminar:** um adaptador local baseado em dispositivo vinculado é uma hipótese plausível, não uma capacidade comprovada. Compatibilidade do runtime, bibliotecas nativas, persistência da sessão e disponibilidade em segundo plano ainda precisam de evidência.

## Alternativas

| Alternativa | Benefício | Custo ou incerteza |
|---|---|---|
| Evolution em servidor | Aproxima-se da instalação documentada; endpoint de enquete disponível | Hospedagem, sessão e processamento de mensagens fora do celular; muda o escopo do backend |
| Evolution inteira no celular | Busca manter a infraestrutura local | Adaptação de runtime e serviços; não equivale a incluir um SDK no APK |
| Adaptador Android experimental baseado em Baileys | Pode evitar a infraestrutura completa da Evolution | Compatibilidade Android não comprovada; integração e manutenção próprias |
| Adaptador atual por notificações | Já tem evidência física parcial no projeto | Resposta textual; não oferece criação de enquete |

Para investigar o objetivo de mensageria local, priorizar a terceira alternativa em uma prova separada. Não substituir o adaptador atual antes de passar pelos critérios abaixo.

## Estimativas preliminares

As faixas abaixo são estimativas de esforço, não orçamento contratado, promessa de prazo ou probabilidade estatística. Dias significam dias de trabalho; esperas externas e testes prolongados podem ampliar o calendário. Reestimar versões e compatibilidade na retomada.

| Objetivo | Faixa sugerida | Confiança inicial |
|---|---|---|
| Evolution em servidor já disponível: vincular e enviar uma enquete | 1–4 horas | Moderada |
| Evolution integrada ao agendamento, votos e reconexão | 1–3 dias | Moderada a baixa |
| Baileys embarcado: tentar conexão, envio de enquete e recebimento de voto | 4–12 horas | Baixa |
| Integração local robusta com sessão, reinício, bateria e testes | 3–10 dias, podendo ultrapassar | Baixa |

Não há base medida para atribuir percentuais de sucesso. O experimento pode revelar um impedimento antes de entregar qualquer enquete funcional.

## Primeira investigação futura: limite de 2 horas

Esse limite foi sugerido, mas a execução foi adiada. Ao retomar, isolar o experimento e usar conta de teste explicitamente autorizada; não vincular automaticamente a conta comercial.

1. Fixar versões, revisar licença de redistribuição e dependências; verificar runtime compatível com Android e o mecanismo de pareamento oferecido pela versão escolhida.
2. Tentar executar o componente dentro de um APK de teste, sem exigir instalação manual de um ambiente auxiliar pelo profissional.
3. Buscar evidência de inicialização e início do pareamento. Definir como o proprietário exibirá o QR em outra tela ou utilizará outro método suportado; não presumir que consegue escanear a própria tela.
4. Registrar comandos, logs redigidos, aparelho, versões, resultado e impedimentos.
5. Ao atingir o limite, entregar recomendação de continuar ou abandonar a abordagem. Não ampliar o experimento automaticamente.

Iniciar pareamento não equivale a manter sessão, enviar enquete ou receber votos. Esses objetivos pertencem à próxima etapa, caso a primeira justifique continuar.

## Critérios de aceitação antes de integrar ao produto

- Parear, revogar e reconectar sem expor chaves de sessão em logs, backup exportado ou repositório.
- Preservar sessão após encerramento do processo e reinício do aparelho, com comportamento documentado antes/depois do desbloqueio.
- Enviar uma enquete e associar voto ao participante, conversa, mensagem e etapa corretos.
- Tratar alteração/remoção de voto, repetição, mensagens fora de ordem e votos em menus vencidos sem duplicar comandos ou reservas.
- Preservar confirmações explícitas para reserva, cancelamento e reagendamento; um voto repetido não cria nova operação.
- Passar por perdas de internet, alternância Wi-Fi/dados, tela bloqueada e repouso prolongado; medir latência e consumo, em mais de um aparelho antes de generalizar.
- Manter licença, consentimento, pausa global, atendimento humano, deduplicação e outbox; impedir envio simultâneo pelos dois adaptadores.
- Mostrar ao usuário o estado da conexão e permitir retorno ao adaptador anterior de forma controlada.

## Riscos e limites

A via WhatsApp Web/Baileys é uma integração não oficial. Mudanças de protocolo, compatibilidade, desconexões e restrições de conta precisam ser consideradas; não há garantia de continuidade nem estimativa medida de sua frequência. Revisar termos e licenças vigentes antes de redistribuir componentes. O fato de enviar enquetes não garante funcionamento equivalente a um menu transacional: votos podem mudar e menus antigos continuam visíveis.

Nenhum teste com Baileys, Evolution ou enquete foi executado nesta avaliação. Nenhuma instalação ou nova sessão WhatsApp foi criada por causa dela.

## Fontes consultadas em 16/09/2026

- [Evolution — envio de enquetes](https://docs.evolutionfoundation.com.br/evolution-api/send-poll)
- [Evolution — instalação Docker](https://docs.evolutionfoundation.com.br/evolution-api/install/docker)
- [Evolution — composição dos serviços](https://github.com/evolution-foundation/evolution-api/blob/main/docker-compose.yaml)
- [Baileys — repositório](https://github.com/WhiskeySockets/Baileys)
- [Baileys — processamento de mensagens e votos](https://github.com/WhiskeySockets/Baileys/blob/master/src/Utils/messages.ts)
- [Android — RemoteInput](https://developer.android.com/reference/android/app/RemoteInput)
- [Android — Doze e App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)

## Pedido sugerido para retomada

“Retome docs/FUTURE_QR_MESSAGING.md. Reavalie as versões e execute uma prova isolada de até duas horas para verificar se um adaptador baseado em Baileys pode iniciar dentro de um APK Android. Preserve a integração atual e apresente evidências antes de propor sua substituição.”
