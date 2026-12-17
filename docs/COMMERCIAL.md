# Oferta comercial inicial

> Valores e textos exigem aprovação comercial/jurídica antes da venda.

**Modelo: venda única, sem servidor** (decisão de 15/12/2026; desenho em
`docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). O modelo anterior, de assinatura
mensal com conta e checkout, foi arquivado em `docs/arquivo/`.

## Licença

Uma compra libera o **Salão em Dia** em **um aparelho**, sem prazo de validade ("vitalícia" refere-se ao
direito de uso da versão e das condições descritas na oferta; a redação e o suporte precisam de revisão
jurídica). O preço é definido por quem vende. Sem ativação, a agenda funciona normalmente; só o robô do
WhatsApp fica desligado. Nada da ativação apaga dados nem bloqueia exportação.

## Como a venda acontece

1. Quem compra instala o APK de venda e abre **Instalação › Ativação**, que mostra o código do aparelho
   (7 grupos de 4 caracteres), com botões para copiar e enviar pelo WhatsApp.
2. O pagamento é combinado fora do aplicativo. O aplicativo não recebe nem guarda dados de cartão.
3. Quem vende gera o código de ativação com `Gerar-Codigo-Salao-em-Dia.bat`, que também anota a venda em
   `registro.csv`, e manda o código ao salão.
4. No aparelho do salão, basta colar o código (pode colar a mensagem inteira) e tocar em **Ativar**. Funciona sem internet.

Reinstalar o app no mesmo aparelho, com o mesmo APK de venda, mantém o código do aparelho: o mesmo
código de ativação vale de novo. Aparelho novo ou restauração de fábrica pede código novo.

## Limites

Código de aparelho de APK de teste (debug) é diferente do de APK de venda: só gere códigos para o APK de
venda. Perder a pasta `SalaoEmDia-Licencas` (chave de venda e selo do app) impede emitir novos códigos e
atualizar o app dos clientes; mantenha cópia em pen drive (receita em `PROXIMO-PASSO.md`).
