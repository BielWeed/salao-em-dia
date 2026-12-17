# Tutorial de configuração do salão

**Versão atual de desenvolvimento:** a ativação por código (vitalícia, offline e presa ao aparelho) tem testes locais. A integração operacional usa ativação, consentimento e vínculo explícito ao cliente. O comportamento real do WhatsApp permanece pendente de validação em aparelho físico. Não há servidor, conta nem pagamento dentro do app; o dono gera os códigos no PC (`Gerar-Codigo-Salao-em-Dia.bat`).

## Testar agora, sem fornecedor externo

1. Instale o APK debug. Em Instalação › Cópia de segurança, adicione os dados de demonstração (nomes identificados como DEMONSTRAÇÃO), ou cadastre serviços, profissionais e expediente na aba **Salão** e clientes na aba **Clientes**.
2. Em Agenda, crie uma reserva manual usando cliente, profissional, serviço e data/horário dentro do expediente. Confira as visões diária, semanal e completa, cancelamento e reagendamento.
3. Em Instalação › Testar o robô (sem WhatsApp), selecione Cliente DEMONSTRAÇÃO e ative o simulador local. Envie `oi`, `demo-service`, `demo-professional`, uma data futura em `DD/MM/AAAA`, horário disponível em `HH:mm` e `confirmar`. Essa confirmação grava na agenda local; não envia nada ao WhatsApp.
4. Digite `agendamentos` para listar as reservas futuras do cliente selecionado. Use `cancelar ID` e depois `confirmar`, ou `reagendar ID`, nova data, novo horário e `confirmar`. Copie o identificador da lista. Um conflito mantém o agendamento original. `menu` abandona a ação; `voltar` permite rever a etapa antes de confirmar.
5. Digite `atendente` para suspender a conversa; use o controle explícito de retomada na tela. Pausa do simulador e consentimento do teste de WhatsApp são controles separados e identificados.
6. Exportação JSON, restauração e exclusão confirmada ficam em Instalação › Cópia de segurança. O arquivo inclui dados pessoais e respostas; guarde-o em local privado. Restaurar substitui catálogo e agenda, limpa sessões/respostas e mantém automação pausada. Limites:5MiB e10milregistros; versões aceitas em `OPERATIONS.md`. A exportação permanece completa acima desses limites e avisa que não poderá ser restaurada nesta versão. Exporte os dados atuais antes de substituir.
7. Em Instalação › Mensagens do robô, ajuste saudação, entrada inválida e timeout. Métricas exigem consentimento separado e distinguem simulador de operação. Em Instalação › Funcionamento, salve diagnóstico sem dados pessoais; ele é diferente do backup completo.
8. Somente para teste físico autorizado, siga `PHYSICAL_TEST_PLAN.md`. O teste técnico responde à frase de teste; o modo operacional separado fica em Instalação › Conversas e exige vínculo explícito, ativação e consentimento. Nunca deduza a identidade somente pelo nome exibido.

## Roteiro de piloto — validações externas obrigatórias

1. **Ativação:** em Instalação › Ativação, copie o código do aparelho e envie a quem vendeu o Salão em Dia (botão "Enviar pelo WhatsApp"). Cole o código de ativação recebido e toque em Ativar; a tela deve mostrar "Ativado neste aparelho ✓". Não precisa de internet nem de conta. Instale no perfil principal do celular, fora de Apps Duplos ou Segundo Espaço.
2. **Salão:** informe nome, fuso (`America/Sao_Paulo` por padrão) e dados públicos usados nas respostas.
3. **Profissionais (aba Salão › Equipe):** cadastre cada profissional, jornada, intervalos, folgas e bloqueios.
4. **Serviços (aba Salão › Serviços):** informe nome (por exemplo, corte, escova, manicure, design de sobrancelha ou limpeza de pele), duração inteira e preço em reais; revise combinações com profissionais.
5. **Mensagens:** revise os textos determinísticos e o tempo de expiração. Não prometa horários antes da confirmação.
6. **WhatsApp Business:** instale/configure-o normalmente. No Salão em Dia, leia o consentimento e abra a tela oficial de acesso às notificações. Autorize explicitamente o **Salão em Dia** (serviço **Salão em Dia — mensagens**) e confirme o pacote no diagnóstico.
7. **Teste:** mantenha o bot pausado, use conversa fictícia e execute `PHYSICAL_TEST_PLAN.md`. Teste também transferência humana e retorno à automação.
8. **Operação:** faça backup/exportação inicial, ative o bot em horário acompanhado e saiba onde fica o botão de pausa.

## Checklist no estabelecimento

- [ ] Aparelho protegido, carregador/rede disponíveis e relógio/fuso corretos.
- [ ] Serviços, preços, durações, jornadas, intervalos e folgas revisados.
- [ ] Permissão e diagnóstico saudáveis; otimização de bateria avaliada conscientemente.
- [ ] Equipe treinada em pausa, atendimento humano e conflito manual.
- [ ] Testes de criação, consulta, cancelamento e reagendamento aprovados.
- [ ] Backup/exportação e contato de suporte conhecidos.
- [ ] Aviso do Google Play Protect (vigia de segurança do Android) liberado na instalação ("Mais detalhes" › "Instalar assim mesmo").
- [ ] No Android 13 ou mais novo, se aparecer "Acesso negado ao app" ao ligar o acesso a notificações, abrir Configurações › **Salão em Dia** › Informações do app (⋮) › "Permitir configurações restritas" e ligar o **Salão em Dia** (serviço **Salão em Dia — mensagens**) em Acesso a notificações.
- [ ] Conferido em Instalação que "Serviço conectado" está verde.
