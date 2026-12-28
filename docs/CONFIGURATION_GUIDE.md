# Tutorial de configuração do salão

**Estado atual do aplicativo:** a ativação offline por código (presa ao aparelho, com planos **Permanente**, **Teste grátis** de 1 a 30 dias, planos pagos com prazo de **1, 3 ou 6 meses**, além do código de revisão `--revisor` aceito apenas na variante Google Play) tem testes locais automatizados. A operação do WhatsApp usa ativação, consentimento e vínculo explícito ao cliente. O comportamento real do WhatsApp em cada marca de aparelho deve ser conferido em teste físico no celular de uso. Não há servidor, conta nem pagamento dentro do app; o dono gera os códigos no PC (`Gerar-Codigo-Salao-em-Dia.bat` / `:license-tool`).

## Testar agora, sem fornecedor externo

1. Instale o APK debug ou a versão configurada. Não há dados de demonstração nem botão para criá-los: cadastre serviços, profissionais, expediente e a opção de encaixe na aba **Salão**, e cadastre ou importe clientes (opcionalmente via contatos do aparelho) na aba **Clientes**.
2. Em **Agenda**, crie uma reserva manual usando cliente, profissional, serviço e data/horário dentro do expediente (ou fora da grade quando o encaixe estiver habilitado). Confira as visões **diária** e **semanal** (`AgendaViewMode`: apenas `DAY` e `WEEK`), cancelamento e remarcação.
3. Exportação JSON ("Fazer cópia agora"), restauração ("Restaurar cópia") e exclusão confirmada ("Apagar todos os dados") ficam em **Instalação › Cópia de segurança**. O arquivo inclui dados pessoais e respostas; guarde-o em local privado.
   - **Limites e versões:** aceita **formatos `2–19`** com até **25 MB** e **60 mil registros** (detalhes em `OPERATIONS.md`). A exportação continua completa acima desses limites e avisa que não poderá ser restaurada nesta versão. Exporte os dados atuais antes de substituir.
   - **O que a restauração substitui e apaga:** substitui clientes, serviços, equipe (e vínculos profissional–serviço), jornadas, bloqueios, agendamentos, configuração de encaixe, vínculos de mensagens, fuso horário e preferências de conversa (nome do salão, jeito de falar, pagamento e tempo de espera — mantendo o consentimento de contagens desligado e os textos legados nos padrões); restaura da cópia apenas sessões aguardando atendimento humano (`HUMAN`) ainda ativas e marcações de vínculo/dona, apaga sessões automáticas em andamento, lembretes locais, histórico/auditoria, fila de saída (`outbox`), eventos antigos de entrada e métricas, e limpa consentimentos locais mantendo o robô **pausado**. Ao trocar de aparelho, é necessário pedir um novo código de ativação para o novo celular.
   - **Apagar todos os dados:** remove clientes, serviços, equipe, horários, agendamentos e demais dados/preferências locais deste aparelho, mantendo o robô **pausado** e sem consentimento (sem apagar a ativação do aparelho).
4. Em **Instalação › Mensagens do robô**, configure:
   - **Seu salão:** nome opcional exibido no começo das boas-vindas;
   - **Jeito de falar:** 4 estilos prontos (Padrão, Formal, Descontraído e Curto e direto) com prévia em "Ver exemplo";
   - **Pagamento:** "Pagar no salão" ou "Pix" (com validação da chave Pix);
   - **Mais opções** (recolhido): **Tempo de espera da conversa** (1 a 120 minutos sem resposta, padrão 30) e **contagens locais** (métricas com consentimento separado, sem upload). Não há mais campos livres de saudação/entrada inválida nem simulador de conversa.
5. Em **Instalação › Funcionamento**, confira os status (**"Robô ligado"**, **"Recebendo mensagens do WhatsApp"**, bateria e respostas pendentes), escolha o **Horário da agenda** (padrão `America/Sao_Paulo` — Horário de Brasília) e, dentro do cartão recolhido **`Ferramentas de suporte`**, salve o diagnóstico sem dados pessoais (diferente da cópia de segurança completa).
6. Para atendimento e operação, use o passo a passo **Ligar o robô do WhatsApp** (em **Instalação**) e o acompanhamento na aba **Clientes** (que reúne todos os clientes, filtros como **"Com você"** para pedidos aguardando resposta humana e devolução ao robô, bloqueios e vínculos explícitos). Nunca deduza a identidade somente pelo nome exibido.

