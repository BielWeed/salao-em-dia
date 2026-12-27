# Oferta comercial inicial

> Valores e textos exigem aprovação comercial/jurídica antes da venda.

**Modelo: operação sem servidor, com ativação offline permanente, teste ou planos pagos com prazo**
(decisão de 15/12/2026; desenho em `docs/superpowers/specs/2026-12-15-ativacao-offline-design.md`). O
modelo anterior, de assinatura mensal com conta e checkout, foi arquivado em `docs/arquivo/`.

## Licença

A ativação offline libera o **Salão em Dia** em **um aparelho**, podendo ser permanente (`lifetime`, sem
prazo de validade), teste grátis (`--teste` de 1 a 30 dias; padrão de 7 dias no `.bat`) ou plano pago com
prazo (`--meses 1|3|6`: mensal, trimestral ou semestral) — a redação da oferta e o suporte precisam de
revisão jurídica. O preço é definido por quem vende. Sem ativação válida, a agenda funciona normalmente;
só o robô do WhatsApp fica desligado. Nada da ativação apaga dados nem bloqueia exportação.

## Como a venda acontece

1. Quem compra instala o app e abre **Instalação › Ativação**, que mostra o código do aparelho (7 grupos
   de 4 caracteres), com botão para copiar e, no APK direto, botão **Enviar pelo WhatsApp** (na variante
   Google Play não há botão **Enviar pelo WhatsApp**; a tela exibe apenas **Copiar** e o contato de
   suporte `(34) 99958-8039` em texto).
2. O pagamento é combinado fora do aplicativo. O aplicativo não recebe nem guarda dados de cartão.
3. Quem vende gera o código de ativação com `Gerar-Codigo-Salao-em-Dia.bat` (menu `1`–`5`: `1` permanente,
   `2` teste grátis de 7 dias, `3` mensal de 1 mês, `4` trimestral de 3 meses, `5` semestral de 6 meses; na
   renovação de `3`–`5`, consulta `registro.csv` e pergunta `S/N` entre somar ao vencimento atual ou contar
   de hoje), anota a emissão em `registro.csv` e manda o código ao salão.
4. No aparelho do salão, basta colar o código (pode colar a mensagem inteira) e tocar em **Ativar**. Funciona sem internet.

Reinstalar o app no mesmo aparelho, com o mesmo APK de venda, mantém o código do aparelho: o mesmo
código de ativação vale de novo. Aparelho novo ou restauração de fábrica pede código novo.

## Limites

Código de aparelho de APK de teste (debug) é diferente do de APK de venda: só gere códigos para o APK de
venda. Perder a pasta `SalaoEmDia-Licencas` (chave de venda e selo do app) impede emitir novos códigos e
atualizar o app dos clientes; mantenha cópia em pen drive (receita em `PROXIMO-PASSO.md`).
