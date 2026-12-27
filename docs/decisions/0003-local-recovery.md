# ADR 0003 — isolamento e recuperação local

> **Status:** registro histórico do estado inicial do repositório, anterior à criação do remoto `BielWeed/salao-em-dia` e à renomeação de Barber Flow para Salão em Dia (não refletir este texto como estado atual de remoto, ambiente de build ou configuração).

O proprietário autorizou separar Barber Flow de `Documents/agente zcode` e executar diretamente, sem o despacho antigo. Somente arquivos Barber Flow foram copiados; nenhuma mudança foi feita na origem.

A nova cópia tem Git próprio, sem remote. Os commits mencionados na conversa anterior não existiam no checkout local; esta retomada não os apresenta como sua evidência.

Room v2 mantém agendamentos legados e recupera IDs de catálogos usando nomes “importado”. Preço zero nos serviços recuperados significa desconhecido, identificado no nome como “preço a definir”; o operador deve revisar preço/duração e configurar expediente. A duração de cada reserva anterior permanece intacta, inclusive no reagendamento.

Para teste técnico, a mensageria persiste a tentativa antes do RemoteInput e não repete envios incertos. Nenhuma garantia de entrega exatamente uma vez é possível por esse mecanismo. O agendamento automático requer integração posterior entre sessão, transação de reserva e outbox.

Build local usa JBR 21 do Android Studio e Android SDK 35 existente. Nenhuma assinatura de release foi criada. O teste SQL usou PostgreSQL 16 temporário no WSL, socket próprio e sem TCP, encerrado após a execução. Docker Desktop falhou na inicialização e não foi resetado.
