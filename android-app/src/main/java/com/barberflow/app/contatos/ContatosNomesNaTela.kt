package com.barberflow.app.contatos

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import com.barberflow.app.data.AppDatabase

/**
 * A tela Clientes aprende o nome novo de quem foi renomeado nos contatos do celular (T14, [sincronizarNomesDosContatos]).
 *
 * - Só se a permissão de contatos JÁ existe: sem ela não lê nada e NUNCA pede (pedir é só no toque em "Continuar" da tela 07).
 * - No máximo uma vez por volta à tela: o efeito roda ao entrar; girar o celular refaz a composição mas não é uma volta nova
 *   ([ContatosFluxo.nomesAprendidosNestaVolta] vive na Activity), e sair da tela cancela a corrida sem deixar nada pela metade.
 *   Uma corrida cortada pela rotação não conta: a tela nova a refaz.
 * - Em segundo plano: a leitura dos contatos e as gravações rodam no IO dentro da sincronização.
 */
@Composable
internal fun SincronizarNomesAoEntrar(db: AppDatabase, fonte: ContatosFonte?, fluxo: ContatosFluxo) {
    val app = LocalContext.current.applicationContext
    LaunchedEffect(db, fluxo) {
        if (fluxo.nomesAprendidosNestaVolta) return@LaunchedEffect
        if (!temPermissaoDeContatos(app)) return@LaunchedEffect
        sincronizarNomesDosContatos(app, db, fonte = fonte)
        fluxo.nomesAprendidos()
    }
}
