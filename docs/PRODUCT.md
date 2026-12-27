# Salão em Dia — Produto

## Visão

Salão em Dia é um aplicativo Android, em português brasileiro, para automatizar de forma determinística o agendamento de salões de beleza (cabelo, unha, sobrancelha e estética) a partir de notificações do WhatsApp Business. O processamento operacional, os dados de agenda e a verificação da ativação permanecem 100% no aparelho, sem backend, conta ou checkout dentro do app.

## Público e proposta

- Salões de beleza pequenos (cabelo, unha, sobrancelha e estética) que usam um celular do estabelecimento.
- Ativação offline por código assinado gerado pelo dono fora do aplicativo (o valor é definido na venda direta fora do app), nas modalidades permanente (`lifetime`), teste grátis (`--teste` de 1 a 30 dias, padrão 7), planos pagos com prazo (`--meses 1|3|6`) e código de revisor (`--revisor`, 12 meses, aceito apenas na variante Google Play).
- Uma ativação por aparelho (mudar de celular exige gerar um novo código para o novo aparelho).
- Distribuição por APK direto assinado (com canal opcional de atualização assinado) e variante Google Play (`-Pdistribuicao=play`, sem permissão `INTERNET`), sem envio em massa e sem iniciar conversas.

## Escopo do MVP

Cadastro de serviços, profissionais, jornada, intervalos e folgas; clientes e controle de conversas; agenda diária/semanal; agendamento manual; consulta, criação, cancelamento e reagendamento por uma máquina de estados; transferência ao atendente; diagnóstico redigido; exportação, restauração e exclusão local; ativação offline por código assinado.

## Fora do escopo

Restaurantes, delivery, clínicas, lojas, campanhas, spam, IA generativa, instalação silenciosa, API oficial do WhatsApp e automação por Accessibility como estratégia primária.

## Princípios

1. Offline-first e operação local.
2. Consentimento explícito e menor privilégio.
3. Mensageria substituível; domínio independente de Android/WhatsApp.
4. Idempotência, prevenção de reserva dupla e recuperação após reinício.
5. Nenhum segredo no APK e nenhum conteúdo sensível em logs de produção.

## Métricas locais e consentidas

Contar apenas agendamentos iniciados/concluídos, falhas e transferências humanas. Não coletar conteúdo desnecessário de mensagens. A ativação de telemetria futura exige consentimento e documentação própria.
