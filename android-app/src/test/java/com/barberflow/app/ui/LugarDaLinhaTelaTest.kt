package com.barberflow.app.ui

import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ConversationSessionEntity
import com.barberflow.app.data.MessagingBindingEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.screens.WAITING_RETURN_LABEL
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/**
 * Testes de tela para [LugarDaLinha]: evita que dois toques rápidos em listas que sobem ao concluir
 * um item ("Esperando atendimento" em Clientes e "Feito" nos lembretes) atinjam a pessoa de baixo.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class LugarDaLinhaTelaTest : ShellHarness() {

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private fun avancarUmQuadro(ms: Long = 20L) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        val activity = controller?.get() ?: return
        val windows = listOf(activity.window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        windows.filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }.forEach { it.measureAndLayoutForTest() }
    }

    /**
     * Enquanto grava, a barra de progresso anima sem fim e cada quadro adiantava sozinho o relógio da tela: os 500 ms venciam
     * antes do segundo toque. Assim um quadro só sai quando o teste anda o relógio.
     */
    private fun umQuadroPorVez() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    /** O próprio teste se acusa se o relógio correr: aí o segundo toque não seria imediato. */
    private fun confereToqueImediato(primeiroToqueMs: Long) {
        val passou = SystemClock.uptimeMillis() - primeiroToqueMs
        assertTrue("o relógio do teste correu $passou ms; o segundo toque não seria imediato", passou < ESPERA_MUDANCA_LUGAR_MS)
    }

    /**
     * Espera a gravação, que corre em outra thread, andando só 1 ms no relógio da tela por volta: no total menos que
     * [ESPERA_MUDANCA_LUGAR_MS]. Num computador lento o bloqueio não vence antes de o teste dar o segundo toque.
     */
    private fun esperarQuadro(mensagem: String, condicao: () -> Boolean) {
        var tentativas = 0L
        while (!condicao() && tentativas++ < ESPERA_MUDANCA_LUGAR_MS - 100L) {
            Thread.sleep(20)
            avancarUmQuadro(ms = 1L)
        }
        assertTrue(mensagem, condicao())
    }

    private fun tocarSemAvancar(node: SemanticsNode, nome: String) {
        val acao = node.config.getOrNull(SemanticsActions.OnClick)?.action ?: error("'$nome' não é tocável")
        check(acao.invoke()) { "o botão '$nome' recusou o toque" }
    }

    private fun botaoDevolverOrNull(activity: ShellTestActivity, nome: String): SemanticsNode? {
        val esperado = "$WAITING_RETURN_LABEL: $nome"
        return roots(activity).asReversed().flatMap { it.walk().toList() }.firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(esperado)
        }
    }

    private fun botaoDevolver(activity: ShellTestActivity, nome: String): SemanticsNode =
        botaoDevolverOrNull(activity, nome) ?: error("nenhum botão '$WAITING_RETURN_LABEL: $nome'; textos: ${texts(activity)}")

    private fun botoesFeito(activity: ShellTestActivity): List<SemanticsNode> =
        roots(activity).asReversed().flatMap { it.walk().toList() }.filter { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Feito" } }
        }.sortedBy { it.boundsInRoot.top }

    @Test
    fun `waiting for barber ignores immediate tap on the row that moved up and accepts after 500 ms`() {
        val now = System.currentTimeMillis()
        val chatAna = "wa:" + "a".repeat(64)
        val chatBruno = "wa:" + "b".repeat(64)
        runBlocking {
            db.dao().saveClient(ClientEntity("c1", "Ana Silva", "34991110001"))
            db.dao().saveClient(ClientEntity("c2", "Bruno Costa", "34991110002"))
            db.dao().saveMessagingBinding(MessagingBindingEntity(chatAna, "Ana Silva", "c1", paused = false, lastSeenAt = now - 10 * 60_000L))
            db.dao().saveMessagingBinding(MessagingBindingEntity(chatBruno, "Bruno Costa", "c2", paused = false, lastSeenAt = now - 5 * 60_000L))
            db.dao().saveConversation(ConversationSessionEntity(chatAna, "c1", "HUMAN", null, null, null, null, false, now - 10 * 60_000L, "k-ana"))
            db.dao().saveConversation(ConversationSessionEntity(chatBruno, "c2", "HUMAN", null, null, null, null, false, now - 5 * 60_000L, "k-bruno"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.Tab(MainTab.CLIENTES)))
        activity.shows("Esperando atendimento (2)", "Ana Silva", "Bruno Costa")
        val botaoAna = botaoDevolver(activity, "Ana Silva")
        val botaoBrunoInicial = botaoDevolver(activity, "Bruno Costa")
        assertTrue("Ana precisa aparecer acima de Bruno", botaoAna.boundsInRoot.top < botaoBrunoInicial.boundsInRoot.top)

        umQuadroPorVez()
        val primeiroToqueMs = SystemClock.uptimeMillis()
        tocarSemAvancar(botaoAna, "Devolver Ana")
        esperarQuadro("a 2ª conversa subiu e o botão voltou a ficar livre") {
            runBlocking { db.dao().conversation(chatAna) == null } &&
                texts(activity).contains("Esperando atendimento (1)") &&
                botaoDevolverOrNull(activity, "Bruno Costa")?.config?.contains(SemanticsProperties.Disabled) == false
        }

        // Toque imediato (< 500 ms) na 2ª linha que acabou de subir: ignorado.
        val botaoBrunoSubiu = botaoDevolver(activity, "Bruno Costa")
        assertFalse("o botão do 2º já está habilitado (não é host.busy)", botaoBrunoSubiu.config.contains(SemanticsProperties.Disabled))
        confereToqueImediato(primeiroToqueMs)
        tocarSemAvancar(botaoBrunoSubiu, "Devolver Bruno imediato")
        repeat(8) {
            Thread.sleep(25)
            avancarUmQuadro()
        }
        runBlocking {
            assertNull("a 1ª conversa foi devolvida", db.dao().conversation(chatAna))
            assertEquals("a 2ª conversa não pode ser devolvida logo após subir", "HUMAN", db.dao().conversation(chatBruno)?.step)
        }
        assertTrue("a 2ª conversa continua no cartão", texts(activity).contains("Esperando atendimento (1)"))

        // Passados 500 ms, tocar de novo devolve a 2ª conversa.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ESPERA_MUDANCA_LUGAR_MS))
        avancarUmQuadro()
        tocarSemAvancar(botaoDevolver(activity, "Bruno Costa"), "Devolver Bruno depois de 500 ms")
        esperarQuadro("depois de 500 ms a 2ª conversa é devolvida") {
            runBlocking { db.dao().conversation(chatBruno) == null } &&
                texts(activity).none { it.startsWith("Esperando atendimento") }
        }
    }

    @Test
    fun `reminders Feito ignores immediate tap on the row that moved up and accepts after 500 ms`() {
        val now = System.currentTimeMillis()
        val start1 = now + 2 * 3_600_000L
        val start2 = now + 3 * 3_600_000L
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 4_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Marcos"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveClient(ClientEntity("c1", "Carla Dias", "34992220001"))
            db.dao().saveClient(ClientEntity("c2", "Diego Neves", "34992220002"))
            db.dao().insertAppointment(AppointmentEntity("a1", "c1", "p1", "s1", start1, start1 + 1_800_000L, "CONFIRMED"))
            db.dao().insertAppointment(AppointmentEntity("a2", "c2", "p1", "s1", start2, start2 + 1_800_000L, "CONFIRMED"))
            db.dao().insertReminder(ReminderEntity("r1", "a1", start1 - 1_800_000L, "PENDING", "req-lugar-1"))
            db.dao().insertReminder(ReminderEntity("r2", "a2", start2 - 1_800_000L, "PENDING", "req-lugar-2"))
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes de hoje e próximos", "Carla Dias", "Diego Neves")
        val iniciais = botoesFeito(activity)
        assertEquals("esperava 2 botões Feito", 2, iniciais.size)

        umQuadroPorVez()
        val primeiroToqueMs = SystemClock.uptimeMillis()
        tocarSemAvancar(iniciais.first(), "Feito 1º lembrete")
        esperarQuadro("o 1º lembrete foi concluído e o 2º subiu com o botão livre") {
            runBlocking { db.dao().reminder("r1")?.status } == "DONE" &&
                botoesFeito(activity).singleOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
        }

        // Toque imediato (< 500 ms) no 2º lembrete que acabou de subir: ignorado.
        val segundoBotao = botoesFeito(activity).single()
        assertFalse("o botão do 2º lembrete já está habilitado (não é host.busy)", segundoBotao.config.contains(SemanticsProperties.Disabled))
        confereToqueImediato(primeiroToqueMs)
        tocarSemAvancar(segundoBotao, "Feito 2º lembrete imediato")
        repeat(8) {
            Thread.sleep(25)
            avancarUmQuadro()
        }
        runBlocking {
            assertEquals("o 1º lembrete foi marcado como feito", "DONE", db.dao().reminder("r1")?.status)
            assertEquals("o 2º lembrete não pode ser marcado logo após subir", "PENDING", db.dao().reminder("r2")?.status)
        }
        assertEquals("o botão Feito do 2º lembrete continua na tela", 1, botoesFeito(activity).size)

        // Passados 500 ms, tocar de novo marca o 2º lembrete como feito.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ESPERA_MUDANCA_LUGAR_MS))
        avancarUmQuadro()
        tocarSemAvancar(botoesFeito(activity).single(), "Feito 2º lembrete depois de 500 ms")
        esperarQuadro("depois de 500 ms o 2º lembrete é marcado como feito") {
            runBlocking { db.dao().reminder("r2")?.status } == "DONE" &&
                botoesFeito(activity).isEmpty()
        }
    }
}
