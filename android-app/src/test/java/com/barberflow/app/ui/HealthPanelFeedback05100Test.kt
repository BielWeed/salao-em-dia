package com.barberflow.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.HEALTH_FEEDBACK_ERROR_TAG
import com.barberflow.app.data.OutboxEntity
import com.barberflow.app.instalacao.settingsActivityLauncher
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.Supplier
import kotlin.concurrent.thread

private const val BATTERY_ERROR_MESSAGE =
    "Não foi possível abrir as configurações de bateria. Abra Configurações › Apps › Salão em Dia."
private const val ACK_SUCCESS_MESSAGE =
    "Respostas incertas marcadas como conferidas. Nada foi reenviado."
private const val SAVE_SUCCESS_MESSAGE =
    "Diagnóstico salvo no destino escolhido. Nenhum arquivo foi enviado ao suporte."
private const val SAVE_DIAGNOSTIC_LABEL = "Salvar diagnóstico sem dados pessoais"

/**
 * Regressão de limpeza do banner de feedback do [com.barberflow.app.HealthPanel] ao iniciar ações assíncronas.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp")
class HealthPanelFeedback05100Test : ShellHarness() {
    override val semAnimacao = true

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun <T> awaitDb(read: suspend () -> T, ok: (T) -> Boolean): T {
        var value = runBlocking { read() }
        var tries = 0
        while (!ok(value) && tries++ < 40) {
            Thread.sleep(25)
            settle()
            value = runBlocking { read() }
        }
        return value
    }

    private fun hasAnyHealthErrorTag(activity: ShellTestActivity): Boolean =
        roots(activity).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG
        }

    private fun hasErrorFeedbackBanner(activity: ShellTestActivity, message: String): Boolean =
        roots(activity).asReversed().flatMap { it.walk().toList() }.any { node ->
            node.config.getOrNull(SemanticsProperties.TestTag) == HEALTH_FEEDBACK_ERROR_TAG &&
                node.walk().any { child ->
                    child.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive &&
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == message }
                }
        }

    private fun waitForHealthPanelLoaded(activity: ShellTestActivity) {
        fun hasLoadingBar(): Boolean =
            roots(activity).asReversed().flatMap { it.walk().toList() }
                .any { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }
        var tries = 0
        while ((hasLoadingBar() || texts(activity).none { it.contains("Banco v") }) && tries++ < 200) {
            Thread.sleep(25)
            settle()
        }
        assertFalse(
            "esperava o fim da recarga do HealthPanel (LinearProgressIndicator ainda visível)",
            hasLoadingBar(),
        )
        assertTrue(
            "esperava diagnóstico carregado (Banco v); textos: ${texts(activity)}",
            texts(activity).any { it.contains("Banco v") },
        )
        settle()
    }

    private fun openSupportHealthPanel(): ShellTestActivity {
        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.FUNCIONAMENTO)))
        activity.shows("Ferramentas de suporte")
        activity.click("Ferramentas de suporte")
        activity.shows("Saúde do sistema", "Banco v", "Estado atualizado localmente.")
        return activity
    }

    private fun triggerOldBatteryError(activity: ShellTestActivity) {
        activity.click("Conferir configurações de bateria")
        activity.shows(BATTERY_ERROR_MESSAGE)
        assertTrue(
            "erro antigo deve estar visível no contêiner de erro do HealthPanel",
            hasErrorFeedbackBanner(activity, BATTERY_ERROR_MESSAGE),
        )
    }

    @Test(timeout = 30_000)
    fun `old error feedback is cleared when starting Ja conferi and does not reappear after rotation`() {
        val previousLauncher = settingsActivityLauncher
        settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
        try {
            runBlocking {
                db.dao().enqueue(
                    OutboxEntity(
                        id = "out-health-05100-1",
                        conversationId = "chat-05100-1",
                        body = "Horário confirmado para quinta.",
                        deduplicationKey = "dedup-05100-1",
                        state = "UNCERTAIN",
                    ),
                )
            }

            val activity = openSupportHealthPanel()
            triggerOldBatteryError(activity)

            val ackButtons = roots(activity).asReversed().flatMap { it.walk().toList() }.filter { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Já conferi" }
                    }
            }
            assertEquals("esperava o botão Já conferi em Funcionamento e em Saúde do sistema", 2, ackButtons.size)
            val healthAckNode = ackButtons.last()

            val rotated: ShellTestActivity
            val hold = CountDownLatch(1)
            val holding = CountDownLatch(1)
            val blocker = thread { db.runInTransaction { holding.countDown(); hold.segura() } }
            try {
                assertTrue(holding.await(10, TimeUnit.SECONDS))
                check(healthAckNode.config[SemanticsActions.OnClick].action!!.invoke()) {
                    "botão 'Já conferi' do HealthPanel recusou o toque"
                }
                settle()
                assertFalse(
                    "erro antigo deve ser limpo ao iniciar Já conferi",
                    texts(activity).any { it == BATTERY_ERROR_MESSAGE },
                )
                assertFalse(
                    "contêiner de erro antigo deve sumir ao iniciar Já conferi",
                    hasAnyHealthErrorTag(activity),
                )
                Thread.sleep(100)
                rotated = recreateActivity()
            } finally {
                hold.countDown()
                blocker.join(10_000)
            }

            assertEquals(
                "resposta incerta precisa ficar marcada como conferida apesar do giro",
                "FAILED",
                awaitDb({ db.dao().outboxMessage("out-health-05100-1")?.state }, { it == "FAILED" }),
            )
            rotated.shows(ACK_SUCCESS_MESSAGE)
            waitForHealthPanelLoaded(rotated)
            rotated.shows(ACK_SUCCESS_MESSAGE)
            rotated.doesNotShow(BATTERY_ERROR_MESSAGE)
            assertFalse(
                "erro antigo não pode reaparecer contradizendo o sucesso após rotação",
                hasAnyHealthErrorTag(rotated),
            )
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }

    @Test(timeout = 30_000)
    fun `old error feedback is cleared when selecting destination to save diagnostic and does not reappear after rotation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousLauncher = settingsActivityLauncher
        settingsActivityLauncher = { _, _ -> throw SecurityException("bloqueado pela ROM") }
        try {
            val activity = openSupportHealthPanel()
            triggerOldBatteryError(activity)

            val uri = Uri.parse("content://teste/diagnostico-05100.json")
            val opened = CountDownLatch(1)
            val release = CountDownLatch(1)
            val capturedOutput = ByteArrayOutputStream()
            shadowOf(context.contentResolver).registerOutputStreamSupplier(
                uri,
                Supplier<OutputStream> {
                    opened.countDown()
                    release.segura()
                    capturedOutput
                },
            )

            activity.click(SAVE_DIAGNOSTIC_LABEL)
            val pickerRequest = shadowOf(activity).nextStartedActivityForResult
            assertNotNull("esperava abertura do seletor de destino para o diagnóstico", pickerRequest)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, pickerRequest.intent.action)

            val rotated: ShellTestActivity
            try {
                shadowOf(activity).receiveResult(
                    pickerRequest.intent,
                    Activity.RESULT_OK,
                    Intent().setData(uri),
                )
                settle()
                assertTrue("esperava início da gravação do diagnóstico no destino", opened.await(10, TimeUnit.SECONDS))
                settle()
                assertFalse(
                    "erro antigo deve ser limpo ao selecionar destino de Salvar diagnóstico sem dados pessoais",
                    texts(activity).any { it == BATTERY_ERROR_MESSAGE },
                )
                assertFalse(
                    "contêiner de erro antigo deve sumir ao selecionar destino de Salvar diagnóstico",
                    hasAnyHealthErrorTag(activity),
                )
                rotated = recreateActivity()
            } finally {
                release.countDown()
            }

            rotated.shows(SAVE_SUCCESS_MESSAGE)
            waitForHealthPanelLoaded(rotated)
            rotated.shows(SAVE_SUCCESS_MESSAGE)
            rotated.doesNotShow(BATTERY_ERROR_MESSAGE)
            assertFalse(
                "erro antigo não pode reaparecer contradizendo o sucesso do salvamento após rotação",
                hasAnyHealthErrorTag(rotated),
            )
            val writtenJson = capturedOutput.toString(Charsets.UTF_8.name())
            assertTrue(
                "esperava diagnóstico JSON gravado no destino; conteúdo: $writtenJson",
                writtenJson.contains("schemaVersion"),
            )
        } finally {
            settingsActivityLauncher = previousLauncher
        }
    }
}
