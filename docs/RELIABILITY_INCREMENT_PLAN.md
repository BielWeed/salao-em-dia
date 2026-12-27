# Recuperação limitada e onboarding

> Registro histórico (16/09/2026): documento anterior à mudança de nome para Salão em Dia e à substituição do backend Supabase pela ativação offline (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). As referências abaixo a Room v6, conta e onboarding da época refletem aquele incremento; hoje não há conta nem servidor.

1. Room v6 adiciona prazo da próxima tentativa à outbox. Dispatcher operacional pode recolocar em PENDING somente um resultado explícito Unavailable, que prova ausência de efeito, com no máximo três claims e esperas de 1 e 5 segundos. Failed, exceção, cancelamento e UNCERTAIN nunca são repetidos. Simulador preserva comportamento anterior.
2. Um lote já deduplicado pode recuperar apenas a resposta pendente correspondente à última entrada daquele snapshot, ainda recente e com mesmo vínculo ativo. Não reprocessar transições ou reservas. Reinício exige nova notificação compatível, não persistência de PendingIntent nem promessa de execução WorkManager.
3. Serviço aguarda o prazo em coroutine limitada; antes de cada tentativa repete gates de consentimento/licença/vínculo/snapshot. Snapshot alterado, remoção, pausa, vencimento ou limite encerram recuperação. Uma nova entrada substitui pendências antigas.
4. Testes reproduzem ausência temporária de ação, backoff, limite de claims, reinício com pending, snapshot antigo, falha incerta e ausência de reserva duplicada. Migrações e restauração v6 permanecem pausadas.
5. Em paralelo, onboarding orienta catálogo/expediente, simulador, conta e conversas por estados reais, permitindo continuar na agenda local sem conta ou consentimento automático. Término é persistido somente por ação explícita; tutorial pode ser reaberto.

Cada entrega terá revisão, Gradle completo e checkpoint. Nenhuma mensagem real ou chamada comercial externa será realizada.