## Roteiro de piloto — validações externas obrigatórias

1. **Ativação:** em **Instalação › Ativação**, copie o código do aparelho (botão **"Copiar"**; no APK direto há também **"Enviar pelo WhatsApp"**, ausente na variante Google Play, que exibe o número de suporte `(34) 99958-8039`). Cole o código de ativação recebido (Permanente, Teste grátis, 1/3/6 meses ou `--revisor` na variante Play) e toque em Ativar; a tela deve mostrar **"Ativado neste aparelho ✓"** (no permanente) ou a data de vencimento do plano. Não precisa de internet nem de conta. Instale no perfil principal do celular, fora de Apps Duplos ou Segundo Espaço.
2. **Salão (aba Salão):** cadastre apenas **Serviços** (nome, duração inteira, preço em reais e profissionais que realizam), **Equipe** (cada profissional, jornada, intervalos, folgas e bloqueios) e a opção de **encaixe**. Nome do salão e pagamento ficam em **Instalação › Mensagens do robô**; fuso horário fica em **Instalação › Funcionamento**.
3. **Mensagens:** em **Instalação › Mensagens do robô**, revise **Seu salão** (nome opcional), **Jeito de falar**, **Pagamento** (**"Pagar no salão"** ou **"Pix"**) e, dentro de **Mais opções** (recolhido), o **Tempo de espera da conversa** (e as **Contagens neste aparelho**, se desejar).
4. **Ligar o robô (WhatsApp Business):** instale/configure o WhatsApp Business normalmente. Em **Instalação**, abra o passo a passo **Ligar o robô do WhatsApp**, leia e aceite o consentimento, abra a tela oficial de acesso às notificações e autorize explicitamente o **Salão em Dia** (serviço **Salão em Dia — mensagens**). No topo de **Instalação**, o resumo deve ficar em **"Tudo certo"**; em **Funcionamento** e **Clientes**, os status devem indicar **"Robô ligado"** e **"Recebendo mensagens do WhatsApp"**.
5. **Teste:** mantenha o robô pausado no interruptor **"Robô ligado"** ou teste com conversa controlada seguindo `PHYSICAL_TEST_PLAN.md`. Confira na aba **Clientes** a transferência para atendimento humano ("Com você") e o retorno ao robô.
6. **Operação:** faça a cópia de segurança inicial em **Instalação › Cópia de segurança**, ligue o robô em horário acompanhado e saiba onde fica a chave **"Robô ligado"** (em **Instalação** e na aba **Clientes**).

## Checklist no estabelecimento

- [ ] Aparelho protegido, carregador/rede disponíveis e relógio/fuso corretos (**Instalação › Funcionamento › Horário da agenda**).
- [ ] Serviços, preços, durações, jornadas, intervalos, folgas e encaixe revisados na aba **Salão**.
- [ ] Permissão de notificações e bateria saudáveis em **Instalação › Funcionamento**.
- [ ] Equipe treinada em ligar/pausar o robô, atendimento humano na aba **Clientes** e conflito manual na **Agenda**.
- [ ] Testes de criação, consulta, cancelamento e reagendamento aprovados nas visões diária e semanal.
- [ ] Cópia de segurança exportada e contato de suporte conhecidos.
- [ ] No APK direto, aviso do Google Play Protect liberado na instalação ("Mais detalhes" › "Instalar assim mesmo"); na variante Google Play, instalada diretamente pela loja.
- [ ] No Android 13 ou mais novo (APK direto), se aparecer "Acesso negado ao app" ao ligar o acesso a notificações, abrir Configurações › **Salão em Dia** › Informações do app (⋮) › "Permitir configurações restritas" e ligar o **Salão em Dia** (serviço **Salão em Dia — mensagens**) em Acesso a notificações.
- [ ] Conferido em **Instalação** que o resumo mostra **"Tudo certo"** e em **Funcionamento** que aparecem **"Robô ligado"** e **"Recebendo mensagens do WhatsApp"**.
