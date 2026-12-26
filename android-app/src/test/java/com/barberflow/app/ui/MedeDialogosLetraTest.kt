package com.barberflow.app.ui

import android.content.Context
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.DadosDanificadosTela
import com.barberflow.app.RestoreCompletion
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.instalacao.CopiaPanel
import com.barberflow.app.screens.CopiaActions
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** MEDIÇÃO (não é conserto): o que some nas três janelas de apagar/restaurar conforme a tela e o tamanho da letra. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
class MedeDialogosLetraTest : ClientesHarness() {
    private var db: AppDatabase? = null

    @Before fun semAnimacao() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
    }

    @After fun fecha() { db?.close() }

    private fun copia(letra: Float, restaurar: Boolean) = mostrar(fontScale = letra) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            CopiaPanel(
                busy = false,
                actions = CopiaActions(
                    restoreUri = if (restaurar) Uri.parse("content://teste/copia.json") else null,
                    onExport = {}, onPickBackup = {}, onRestoreDismiss = {}, onRestoreConfirm = {}, onEraseConfirmed = {},
                ),
            )
        }
    }

    private fun rola(no: SemanticsNode): Boolean =
        generateSequence(no) { it.parent }.any { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) }

    /** Vê tudo antes de reprovar, para a mensagem trazer a medida inteira. */
    private fun mede(onde: String, titulo: String, inicioDoAviso: String, vararg botoes: String) {
        val janela = roots().last()
        val alturaDaTela = activity.resources.displayMetrics.heightPixels
        val textos = allUnmergedNodes().filter { it.config.getOrNull(SemanticsProperties.Text).orEmpty().size == 1 }
        fun texto(quer: (String) -> Boolean) = textos.last { quer(it.config[SemanticsProperties.Text].single().text) }
        val falhas = mutableListOf<String>()
        fun olha(nome: String, no: SemanticsNode, podeRolar: Boolean) {
            val layout = layoutMedido(no)
            val visivel = no.boundsInRoot
            val medida = "visível ${visivel.height.toInt()} de ${no.size.height}, linhas ${layout.lineCount}, letras até ${layout.getLineEnd(layout.lineCount - 1)}/${layout.layoutInput.text.length}"
            println("MEDIU $onde $nome: $medida, rola=${rola(no)}, caixa=$visivel")
            if (podeRolar && rola(no)) return
            if (layout.didOverflowHeight || visivel.height < no.size.height - 1f || visivel.width < no.size.width - 1f) falhas += "$nome CORTADO ($medida)"
        }
        olha("título", texto { it == titulo }, true)
        olha("aviso", texto { it.startsWith(inicioDoAviso) }, true)
        for (rotulo in botoes) olha("botão '$rotulo'", texto { it == rotulo }, false)
        if (janela.size.height > alturaDaTela) falhas += "janela ${janela.size.height} maior que a tela $alturaDaTela"
        println("MEDIU $onde janela ${janela.size.height} de $alturaDaTela: $falhas")
        assertTrue("MEDIDA $onde (janela ${janela.size.height} de $alturaDaTela px): $falhas", falhas.isEmpty())
    }

    private fun apagar(onde: String, letra: Float) {
        copia(letra, restaurar = false)
        clicar("Apagar todos os dados")
        mede("apagar $onde $letra", "Apagar todos os dados?", "Clientes, serviços, equipe, horários e agendamentos serão", "Apagar tudo", "Cancelar")
    }

    private fun restaurar(onde: String, letra: Float) {
        copia(letra, restaurar = true)
        mede("restaurar $onde $letra", "Restaurar substitui a agenda atual. Continuar?", "Os clientes, serviços, equipe", "Restaurar", "Cancelar")
    }

    private fun zero(onde: String, letra: Float) {
        val banco = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).build().also { db = it }
        mostrar(fontScale = letra) {
            DadosDanificadosTela(db = banco, dano = DanoNoBanco(1_000L, "x.danificado-1"), restaurar = { _, _ -> RestoreCompletion.COMPLETE }, zerar = { RestoreCompletion.COMPLETE })
        }
        clicar("Começar do zero")
        mede("zero $onde $letra", "Começar do zero?", "A agenda, os clientes e os serviços começam vazios", "Sim, começar do zero", "Voltar")
    }

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `apagar estreita letra 1_3`() = apagar("estreita", 1.3f)

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `apagar estreita letra 2_0`() = apagar("estreita", 2.0f)

    @Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
    @Test fun `apagar comum letra 1_3`() = apagar("comum", 1.3f)

    @Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
    @Test fun `apagar comum letra 2_0`() = apagar("comum", 2.0f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `apagar deitadabaixa letra 1_0`() = apagar("deitadabaixa", 1.0f)

    @Config(sdk = [34], qualifiers = "w851dp-h393dp-land-xhdpi")
    @Test fun `apagar deitada letra 1_3`() = apagar("deitada", 1.3f)

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `restaurar estreita letra 1_3`() = restaurar("estreita", 1.3f)

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `restaurar estreita letra 2_0`() = restaurar("estreita", 2.0f)

    @Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
    @Test fun `restaurar comum letra 1_3`() = restaurar("comum", 1.3f)

    @Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
    @Test fun `restaurar comum letra 2_0`() = restaurar("comum", 2.0f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `restaurar deitadabaixa letra 1_0`() = restaurar("deitadabaixa", 1.0f)

    @Config(sdk = [34], qualifiers = "w851dp-h393dp-land-xhdpi")
    @Test fun `restaurar deitada letra 1_3`() = restaurar("deitada", 1.3f)

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `zero estreita letra 1_3`() = zero("estreita", 1.3f)

    @Config(sdk = [34], qualifiers = "w320dp-h640dp-xhdpi")
    @Test fun `zero estreita letra 2_0`() = zero("estreita", 2.0f)

    @Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
    @Test fun `zero comum letra 1_3`() = zero("comum", 1.3f)

    @Config(sdk = [34], qualifiers = "w393dp-h851dp-xhdpi")
    @Test fun `zero comum letra 2_0`() = zero("comum", 2.0f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `zero deitadabaixa letra 1_0`() = zero("deitadabaixa", 1.0f)

    @Config(sdk = [34], qualifiers = "w851dp-h393dp-land-xhdpi")
    @Test fun `zero deitada letra 1_3`() = zero("deitada", 1.3f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `apagar xbaixa letra 1_3`() = apagar("xbaixa", 1.3f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `apagar xbaixa letra 2_0`() = apagar("xbaixa", 2.0f)

    @Config(sdk = [34], qualifiers = "w851dp-h393dp-land-xhdpi")
    @Test fun `apagar xdeitada letra 2_0`() = apagar("xdeitada", 2.0f)

    @Config(sdk = [34], qualifiers = "w320dp-h240dp-xhdpi")
    @Test fun `apagar xcontrole letra 2_0`() = apagar("xcontrole", 2.0f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `restaurar xbaixa letra 1_3`() = restaurar("xbaixa", 1.3f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `restaurar xbaixa letra 2_0`() = restaurar("xbaixa", 2.0f)

    @Config(sdk = [34], qualifiers = "w851dp-h393dp-land-xhdpi")
    @Test fun `restaurar xdeitada letra 2_0`() = restaurar("xdeitada", 2.0f)

    @Config(sdk = [34], qualifiers = "w320dp-h240dp-xhdpi")
    @Test fun `restaurar xcontrole letra 2_0`() = restaurar("xcontrole", 2.0f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `zero xbaixa letra 1_3`() = zero("xbaixa", 1.3f)

    @Config(sdk = [34], qualifiers = "w640dp-h320dp-land-xhdpi")
    @Test fun `zero xbaixa letra 2_0`() = zero("xbaixa", 2.0f)

    @Config(sdk = [34], qualifiers = "w851dp-h393dp-land-xhdpi")
    @Test fun `zero xdeitada letra 2_0`() = zero("xdeitada", 2.0f)

    @Config(sdk = [34], qualifiers = "w320dp-h240dp-xhdpi")
    @Test fun `zero xcontrole letra 2_0`() = zero("xcontrole", 2.0f)
}
