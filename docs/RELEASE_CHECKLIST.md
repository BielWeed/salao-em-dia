# Checklist de release 1.0.0

## Código e qualidade

- [ ] Branch limpa; versão e changelog conferidos.
- [ ] Build, testes (fatiados no CI), lint, migrações locais até Room 17 (`17.json` / `IndexMigration16To17Test`) e detecção de segredos (`gitleaks v8.30.1` MIT verificado por SHA-256) verdes.
- [ ] Concorrência, outbox, replay, redaction e restauração (formatos 2–17) testados.
- [ ] Dependências/licenças revisadas; achados críticos/altos corrigidos.

## Produto

- [ ] Onboarding, permissões, agenda, atendimento humano, exportação e exclusão verificados.
- [ ] Ativação offline por código testada (código válido, inválido, de outro aparelho, sem ativação e planos `--teste`, `--meses` 1/3/6, permanente e `--revisor` na variante Play).
- [ ] Sem dados de demonstração; nenhum botão principal inoperante.
- [ ] Teste físico do plano aprovado em dispositivos-alvo.

## Ativação offline e canal de atualização

- [ ] Arquivos privados e de configuração da assinatura/chaves (`chave-venda.pk8`, `chave-venda.kid`, `chave-atualizacao.pk8`, `chave-atualizacao.pub`, `release.keystore` e `keystore.properties`) fora do repositório, com backup seguro do dono.
- [ ] `android-app/licensing-keys.json` contendo apenas a chave pública de venda (sem chave de teste antiga).
- [ ] No APK direto, canal de atualização configurado (`chave-atualizacao.pub` / `SALAO_EM_DIA_UPDATE_PUBLIC_KEY`) e manifesto assinado após o upload do APK; na variante Play (`-Pdistribuicao=play`), confirmar manifesto mesclado com `targetSdkVersion="36"` e sem permissões/componentes proibidos (`INTERNET`, `REQUEST_INSTALL_PACKAGES`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `WRITE_SECURE_SETTINGS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `RoboLigadoService`, `UpdateInstallReceiver`, `UpdateCheckReceiver`).

## Distribuição

- [ ] Keystore de produção criado e guardado fora do repositório; backup e responsáveis definidos.
- [ ] APK release direto assinado (`apksigner verify` aprovado e SHA-256 publicado por canal confiável) e AAB para Google Play gerado via `-Pdistribuicao=play :android-app:bundleRelease` (`android-app-play-release.aab`, sem `chave-atualizacao.pub`).
- [ ] Quando `isMinifyEnabled = true` for ligado no futuro, arquivar `android-app/build/outputs/mapping/release/mapping.txt` junto de cada release do APK direto (`versionName`/`versionCode`) para desofuscação via `retrace` (o AAB da Google Play já embute `proguard.map`).
- [ ] Instalação/atualização manual testada sem perda de dados; rollback documentado.
- [ ] Privacidade e termos revisados juridicamente e aceitos no onboarding.

Não publicar, cobrar ou contatar clientes sem autorização explícita.

## Leitura deste checklist na entrega local

As caixas acima representam **release comercial 1.0.0**, não a compilação debug. Componentes locais têm testes registrados em `VALIDATION_2026-09-16.md`; nenhuma caixa de aparelho, assinatura ou revisão jurídica pode ser presumida a partir desses testes. Passos para assinatura controlada: `RELEASE_SIGNING.md`. A versão atual do app é definida por `versionCode`/`versionName` em `android-app/build.gradle.kts`.
