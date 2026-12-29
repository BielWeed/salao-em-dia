package com.barberflow.app.ui

import android.os.Looper
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import com.barberflow.app.OperationalApp
import com.barberflow.app.OperationalDataFlows
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.MainTab
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Base compartilhada de [SalaoVinculosTest] e [SalaoVinculosParte2Test] (sem `@RunWith` para não rodar sozinha). */
internal abstract class SalaoVinculosTestBase : ShellHarness() {
    override val semAnimacao = true

    protected var tela: ActivityController<BarbeariaDefectsFlowActivity>? = null

    @After
    fun fecharTela() {
        tela?.let { runCatching { it.pause().stop().destroy() } }
        tela = null
        BarbeariaDefectsFlowActivity.contentProvider = null
    }

    protected fun semearComJornada() {
        semear()
        runBlocking {
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            db.dao().saveWorkingHours(WorkingHoursEntity("w2", "p2", 2, 9 * 60, 18 * 60))
        }
    }

    protected fun irPeloPassoAPasso() {
        clicar("Hoje")
        clicar("Instalação")
        clicar("Ajuda")
        mostra("Cadastrar equipe")
        clicar("Cadastrar equipe")
    }

    /** Toca em gravar com o banco ocupado e gira a tela antes de a gravação conseguir terminar. */
    protected fun girarGravando(rotulo: String, antesDeGravar: () -> Unit = {}) {
        val soltar = CountDownLatch(1)
        val ocupado = CountDownLatch(1)
        val dono = thread { db.runInTransaction { ocupado.countDown(); soltar.segura(); antesDeGravar() } }
        try {
            assertTrue(ocupado.await(10, TimeUnit.SECONDS))
            clicar(rotulo)
            Thread.sleep(100)
            tela!!.recreate()
            assenta()
        } finally {
            soltar.countDown()
            dono.join(10_000)
        }
    }

