# `source .env` no Git Bash remove as aspas do BARBER_FLOW_LICENSE_KEYS_JSON

> Nota histórica pré-venda-única: `BARBER_FLOW_LICENSE_KEYS_JSON` foi substituída por `android-app/licensing-keys.json` (ativação offline sem servidor).

## Contexto
Rodar `:android-app:testDebugUnitTest` com as variáveis públicas exportadas a partir do `.env`
(necessárias para o build integrar login/licença), a partir do Git Bash.

## Descoberta
O Gradle falha na validação do `android-app/build.gradle.kts` ("must contain only kid -> base64
SPKI public EC P-256 keys"). Causa: `set -a; source .env; set +a` executa o bash quote removal —
o valor `{"kid":"base64=="}` chega ao Gradle como `{kid:base64==}` (JSON inválido). Em
PowerShell isso não acontece; só em shell POSIX.

## O que fazer diferente
Exportar preservando as aspas literais do arquivo, sem `source`:

```bash
export BARBER_FLOW_LICENSE_KEYS_JSON="$(grep '^BARBER_FLOW_LICENSE_KEYS_JSON=' .env | cut -d= -f2-)"
```

(as outras duas `BARBER_FLOW_*` não têm aspas e podem ir por `source` ou pelo mesmo padrão.)
