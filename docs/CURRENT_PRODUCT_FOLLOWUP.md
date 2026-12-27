# Continuidade do produto atual

> Registro histórico (16/09/2026): documento anterior à mudança de nome para Salão em Dia e à substituição do backend Supabase pela ativação offline (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). As referências abaixo a Barber Flow, barbearia/barbeiro, trial/Supabase e Mercado Pago refletem o estado da época.

Data: 16/09/2026. Registro de decisões e evidências da conversa, não declaração de conclusão comercial.

## Evidências novas

- O artefato externo `BarberFlow-supabase-test-result.json` registra oito migrations, 14 tabelas com RLS, função license-cache ativa com verificação JWT, recusa HTTP 401 sem autenticação e instalação do APK de teste.
- A captura enviada pelo proprietário às 19h50 mostra conta conectada, barbearia cadastrada, “Licença verificada: trial” e validade em 23/09/2026. Isto sustenta a verificação da licença exibida no aparelho; não comprova todo o ciclo de expiração, renovação e revogação.
- O proprietário confirmou recebimento do menu operacional e criação do agendamento na Agenda, seguida de cancelamento bem-sucedido.
- A captura das 20h10–20h12 mostra consulta, comando de reagendamento, nova data/horário, confirmação e resposta de sucesso. A integridade final da agenda após reagendamento e casos concorrentes continuam exigindo os testes correspondentes.
- A interface expôs identificadores internos longos e textos técnicos, tornando evidente a necessidade de melhorar a experiência antes do piloto.

São evidências físicas parciais fornecidas pelo proprietário. Não representam certificação de todos os aparelhos, repouso prolongado, todas as falhas de rede ou prontidão comercial. Não copiar emails, nomes de contatos ou conteúdo pessoal das capturas para este documento.

## Escopo aprovado para o próximo incremento

1. Manter o adaptador de notificações/RemoteInput. A alternativa QR/enquetes fica adiada conforme FUTURE_QR_MESSAGING.md.
2. Trocar IDs expostos por escolhas numeradas em serviços, profissionais e agendamentos. Preservar IDs internos e associar cada escolha à lista efetivamente apresentada na sessão, sem recalcular silenciosamente a numeração após mudanças no catálogo/agenda.
3. Melhorar as mensagens em português e apresentar datas legíveis. Manter confirmações de ações e instruções de recuperação claras.
4. Permitir ao barbeiro personalizar mensagens com etiquetas visuais: Nome do cliente, Serviço, Data e Horário, entre outras que o contexto realmente disponibilizar.
5. Inserir etiquetas por toque na posição do cursor e por arraste no editor. Tratar cada etiqueta como uma unidade; o barbeiro não precisa digitar nem conhecer marcadores entre chaves.
6. Mostrar prévia com dados fictícios e permitir restaurar o padrão. Manter opções de resposta e informações indispensáveis sob controle do motor, para uma edição não impedir o atendimento.

Esses itens são requisitos acordados, **ainda não implementados neste registro**. A configuração atual contém somente personalização limitada; não tratá-la como editor completo.

## Verificação necessária no incremento

- Testar seleção numerada após reinício, expiração, exclusão/alteração de item e mensagens inválidas; nunca selecionar outra reserva por mudança de posição na lista.
- Testar edição, inserção, remoção integral, persistência e restauração de etiquetas, além de variáveis indisponíveis no contexto.
- Preservar testes de licença, consentimento, pausa, atendimento humano, dupla reserva, outbox, replay, cancelamento e reagendamento.
- Rodar testes Android, lint e build com a configuração pública do projeto de teste; não incorporar material privado ao APK.
- Revisar as mudanças, instalar como atualização preservando dados e repetir os fluxos no aparelho com o proprietário.

## Pendências posteriores para encerramento

Conferir a definição de pronto e o checklist de release após esse incremento. Permanecem validações de pagamentos Mercado Pago sandbox, segurança/ciclo de licença e matriz física completa, além de assinatura de release, revisão jurídica e piloto. Não cobrar clientes nem declarar o produto comercial concluído por causa dos testes parciais acima.
