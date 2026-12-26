# Definição de pronto

## Produto

- Serviços, profissionais, disponibilidade, clientes e agenda operam localmente.
- Reserva concorrente não produz sobreposição; cancelamento/reagendamento são idempotentes.
- Motor cobre caminho feliz, entradas inválidas, expiração, indisponibilidade e atendimento humano.
- Telas essenciais têm carregamento, vazio, erro, sucesso e confirmação destrutiva.

## Engenharia

- Build debug, testes unitários/Room locais, lint e verificação de segredos passam.
- APK debug é gerado e identificado por versão/hash.
- Outbox, deduplicação, retry, rate limit e circuit breaker são testados.
- Migrações preservam dados; encerramento/reinício não perde estado confirmado.
- Nenhum segredo ou dado pessoal integral aparece em código, artefatos ou logs.

## Comercial e operação

- Ativação offline por código assinado (válido, inválido e de outro aparelho) testada localmente.
- Sem backend, conta ou webhook no app; variante Play sem permissão `INTERNET` conferida no manifesto mesclado.
- Exportação, restauração e exclusão funcionam inclusive sem ativação válida.
- Instalação, suporte, privacidade, termos e release estão documentados.

## Evidência obrigatória

Cada item exige teste automatizado, saída de comando, inspeção registrada ou teste físico datado. Sem aparelho físico ou keystore de release, declarar respectivamente `PENDING_PHYSICAL_VALIDATION` ou assinatura pendente. O estado final só pode ser `CONCLUÍDO`, `CONCLUÍDO COM VALIDAÇÕES EXTERNAS PENDENTES` ou `BLOQUEADO`.
