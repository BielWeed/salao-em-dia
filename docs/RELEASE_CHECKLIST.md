# Checklist de release 1.0.0

## Código e qualidade

- [ ] Branch limpa; versão e changelog conferidos.
- [ ] Build, testes (fatiados no CI), lint, migrações Room locais e detecção de segredos verdes.
- [ ] Concorrência, outbox, replay, redaction e restauração testados.
- [ ] Dependências/licenças revisadas; achados críticos/altos corrigidos.

## Produto

- [ ] Onboarding, permissões, agenda, atendimento humano, exportação e exclusão verificados.
- [ ] Ativação offline por código testada (código válido, inválido, de outro aparelho e sem ativação).
- [ ] Modo demonstração identificado; nenhum botão principal inoperante.
- [ ] Teste físico do plano aprovado em dispositivos-alvo.

## Ativação offline e canal de atualização

- [ ] Chaves privadas (`chave-venda.pk8`, `chave-atualizacao.pk8` e `release.keystore`) fora do repositório, com backup seguro do dono.
- [ ] `android-app/licensing-keys.json` contendo apenas a chave pública de venda (sem chave de teste antiga).
- [ ] No APK direto, canal de atualização configurado e manifesto assinado após o upload do APK; na variante Play (`-Pdistribuicao=play`), confirmar manifesto mesclado sem `INTERNET` nem autoatualizador.

## Distribuição

- [ ] Keystore de produção criado e guardado fora do repositório; backup e responsáveis definidos.
- [ ] APK release assinado, `apksigner verify` aprovado e SHA-256 publicado por canal confiável.
- [ ] Instalação/atualização manual testada sem perda de dados; rollback documentado.
- [ ] Privacidade e termos revisados juridicamente e aceitos no onboarding.

Não publicar, cobrar ou contatar clientes sem autorização explícita.

## Leitura deste checklist na entrega local

As caixas acima representam **release comercial 1.0.0**, não a compilação debug. Componentes locais têm testes registrados em `VALIDATION_2026-09-16.md`; nenhuma caixa de aparelho, assinatura ou revisão jurídica pode ser presumida a partir desses testes. Passos para assinatura controlada: `RELEASE_SIGNING.md`. A versão atual do app é definida por `versionCode`/`versionName` em `android-app/build.gradle.kts` (não mais `0.1.0`; hoje `0.5.82` / `versionCode 86`).
