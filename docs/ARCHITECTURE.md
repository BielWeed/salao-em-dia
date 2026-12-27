# Arquitetura

## Visão geral

```text
Compose UI -> controladores/casos de uso -> Room e interfaces de domínio
                                       |-> motor de conversa puro
                                       |-> MessagingAdapter
Room/SQLite <- repositórios locais <- outbox/auditoria/deduplicação
AndroidNotificationMessagingAdapter <- NotificationListenerService/RemoteInput
ActivationController -> código de ativação assinado, conferido offline (sem servidor)
```

## Limites

- **Domínio:** Kotlin puro, datas inequívocas, fuso padrão `America/Sao_Paulo`, dinheiro em centavos, transições explícitas e sem dependência Android.
- **Dados locais:** Room, transações e índices para impedir sobreposição por profissional; repositórios expostos como interfaces; migrations testadas.
- **Mensageria:** `MessagingAdapter` possui implementação fake e Android. O listener filtra pacotes permitidos, normaliza, deduplica, localiza `RemoteInput` e responde via `PendingIntent`. Accessibility não integra o caminho primário.
- **Entrega:** outbox persistente com chave idempotente, retry com backoff limitado, limite por conversa e circuit breaker.
- **Sem servidor:** desde 15/12/2026 não há backend. A licença é um código de ativação ES256 emitido pela ferramenta do dono (`license-tool`) para o código do aparelho e conferido no aparelho, sem rede. Agenda, clientes e conversas não dependem da rede.

## Modelo operacional

O evento recebido é redigido antes de diagnóstico, deduplicado e rejeitado se globalmente pausado, em conversa humana ou reconhecido como resposta própria. O motor carrega estado, aplica uma transição determinística, persiste estado e mensagens da outbox na mesma fronteira transacional. O processador do listener despacha usando snapshot atual e registra somente metadados seguros. Não existe worker autônomo com garantia de entrega após reboot: nova notificação compatível é necessária.

## Segurança

- Não há backend, conta nem checkout no app: nenhum `service_role`, token de gateway ou webhook existe no produto atual.
- A chave privada de ativação (`chave-venda.pk8`) e a chave privada do canal de atualização (`chave-atualizacao.pk8`) ficam somente com o dono, fora do repositório; o APK contém apenas as chaves públicas (`android-app/licensing-keys.json` e, quando configurado no APK direto, `SALAO_EM_DIA_UPDATE_PUBLIC_KEY` / `chave-atualizacao.pub`).
- O código de ativação é assinado em ES256 e conferido localmente, sem internet; pode ser permanente (`lifetime`) ou com prazo (`--teste` de 1–30 dias, `--meses 1|3|6`), sempre preso ao aparelho (além do código `--revisor` de 12 meses aceito apenas na variante Google Play).
- O canal de atualização opcional do APK direto valida manifesto assinado (HTTPS) e SHA-256/assinatura do APK antes de abrir o `PackageInstaller` com confirmação explícita do usuário. A variante Google Play (`-Pdistribuicao=play`) desliga o atualizador e remove a permissão `INTERNET`.
- Exportação e exclusão continuam disponíveis mesmo sem ativação válida.

## Restrições conhecidas

A forma das notificações e a disponibilidade de `RemoteInput` são controladas pelo WhatsApp Business e pelo fabricante Android. A validação em aparelho real permanece obrigatória e o adaptador deve continuar substituível.

## Decisões

Consulte [`decisions/0001-offline-first.md`](decisions/0001-offline-first.md), [`decisions/0002-messaging-boundary.md`](decisions/0002-messaging-boundary.md) e [`decisions/0003-backend-boundary.md`](decisions/0003-backend-boundary.md) (histórico: o backend foi removido em 15/12/2026).
