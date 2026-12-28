# Instalação e teste do APK

## Via ADB (desenvolvimento)

1. Gere o APK pelo script/comando documentado no README.
2. Confira o hash: `Get-FileHash <caminho-do-apk> -Algorithm SHA256` (no PowerShell do Windows) ou `sha256sum <caminho-do-apk>` (no Git Bash/Linux/macOS).
3. Conecte um aparelho de teste com depuração USB autorizada.
4. Execute `adb devices` e depois `adb install -r <caminho-do-apk>`.
5. Abra o app manualmente. Nunca automatize concessão ou contorne a tela oficial de acesso às notificações.

## Instalação comercial

Baixe somente do canal informado pela empresa, compare o SHA-256 publicado e permita instalação dessa fonte apenas durante o procedimento. Instale o APK assinado; em seguida, remova a permissão da fonte. Atualizações devem usar a mesma chave de assinatura. Android pode rejeitar downgrade ou assinatura divergente; não desinstale sem exportar, pois isso pode apagar dados locais.

## Configuração inicial

Conclua os passos iniciais (serviços, equipe/horários e primeiro cliente nas abas Salão e Clientes; ativação e robô em Instalação), conferindo o nome do salão em Instalação › Mensagens do robô e o fuso em Instalação › Funcionamento › Horário da agenda. Leia o consentimento, abra a configuração oficial do Android, habilite acesso às notificações e retorne para conferir o diagnóstico. Inicie pausado e siga `PHYSICAL_TEST_PLAN.md` antes de uso real.

## Desinstalação

Exporte dados se necessário, revogue acesso às notificações e então desinstale. A exclusão de dados locais é irreversível sem backup válido.