    protected fun escrever(campo: String, valor: String) {
        val no = nos().first { it.config.contains(SemanticsActions.SetText) && it.temTexto(campo) }
        check(no.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(valor))) { "o campo '$campo' recusou o texto" }
        assenta()
    }

    protected fun semear() = runBlocking {
        db.dao().saveService(ServiceEntity("s1", "Manicure", 45, 4_500L))
        db.dao().saveProfessional(ProfessionalEntity("p1", "Ana"))
        db.dao().saveProfessional(ProfessionalEntity("p2", "Bia"))
        db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
    }

    protected fun quemFaz(serviceId: String) =
        runBlocking { db.dao().professionalServicesForService(serviceId).map { it.professionalId } }

    protected fun vinculosDepoisDe(chegou: CompletableDeferred<Unit>): () -> Flow<List<ProfessionalServiceEntity>> = {
        flow {
            chegou.await()
            emitAll(db.dao().professionalServices())
        }
    }

    protected fun abrir(
        vinculos: () -> Flow<List<ProfessionalServiceEntity>>,
        profissionais: () -> Flow<List<ProfessionalEntity>> = { db.dao().professionals() },
        servicos: () -> Flow<List<ServiceEntity>> = { db.dao().services() },
        esperarManicure: Boolean = true,
    ) {
        val flows = OperationalDataFlows(
            services = servicos,
            professionals = profissionais,
            clients = { db.dao().clients() },
            appointments = { db.dao().appointments() },
            workingHours = { db.dao().workingHours() },
            timeBlocks = { db.dao().timeBlocks() },
            messagingBindings = { db.dao().messagingBindings() },
            settings = { db.dao().settings() },
            professionalServices = vinculos,
        )
        BarbeariaDefectsFlowActivity.contentProvider = {
            OperationalApp(
                db = db,
                initialState = AppNavigationState().navigate(Destination.Tab(MainTab.BARBEARIA)),
                dataFlows = flows,
            )
        }
        tela = Robolectric.buildActivity(BarbeariaDefectsFlowActivity::class.java).setup()
        assenta()
        if (esperarManicure) mostra("Manicure")
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    protected fun assenta() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            janelas().forEach { it.measureAndLayoutForTest() }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    protected fun janelas() = (
        listOf(tela!!.get().window.decorView) +
            ShadowDialog.getShownDialogs().filter { it.isShowing }.mapNotNull { it.window?.decorView }
        ).filter { it.isAttachedToWindow }.mapNotNull { findRoot(it) }

    /** Da janela de cima para a de baixo. */
    @OptIn(InternalComposeUiApi::class)
    private fun nos(): List<SemanticsNode> =
        janelas().asReversed().flatMap { it.semanticsOwner.rootSemanticsNode.walk().toList() }

    protected fun textos(): List<String> =
        nos().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { texto -> texto.text } }

    protected fun espera(motivo: String, pronto: () -> Boolean) {
        var tentativas = 0
        while (!pronto() && tentativas++ < 40) {
            Thread.sleep(25)
            assenta()
        }
        assertTrue("$motivo; na tela: ${textos()}", pronto())
    }

    protected fun mostra(vararg esperados: String) =
        espera("esperava ${esperados.toList()}") { textos().let { on -> esperados.all { e -> on.any { it.contains(e) } } } }

    /** A faixa de "salvo" usa Dispatchers.Main.immediate (Looper principal): avança além dos 4 s sem Thread.sleep. */
    protected fun passaOTempoDoAviso() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FEEDBACK_SUCCESS_DURATION_MS + 500L))
        assenta()
    }

    protected fun ficaNaTela(aviso: String) {
        mostra(aviso)
        passaOTempoDoAviso()
        mostra(aviso)
    }

    protected fun naoMostra(vararg proibidos: String) =
        espera("não esperava ${proibidos.toList()}") { textos().none { it in proibidos } }

    protected fun voltar() {
        tela!!.get().onBackPressedDispatcher.onBackPressed()
        assenta()
    }

    protected fun clicarUltimo(rotulo: String) {
        val no = nos().last { it.config.contains(SemanticsActions.OnClick) && it.temTexto(rotulo) }
        check(no.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$rotulo' recusou o toque" }
        assenta()
    }

    protected fun clicarDescricao(descricao: String) {
        val no = nos().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == descricao }
        } ?: error("nenhum botão com descrição '$descricao'; na tela: ${textos()}")
        check(no.config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$descricao' recusou o toque" }
        assenta()
    }

    private fun SemanticsNode.temTexto(rotulo: String) =
        walk().any { no -> no.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == rotulo } }

    private fun SemanticsNode.temDescricao(descricao: String) =
        walk().any { no ->
            no.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                .any { it == descricao || it.startsWith("$descricao, ") }
        }

    private fun botao(rotulo: String): SemanticsNode =
        nos().firstOrNull { it.config.contains(SemanticsActions.OnClick) && it.temTexto(rotulo) }
            ?: error("nenhum botão '$rotulo'; na tela: ${textos()}")

    protected fun chipDia(descricao: String): SemanticsNode =
        nos().firstOrNull { it.config.contains(SemanticsActions.OnClick) && it.temDescricao(descricao) }
            ?: error("nenhum chip '$descricao'; na tela: ${textos()}")

    protected fun desligado(rotulo: String) = botao(rotulo).config.contains(SemanticsProperties.Disabled)

    protected fun caixa(rotulo: String): ToggleableState =
        nos().first { it.config.contains(SemanticsProperties.ToggleableState) && it.temTexto(rotulo) }
            .config[SemanticsProperties.ToggleableState]

    protected fun clicar(rotulo: String) {
        check(botao(rotulo).config[SemanticsActions.OnClick].action!!.invoke()) { "o botão '$rotulo' recusou o toque" }
        assenta()
    }

    protected fun clicarChipDia(descricao: String) {
        check(chipDia(descricao).config[SemanticsActions.OnClick].action!!.invoke()) { "o chip '$descricao' recusou o toque" }
        assenta()
    }
}

internal const val SEM_NINGUEM = "Sem ninguém para fazer os serviços, o robô não consegue marcar horário."
internal const val JORNADA_SALVA = "Jornada salva. Agendamentos existentes foram preservados."
internal const val SEM_JORNADA = "Sem jornada de quem faz os serviços, o robô não consegue marcar horário."
