# Configuração e operação local

> Registro histórico (16/09/2026): documento anterior à mudança de nome para Salão em Dia e à substituição do backend Supabase pela ativação offline (15/12/2026; ver `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). As referências abaixo a telas, divisão de territórios e fluxo de entrega refletem aquele incremento; para o estado atual, consulte `README.md` e `docs/ARCHITECTURE.md`.

Escopo autorizado pelo MVP, sem serviços externos novos.

1. Persistir configurações de conversa em Room: timeout entre 1 e 120 minutos e saudação/entrada inválida editáveis e limitadas. Instruções determinísticas e confirmações de reserva permanecem estruturadas pelo motor. Aplicar na próxima transição, sem compartilhar estado mutável entre conversas. Tela Configurações com validação e restauração dos padrões.
2. Métricas agregadas locais, inicialmente desligadas: início de fluxo de reserva, reserva confirmada, tentativa de reserva recusada e transferência humana. Atualizar na mesma transação do evento, sem contar deduplicação/pausa; nenhuma mensagem ou identificador nas métricas. Separar simulador de operação real. Revogar consentimento elimina contagens. Restauração não importa consentimento nem contagens. Testar consentimento, idempotência, rollback e migração.
3. Verificação manual de atualização: endereço HTTPS e chave pública independentes configurados no build, manifesto assinado limitado, versão monotônica, validade e link HTTPS no mesmo host configurado. Sem configuração, mostrar indisponibilidade objetiva. Após verificar, usuário abre página de download; Android continua responsável pela instalação/assinatura do APK. Sem instalação silenciosa ou polling. Testar assinatura, expiração, versão, URL e limites. Nenhum endpoint real inventado.
4. Coordenador executa Gradle, regressões e lint; revisão independente precede commit. Configuração de publicação, teste físico e assinatura de release permanecem externos.

Territórios: agente de dados possui AppDatabase, migração/schema, LocalDataTransfer, coordenador/motor e testes, novo SettingsPanel; coordenador possui update/, build.gradle.kts, OperationalApp e documentação. Revisor somente leitura. Agente não executa Gradle: solicita RED/GREEN ao coordenador.
