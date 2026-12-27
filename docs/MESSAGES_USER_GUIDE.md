# Menus e mensagens do atendimento

Este guia descreve o incremento em validação. Consulte o relatório da entrega para saber quais testes já foram executados.

## Conversa pelo WhatsApp

Envie `menu` para começar. O menu oferece 1 para agendar, 2 para consultar/alterar e 3 para falar com atendente. Serviços, profissionais e reservas são apresentados por números; não é necessário copiar identificadores internos. Datas usam DD/MM ou DD/MM/AAAA e horários usam HH:mm.

Para alterar uma reserva: consulte agendamentos, escolha seu número e siga a opção Reagendar ou Cancelar. A mudança só é realizada após a confirmação solicitada. `voltar` retorna uma etapa; `menu` abandona a seleção atual. O atendimento humano continua exigindo retomada explícita pelo operador.

Os números pertencem à lista apresentada. Se um item mudar, o bot pode solicitar uma nova escolha. Sempre responda ao menu mais recente: um número isolado não identifica de qual mensagem antiga você está falando.

## Personalizar o texto no aplicativo

Em **Instalação › Mensagens do robô**, escolha como o robô fala e orienta o pagamento:

1. **Seu salão**: preencha **Nome do salão** (opcional, até 59 caracteres, exibido no começo das boas-vindas) e toque em **Salvar nome**.
2. **Jeito de falar**: escolha um dos 4 estilos prontos em **Tom das respostas** (**Padrão**, **Formal**, **Descontraído** ou **Curto e direto**), confira a prévia em **Ver exemplo** e toque em **Salvar**.
3. **Pagamento**: escolha **Pagar no salão** ou **Pix** (informando **Sua chave Pix**, validada pelo app) e toque em **Salvar**.
4. **Mais opções** (seção recolhida): ajuste **Tempo de espera da conversa** (**Minutos sem resposta** de 1 a 120, padrão 30, com **Salvar tempo** e **Voltar para 30 minutos**) e **Contagens neste aparelho** (consentimento opcional para estatísticas locais).

Ao tentar sair com alterações pendentes, o app pede confirmação (**"Sair sem salvar?"**). As mudanças passam a valer para as próximas mensagens e agendamentos; editar esta tela não envia mensagens sozinha e não liga o robô.

## Dados e restauração

Não há mais modelos livres editáveis na interface; as escolhas configuradas em **Mensagens do robô** (**Nome do salão**, **Jeito de falar**, **Pagamento** e **Tempo de espera da conversa**, gravadas em `conversation_preferences`) ficam no banco local e entram na exportação explícita de dados. Ao restaurar catálogo e agenda, essas preferências de conversa são restauradas (com o consentimento de contagens locais desligado e eventuais textos legados mantidos nos padrões), enquanto conversas automáticas, confirmações pendentes, fila de saída e consentimentos de automação são limpos, mantendo o robô pausado. O diálogo de restauração informa esse comportamento. A atualização normal do APK preserva os dados existentes.

## Roteiro de conferência no aparelho

1. Em **Instalação › Mensagens do robô**, preencha **Nome do salão** e toque em **Salvar nome**; confira o nome na prévia em **Ver exemplo**.
2. Em **Jeito de falar** (**Tom das respostas**), alterne entre os 4 estilos prontos (**Padrão**, **Formal**, **Descontraído**, **Curto e direto**), confira a conversa de amostra em **Ver exemplo** e toque em **Salvar**.
3. Em **Pagamento**, alterne entre **Pagar no salão** e **Pix** (testando chave válida e inválida em **Sua chave Pix** para confirmar a validação) e toque em **Salvar**.
4. Expanda **Mais opções**, ajuste **Minutos sem resposta** em **Tempo de espera da conversa** com **Salvar tempo**, teste **Voltar para 30 minutos** e confira o consentimento em **Contagens neste aparelho**.
5. Altere algum campo sem salvar e tente voltar para confirmar o diálogo **"Sair sem salvar?"**.
6. No WhatsApp de teste, envie `menu`, percorra agendamento, consulta, reagendamento e cancelamento por números, e teste `voltar`, entrada inválida e transferência humana, conferindo cada resultado na **Agenda** e confirmando que a pausa continua impedindo respostas.

Não use reservas reais para esse roteiro. O teste físico deste incremento precisa de registro próprio; os testes anteriores não o substituem.
