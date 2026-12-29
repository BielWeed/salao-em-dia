package com.barberflow.app.ui

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Looper
import android.provider.Settings
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.TestKeys
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.AuditEventEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ReminderEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.instalacao.WHATSAPP_BUSINESS_PACKAGE
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.shell.AppNavigationState
import com.barberflow.app.ui.shell.Destination
import com.barberflow.app.ui.shell.InstallItem
import com.barberflow.licensing.DeviceCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Testes de regressão em Robolectric/Compose para:
 * - O1: passo a passo inicial grava conclusão ao sair pela barra inferior ou ao completar os 5 passos,
 *   sem concluir ao tocar num botão de passo, mantendo o acesso por Instalação › Ajuda.
 * - O2: resultado de "Criar lembrete" aparece dentro do cartão "Novo lembrete", logo abaixo do botão,
 *   visível mesmo com a lista de lembretes rolada, mantendo o aviso do topo para as demais ações.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp")
class OnboardingAndHistoryDefectsTest : ShellHarness() {
    override val semAnimacao = true


    private class QueryGate(
        val match: (String) -> Boolean,
        val beforeHold: (() -> Unit)? = null,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class GatedDbSession(context: Context) {
        private val activeGate = AtomicReference<QueryGate?>()
        private val allReleases = ConcurrentLinkedQueue<CountDownLatch>()
        val db: AppDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCallback(
                RoomDatabase.QueryCallback { sql, _ ->
                    if (Looper.myLooper() == Looper.getMainLooper()) return@QueryCallback
                    val normalized = sql.trimStart()
                    val gate = activeGate.get() ?: return@QueryCallback
                    if (gate.match(normalized) && activeGate.compareAndSet(gate, null)) {
                        gate.beforeHold?.invoke()
                        gate.entered.countDown()
                        gate.release.segura()
                    }
                },
                Executor { it.run() },
            )
            .build()
            .also { it.openHelper.writableDatabase }

        fun armSelect(table: String, beforeHold: (() -> Unit)? = null): QueryGate =
            QueryGate(
                match = { sql ->
                    sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("FROM $table WHERE id", ignoreCase = true)
                },
                beforeHold = beforeHold,
            ).also {
                allReleases.add(it.release)
                activeGate.set(it)
            }

        fun release(gate: QueryGate) {
            activeGate.compareAndSet(gate, null)
            gate.release.countDown()
        }

        fun releaseAll() {
            activeGate.getAndSet(null)?.release?.countDown()
            allReleases.forEach { it.countDown() }
            allReleases.clear()
        }
    }

    private fun closeLocalDb(session: GatedDbSession) {
        session.releaseAll()
        controller?.let { runCatching { it.pause().stop().destroy() } }
        shadowOf(Looper.getMainLooper()).idle()
        controller = null
        ShellTestActivity.database = db
        session.db.close()
    }

    private fun ShellTestActivity.showsContentDescription(description: String) {
        fun descriptions() = roots(this).flatMap { it.walk().toList() }
            .flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
        var on = descriptions()
        var tries = 0
        while (description !in on && tries++ < 200) {
            Thread.sleep(25)
            settle()
            on = descriptions()
        }
        assertTrue("esperava descrição '$description' na tela; tem: $on", description in on)
    }

    private fun onboardingCompleted(): Boolean =
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("onboarding", Context.MODE_PRIVATE)
            .getBoolean("completed", false)

    private fun recreateActivity(): ShellTestActivity {
        ShellTestActivity.initial = null
        val active = requireNotNull(controller)
        active.recreate()
        settle()
        return active.get()
    }

    private fun awaitCondition(message: String, condition: () -> Boolean) {
        var tries = 0
        while (!condition() && tries++ < 160) {
            Thread.sleep(25)
            settle()
        }
        assertTrue(message, condition())
    }

    private fun installFakeWhatsAppBusiness(context: Context) {
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = WHATSAPP_BUSINESS_PACKAGE
            }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    private fun ShellTestActivity.findVerticalScrollable(): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config.contains(SemanticsActions.ScrollBy)
        } ?: error("nenhum contêiner rolável vertical na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.scrollVerticallyBy(deltaY: Float) {
        val node = findVerticalScrollable()
        val ok = node.config[SemanticsActions.ScrollBy].action!!.invoke(0f, deltaY)
        check(ok) { "rolagem vertical recusada ($deltaY)" }
        repeat(4) { settle() }
    }

    private fun ShellTestActivity.findNodeWithText(expected: String): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == expected }
        } ?: error("nenhum nó com texto '$expected' na tela; textos: ${texts(this)}")

    private fun ShellTestActivity.findButton(label: String): SemanticsNode =
        roots(this).first().walk().firstOrNull { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.walk().any { child -> child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
        } ?: error("nenhum botão '$label' na tela; textos: ${texts(this)}")

    @Test(timeout = 30_000)
    fun `O1 bottom bar tab completes onboarding across reopen while step button keeps guide until done`() {
        finishOnboarding(false)
        val first = launch(null)
        first.shows("Vamos preparar seu salão", "Cadastrar serviço", *barLabels.toTypedArray())

        // 1) Tocar num botão de passo ("Cadastrar serviço") leva ao destino, mas NÃO conclui o passo a passo.
        first.click("Cadastrar serviço")
        first.shows("Serviços")
        first.showsContentDescription("Adicionar serviço")
        first.doesNotShow("Vamos preparar seu salão")
        assertFalse("tocar num botão de passo não pode gravar completed = true", onboardingCompleted())

        // Rotação mantém a tela do passo sem concluir o guia; reabertura fria volta ao passo a passo.
        val rotatedInStep = recreateActivity()
        rotatedInStep.shows("Serviços")
        rotatedInStep.showsContentDescription("Adicionar serviço")
        rotatedInStep.doesNotShow("Vamos preparar seu salão")
        assertFalse("rotação após botão de passo não pode concluir o guia", onboardingCompleted())

        val reopenedAfterStep = relaunch(null)
        reopenedAfterStep.shows("Vamos preparar seu salão", "Cadastrar serviço", *barLabels.toTypedArray())

        // 2) Sair do passo a passo tocando numa aba da barra inferior grava completed = true.
        reopenedAfterStep.click("Agenda")
        reopenedAfterStep.shows("Novo agendamento")
        reopenedAfterStep.doesNotShow("Vamos preparar seu salão")
        assertTrue("sair do passo a passo pela barra inferior precisa gravar completed = true", onboardingCompleted())

        val rotatedAfterTab = recreateActivity()
        rotatedAfterTab.shows("Novo agendamento")
        rotatedAfterTab.doesNotShow("Vamos preparar seu salão")

        // Reabertura fria abre direto na agenda (Hoje), sem voltar para o passo a passo.
        val coldReopen = relaunch(null)
        coldReopen.shows("PREVISTO NO DIA", *barLabels.toTypedArray())
        coldReopen.doesNotShow("Vamos preparar seu salão")

        // O passo a passo continua acessível em Instalação › Ajuda.
        coldReopen.click("Instalação")
        coldReopen.shows("Ajuda")
        coldReopen.click("Ajuda")
        coldReopen.shows("Vamos preparar seu salão", "5 passos. Leva uns 10 minutos.")
    }

    @Test(timeout = 30_000)
    fun `O1 completing all five onboarding steps marks completed and skips guide on reopen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        var keysDir: File? = null
        try {
            // Passos 1, 2 e 4 prontos; faltam o passo 3 (primeiro cliente) e ligar o robô (passo 5).
            runBlocking {
                db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            }
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
            keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
            val keys = TestKeys(keysDir)
            val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
            val activationController = ActivationRuntime.newController(context, keys.verifier)
            runBlocking {
                activationController.initialize()
                assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
            }
            ActivationRuntime.setForTest(activationController)

            Settings.Secure.putString(
                context.contentResolver,
                "enabled_notification_listeners",
                "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
            )
            installFakeWhatsAppBusiness(context)
            settings.operationalEnabled = true
            settings.setListenerConnected(true)
            settings.paused = true

            finishOnboarding(false)
            val first = launch(null)
            first.shows("Vamos preparar seu salão", "3 de 5 prontos", "Cadastrar cliente")
            assertFalse("com 3 de 5 prontos ainda não concluiu", onboardingCompleted())

            // Sai pelo botão de passo ("Cadastrar cliente") — não conclui sozinho.
            first.click("Cadastrar cliente")
            first.shows("Nenhum cliente ainda")
            first.doesNotShow("Vamos preparar seu salão")
            assertFalse("botão de passo não conclui o guia", onboardingCompleted())

            // Cadastra o primeiro cliente (4 de 5 prontos, robô ainda pausado): não pode concluir antes do 5º passo.
            runBlocking {
                db.dao().saveClient(ClientEntity("c1", "Maria", "34991234567"))
            }
            first.showsUnmerged("Maria")
            repeat(3) { settle() }
            assertFalse("com o robô ainda pausado (4 de 5), não pode gravar completed = true", onboardingCompleted())

            // Liga o robô: todos os 5 passos ficam prontos e completed = true é gravado sem clicar em "Ir para a agenda".
            settings.paused = false
            awaitCondition("completar os 5 passos precisa gravar completed = true") { onboardingCompleted() }

            // Reabertura fria pula o passo a passo e abre direto em Hoje.
            val reopened = relaunch(null)
            reopened.shows("PREVISTO NO DIA", *barLabels.toTypedArray())
            reopened.doesNotShow("Vamos preparar seu salão", "Tudo pronto!")

            // O passo a passo continua acessível em Instalação › Ajuda mostrando tudo pronto.
            reopened.click("Instalação")
            reopened.shows("Ajuda")
            reopened.click("Ajuda")
            reopened.shows("Tudo pronto!", "5 de 5 prontos")
        } finally {
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `O2 create reminder error and success appear inside Novo lembrete card while top feedback serves other actions`() {
        val now = System.currentTimeMillis()
        val soonStart = now + 30 * 60_000L
        val baseStart = now + 2L * 86_400_000L
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
            db.dao().saveClient(ClientEntity("c-list", "Cliente Lista", "34990000001"))
            db.dao().saveClient(ClientEntity("c-soon", "Lucas Alvo", "34990000002"))
            db.dao().insertAppointment(
                AppointmentEntity("a-soon", "c-soon", "p1", "s1", soonStart, soonStart + 1_800_000L, "CONFIRMED"),
            )
            db.dao().insertAppointment(
                AppointmentEntity("a-base", "c-list", "p1", "s1", baseStart, baseStart + 1_800_000L, "CONFIRMED"),
            )
            for (index in 1..8) {
                db.dao().insertReminder(
                    ReminderEntity(
                        id = "r-$index",
                        appointmentId = "a-base",
                        dueAtEpochMs = baseStart - index * 60_000L,
                        status = "PENDING",
                        requestKey = "req-existing-$index",
                    ),
                )
            }
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes e histórico", "Lembretes de hoje e próximos", "Novo lembrete", "Criar lembrete")

        // Rola até o cartão "Novo lembrete", deixando o topo da coluna completamente fora da vista.
        val novoTopBeforeScroll = activity.findNodeWithText("Novo lembrete").positionInRoot.y
        val scrollDelta = (novoTopBeforeScroll - 80f).coerceAtLeast(500f)
        activity.scrollVerticallyBy(scrollDelta)

        val scrollOffset = activity.findVerticalScrollable().config[SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue("a lista precisa estar rolada até Novo lembrete; scroll=$scrollOffset", scrollOffset > 0f)
        val topHeadingNode = activity.findNodeWithText("Lembretes e histórico")
        assertTrue(
            "o topo da tela precisa estar fora da vista após rolar até Novo lembrete; pos=${topHeadingNode.positionInRoot}, bounds=${topHeadingNode.boundsInRoot}",
            topHeadingNode.positionInRoot.y < 0f && (topHeadingNode.boundsInRoot.height <= 0f || topHeadingNode.boundsInRoot.bottom <= 0f),
        )

        // Escolhe o horário daqui a 30 min com a antecedência padrão (1 hora antes -> vencimento no passado).
        activity.click("Escolher horário")
        activity.shows("Lucas Alvo")
        activity.click("Lucas Alvo")
        activity.shows("Horário escolhido")

        val pastError = "Não deu para criar o lembrete. O horário do lembrete precisa estar no futuro."
        activity.click("Criar lembrete")
        activity.shows(pastError)

        val rootBounds = roots(activity).first().boundsInRoot
        val density = activity.resources.displayMetrics.density
        val createButtonBoundsOnError = activity.findButton("Criar lembrete").boundsInRoot
        val errorNode = activity.findNodeWithText(pastError)
        val errorBounds = errorNode.boundsInRoot
        assertEquals(
            "o erro de criar lembrete não pode aparecer duplicado no topo",
            1,
            texts(activity).count { it == pastError },
        )
        assertEquals(
            "o erro precisa anunciar com liveRegion Assertive",
            LiveRegionMode.Assertive,
            errorNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        assertTrue(
            "o erro precisa ficar logo abaixo do botão Criar lembrete; error=$errorBounds, button=$createButtonBoundsOnError",
            errorBounds.top >= createButtonBoundsOnError.bottom - 1f &&
                errorBounds.top - createButtonBoundsOnError.bottom <= 48f * density,
        )
        assertTrue(
            "o erro precisa ficar visível dentro da tela rolada ($rootBounds); error=$errorBounds",
            errorBounds.height > 0f && errorBounds.top >= 0f && errorBounds.bottom <= rootBounds.bottom,
        )

        // Muda para 15 min antes (vencimento no futuro) e cria com sucesso dentro do mesmo cartão.
        activity.click("15 min antes")
        activity.doesNotShow(pastError)

        val createdSuccess = "Lembrete criado. Ele aparece nesta tela."
        activity.click("Criar lembrete")
        activity.shows(createdSuccess)

        val successNode = activity.findNodeWithText(createdSuccess)
        assertEquals(
            "o sucesso de criar lembrete não pode aparecer duplicado no topo",
            1,
            texts(activity).count { it == createdSuccess },
        )
        assertEquals(
            "o sucesso precisa anunciar com liveRegion Polite",
            LiveRegionMode.Polite,
            successNode.config.getOrNull(SemanticsProperties.LiveRegion),
        )
        // Sem conferência de posição no sucesso: o lembrete novo entra na lista acima e empurra o cartão; o
        // barbeiro vê o próprio lembrete na lista. A posição que importa (o ERRO junto do botão) está provada acima.

        // Volta ao topo e confirma que outras ações (ex.: "Feito") continuam usando o aviso do topo.
        activity.scrollVerticallyBy(-100_000f)
        activity.click("Feito")
        val doneMessage = "Lembrete marcado como feito."
        activity.shows(doneMessage)

        val topFeedbackBounds = activity.findNodeWithText(doneMessage).boundsInRoot
        val remindersHeadingBounds = activity.findNodeWithText("Lembretes de hoje e próximos").boundsInRoot
        assertTrue(
            "o aviso de marcar como feito precisa continuar no topo acima dos lembretes; feedback=$topFeedbackBounds, heading=$remindersHeadingBounds",
            topFeedbackBounds.bottom <= remindersHeadingBounds.top + 1f,
        )
    }

    @Test(timeout = 30_000)
    fun `history truncation notice states 100 most recent records without claiming backup exports history`() {
        val baseTime = System.currentTimeMillis() - 10_000_000L
        runBlocking {
            db.withTransaction {
                for (index in 1..101) {
                    db.dao().insertAuditEvent(
                        AuditEventEntity(
                            id = "audit-$index",
                            kind = "BOOKED",
                            appointmentId = null,
                            occurredAt = baseTime + index * 1_000L,
                        ),
                    )
                }
            }
        }

        val activity = launch(AppNavigationState().navigate(Destination.InstalacaoItem(InstallItem.HISTORICO)))
        activity.shows("Lembretes e histórico", "Histórico", "100 registros · toque para ver")
        activity.click("Histórico")
        activity.shows("Mostrando os 100 registros mais recentes.")

        val allTexts = texts(activity)
        assertTrue(
            "esperava o aviso exato de 100 registros sem mandar exportar cópia; textos: $allTexts",
            allTexts.any { it == "Mostrando os 100 registros mais recentes." },
        )
        assertFalse(
            "o aviso do histórico não pode mandar exportar cópia; textos: $allTexts",
            allTexts.any { it.contains("100 registros mais recentes") && it.contains("exporte", ignoreCase = true) },
        )
    }

    private fun seedAlmostReadyOnboarding(context: Context): File {
        runBlocking {
            db.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
            db.dao().saveProfessional(ProfessionalEntity("p1", "Renato"))
            db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            db.dao().saveWorkingHours(WorkingHoursEntity("w1", "p1", 1, 9 * 60, 18 * 60))
            db.dao().saveClient(ClientEntity("c1", "Bruno", "34998765432"))
        }
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        val keysDir = File(context.cacheDir, "test-keys-${System.nanoTime()}").apply { mkdirs() }
        val keys = TestKeys(keysDir)
        val deviceId = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        val activationController = ActivationRuntime.newController(context, keys.verifier)
        runBlocking {
            activationController.initialize()
            assertEquals(ActivationResult.ACTIVATED, activationController.activate(keys.issuer().issue(deviceId)))
        }
        ActivationRuntime.setForTest(activationController)
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
        installFakeWhatsAppBusiness(context)
        MessagingSettings(context).apply {
            operationalEnabled = true
            paused = false
            setListenerConnected(false)
        }
        return keysDir
    }

    @Test(timeout = 30_000)
    fun `onboarding panel polls while resumed and completes step 5 once when listener connects later without leaving screen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val onboardingPrefs = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
        var keysDir: File? = null
        var completedWrites = 0
        val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "completed") completedWrites += 1
        }
        try {
            keysDir = seedAlmostReadyOnboarding(context)
            finishOnboarding(false)
            onboardingPrefs.registerOnSharedPreferenceChangeListener(prefsListener)

            val activity = launch(null)
            activity.shows("Vamos preparar seu salão", "4 de 5 prontos", "Ligar o robô")
            assertFalse(onboardingCompleted())

            // Releituras periódicas enquanto desconectado não podem piscar "carregando" (0 de 5 prontos).
            repeat(7) {
                Thread.sleep(25)
                settle()
                activity.doesNotShow("0 de 5 prontos")
            }
            activity.shows("4 de 5 prontos")
            assertFalse(onboardingCompleted())

            // Serviço conecta depois sem sair da tela nem pausar/retomar a Activity.
            settings.setListenerConnected(true)
            // A tela relê a cada 1,5 s de relógio real, mais do que `shows` espera: primeiro a conclusão, depois o texto.
            awaitCondition("passo 5 concluindo precisa gravar completed = true") { onboardingCompleted() }
            activity.shows("Tudo pronto!", "5 de 5 prontos")

            // Continua na tela por mais alguns ciclos: não grava uma segunda conclusão nem pisca carregando.
            repeat(12) {
                Thread.sleep(25)
                settle()
                activity.doesNotShow("0 de 5 prontos")
            }
            activity.shows("Tudo pronto!", "5 de 5 prontos")
            assertEquals("conclusão deve ser gravada uma única vez", 1, completedWrites)
        } finally {
            onboardingPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `operational app auto completion polls while resumed and completes once when listener connects later without leaving screen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        val onboardingPrefs = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
        var keysDir: File? = null
        var completedWrites = 0
        val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "completed") completedWrites += 1
        }
        try {
            keysDir = seedAlmostReadyOnboarding(context)
            finishOnboarding(false)
            onboardingPrefs.registerOnSharedPreferenceChangeListener(prefsListener)

            val activity = launch(null)
            activity.shows("Vamos preparar seu salão", "4 de 5 prontos", "Ligar o robô")
            activity.click("Ligar o robô")
            activity.showsUnmerged("Bruno")
            activity.doesNotShow("Vamos preparar seu salão")
            assertFalse("abrir o passo não conclui o guia", onboardingCompleted())

            // Serviço conecta depois sem sair da tela e sem alterar messaging_safety.
            settings.setListenerConnected(true)
            awaitCondition("conclusão automática precisa detectar o serviço conectando depois") { onboardingCompleted() }

            repeat(12) {
                Thread.sleep(25)
                settle()
            }
            assertEquals("conclusão automática deve gravar completed uma única vez", 1, completedWrites)

            val reopened = relaunch(null)
            reopened.shows("PREVISTO NO DIA", *barLabels.toTypedArray())
            reopened.doesNotShow("Vamos preparar seu salão", "Tudo pronto!")
        } finally {
            onboardingPrefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `onboarding stays pending without professional service link even when catalog client activation and robot are ready`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settings = MessagingSettings(context)
        var keysDir: File? = null
        try {
            keysDir = seedAlmostReadyOnboarding(context)
            runBlocking {
                db.dao().deleteServicesForProfessional("p1")
            }
            settings.setListenerConnected(true)
            finishOnboarding(false)

            val activity = launch(null)
            activity.shows(
                "Vamos preparar seu salão",
                "4 de 5 prontos",
                "Vincule um serviço ativo a quem atende e tem horário.",
            )
            activity.doesNotShow("Tudo pronto!")
            repeat(3) { settle() }
            assertFalse("sem vínculo ativo não pode gravar completed = true", onboardingCompleted())

            runBlocking {
                db.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
            }
            awaitCondition("após vincular o serviço ativo, os 5 passos ficam prontos e gravam completed = true") {
                onboardingCompleted()
            }
            activity.shows("Tudo pronto!", "5 de 5 prontos")
        } finally {
            ActivationRuntime.resetForTest()
            settings.setListenerConnected(false)
            keysDir?.deleteRecursively()
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while creating or finishing a reminder finishes saving in database`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedDbSession(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
            runBlocking {
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                // Salão: profissional só atende o serviço vinculado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveClient(ClientEntity("c-rot", "Breno Luz", "34991112233"))
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a-rot", "c-rot", "p1", "s1", futureStart, futureStart + 1_800_000L,
                        "CONFIRMED",
                    ),
                )
            }

            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.HISTORICO))
            val activity = launch(dest)
            activity.shows("Lembretes e histórico", "Escolher horário", "Criar lembrete")
            activity.click("Escolher horário")
            activity.shows("Breno Luz")
            activity.click("Breno Luz")
            activity.shows("Horário escolhido")

            // 1) Criar lembrete: girar durante a gravação conclui o insert no banco
            // e mostra o lembrete na tela recriada.
            val rotatedAfterCreate: ShellTestActivity
            val createGate = session.armSelect("appointments")
            try {
                activity.click("Criar lembrete")
                assertTrue(
                    "esperava a criação do lembrete consultar o agendamento",
                    createGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterCreate = recreateActivity()
            } finally {
                session.release(createGate)
            }

            awaitCondition("a criação do lembrete tem de sobreviver ao giro") {
                runBlocking { dbLocal.dao().reminders().first() }
                    .any { it.appointmentId == "a-rot" && it.status == "PENDING" }
            }
            rotatedAfterCreate.shows("Breno Luz", "Feito")

            // 2) Marcar como feito: girar durante a gravação conclui o update no banco.
            val createdId = runBlocking { dbLocal.dao().reminders().first().single().id }
            val rotatedAfterDone: ShellTestActivity
            val doneGate = session.armSelect("reminders")
            try {
                rotatedAfterCreate.click("Feito")
                assertTrue(
                    "esperava a conclusão do lembrete consultar o lembrete",
                    doneGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterDone = recreateActivity()
            } finally {
                session.release(doneGate)
            }

            awaitCondition("marcar lembrete como feito tem de sobreviver ao giro") {
                runBlocking { dbLocal.dao().reminder(createdId)?.status } == "DONE"
            }
            rotatedAfterDone.shows("Breno Luz", "Feito")
            awaitCondition("botão Cancelar do lembrete concluído precisa sumir na tela recriada") {
                texts(rotatedAfterDone).none { it == "Cancelar" }
            }
        } finally {
            closeLocalDb(session)
        }
    }

    @Test(timeout = 30_000)
    fun `leaving reminders screen while creating or cancelling a reminder finishes saving in database`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedDbSession(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
            runBlocking {
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                // Salão: profissional só atende o serviço vinculado.
                dbLocal.dao().saveProfessionalService(ProfessionalServiceEntity("p1", "s1"))
                dbLocal.dao().saveClient(ClientEntity("c-exit", "Caio Prado", "34994445566"))
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a-exit", "c-exit", "p1", "s1", futureStart, futureStart + 1_800_000L,
                        "CONFIRMED",
                    ),
                )
                dbLocal.dao().insertReminder(
                    ReminderEntity(
                        id = "r-exit",
                        appointmentId = "a-exit",
                        dueAtEpochMs = futureStart - 30 * 60_000L,
                        status = "PENDING",
                        requestKey = "req-exit-1",
                    ),
                )
            }

            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.HISTORICO))
            val activity = launch(dest)
            activity.shows("Lembretes e histórico", "Caio Prado", "Cancelar")

            // 1) Cancelar lembrete e sair imediatamente para Instalação:
            // a gravação termina no banco.
            activity.click("Cancelar")
            activity.shows("Cancelar este lembrete?", "Cancelar lembrete")
            val cancelGate = session.armSelect("reminders")
            try {
                activity.click("Cancelar lembrete")
                assertTrue(
                    "esperava o cancelamento consultar o lembrete",
                    cancelGate.entered.await(10, TimeUnit.SECONDS),
                )
                activity.onBackPressedDispatcher.onBackPressed()
                settle()
                activity.shows("Lembretes e histórico")
                activity.doesNotShow("Para o robô funcionar")
            } finally {
                session.release(cancelGate)
            }

            awaitCondition(
                "cancelar lembrete durante tentativa de voltar não pode abortar a gravação",
            ) {
                runBlocking { dbLocal.dao().reminder("r-exit")?.status } == "CANCELLED"
            }
            activity.shows("Lembrete cancelado.")
            settle()
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Para o robô funcionar", "Histórico e lembretes")

            // 2) Criar novo lembrete com gravação em curso: Voltar fica bloqueado
            // até concluir e grava no banco.
            activity.click("Histórico e lembretes")
            activity.shows("Escolher horário", "Criar lembrete")
            activity.click("Escolher horário")
            activity.shows("Caio Prado")
            activity.click("Caio Prado")
            activity.shows("Horário escolhido")

            val createGate = session.armSelect("appointments")
            try {
                activity.click("Criar lembrete")
                assertTrue(
                    "esperava a criação do lembrete consultar o agendamento",
                    createGate.entered.await(10, TimeUnit.SECONDS),
                )
                activity.onBackPressedDispatcher.onBackPressed()
                settle()
                activity.shows("Lembretes e histórico")
                activity.doesNotShow("Para o robô funcionar")
            } finally {
                session.release(createGate)
            }

            awaitCondition(
                "criar lembrete durante tentativa de voltar não pode abortar a gravação",
            ) {
                runBlocking { dbLocal.dao().reminders().first() }
                    .any { it.appointmentId == "a-exit" && it.status == "PENDING" }
            }
            activity.shows("Lembrete criado. Ele aparece nesta tela.")
            settle()
            activity.onBackPressedDispatcher.onBackPressed()
            settle()
            activity.shows("Para o robô funcionar", "Histórico e lembretes")
        } finally {
            closeLocalDb(session)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while creating or finishing a reminder keeps success notice on recreated screen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedDbSession(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
            runBlocking {
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                dbLocal.dao().saveClient(ClientEntity("c-rot-ok", "Heitor Braga", "34995556677"))
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a-rot-ok", "c-rot-ok", "p1", "s1", futureStart, futureStart + 1_800_000L,
                        "CONFIRMED",
                    ),
                )
            }

            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.HISTORICO))
            val activity = launch(dest)
            activity.shows("Lembretes e histórico", "Escolher horário", "Criar lembrete")
            activity.click("Escolher horário")
            activity.shows("Heitor Braga")
            activity.click("Heitor Braga")
            activity.shows("Horário escolhido")

            // 1) Criar lembrete: o aviso de sucesso aparece na tela recriada
            // após girar durante a gravação.
            val rotatedAfterCreate: ShellTestActivity
            val createGate = session.armSelect("appointments")
            try {
                activity.click("Criar lembrete")
                assertTrue(
                    "esperava a criação do lembrete consultar o agendamento",
                    createGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterCreate = recreateActivity()
            } finally {
                session.release(createGate)
            }

            awaitCondition("o lembrete precisa estar gravado após o giro") {
                runBlocking { dbLocal.dao().reminders().first() }
                    .any { it.appointmentId == "a-rot-ok" && it.status == "PENDING" }
            }
            rotatedAfterCreate.shows(
                "Lembrete criado. Ele aparece nesta tela.",
                "Heitor Braga",
                "Feito",
            )

            // 2) Marcar como feito: o aviso de sucesso também aparece na tela recriada após o giro.
            val createdId = runBlocking { dbLocal.dao().reminders().first().single().id }
            val rotatedAfterDone: ShellTestActivity
            val doneGate = session.armSelect("reminders")
            try {
                rotatedAfterCreate.click("Feito")
                assertTrue(
                    "esperava a conclusão do lembrete consultar o lembrete",
                    doneGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterDone = recreateActivity()
            } finally {
                session.release(doneGate)
            }

            awaitCondition("o lembrete precisa ficar marcado como feito") {
                runBlocking { dbLocal.dao().reminder(createdId)?.status } == "DONE"
            }
            rotatedAfterDone.shows("Lembrete marcado como feito.")
        } finally {
            closeLocalDb(session)
        }
    }

    @Test(timeout = 30_000)
    fun `rotating while reminder action fails keeps error notice on recreated screen`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val session = GatedDbSession(context)
        val dbLocal = session.db
        ShellTestActivity.database = dbLocal
        try {
            val futureStart = System.currentTimeMillis() + 2L * 86_400_000L
            runBlocking {
                dbLocal.dao().saveService(ServiceEntity("s1", "Corte", 30, 3_500L))
                dbLocal.dao().saveProfessional(ProfessionalEntity("p1", "Rafael"))
                dbLocal.dao().saveClient(ClientEntity("c-rot-err", "Otávio Melo", "34996667788"))
                dbLocal.dao().insertAppointment(
                    AppointmentEntity(
                        "a-rot-err", "c-rot-err", "p1", "s1", futureStart, futureStart + 1_800_000L,
                        "CONFIRMED",
                    ),
                )
                dbLocal.dao().insertReminder(
                    ReminderEntity(
                        id = "r-rot-changed",
                        appointmentId = "a-rot-err",
                        dueAtEpochMs = futureStart - 30 * 60_000L,
                        status = "PENDING",
                        requestKey = "req-rot-changed",
                    ),
                )
            }

            val dest = AppNavigationState()
                .navigate(Destination.InstalacaoItem(InstallItem.HISTORICO))
            val activity = launch(dest)
            activity.shows("Lembretes e histórico", "Otávio Melo", "Feito")

            // 1) Lembrete mudou de estado no banco enquanto a ação aguardava + tela girou:
            // aviso de erro sobrevive.
            val sqlDb = dbLocal.openHelper.writableDatabase
            val rotatedAfterChanged: ShellTestActivity
            val changedGate = session.armSelect("reminders") {
                sqlDb.execSQL(
                    "UPDATE reminders SET status = 'CANCELLED' WHERE id = 'r-rot-changed'",
                )
            }
            try {
                activity.click("Feito")
                assertTrue(
                    "esperava a ação consultar o lembrete",
                    changedGate.entered.await(10, TimeUnit.SECONDS),
                )
                rotatedAfterChanged = recreateActivity()
            } finally {
                session.release(changedGate)
            }

            rotatedAfterChanged.shows("Esse lembrete já mudou de estado.")

            // 2) Falha de escrita no SQLite ao marcar como feito durante o giro:
            // aviso de erro sobrevive.
            runBlocking {
                dbLocal.dao().insertReminder(
                    ReminderEntity(
                        id = "r-rot-sql",
                        appointmentId = "a-rot-err",
                        dueAtEpochMs = futureStart - 60 * 60_000L,
                        status = "PENDING",
                        requestKey = "req-rot-sql",
                    ),
                )
            }
            rotatedAfterChanged.shows("Otávio Melo", "Feito")

            val triggerSql = "CREATE TRIGGER fail_reminders_update BEFORE UPDATE ON reminders " +
                "BEGIN SELECT RAISE(ABORT, 'falha simulada'); END"
            sqlDb.execSQL(triggerSql)
            try {
                val rotatedAfterSqlErr: ShellTestActivity
                val sqlGate = session.armSelect("reminders")
                try {
                    rotatedAfterChanged.click("Feito")
                    assertTrue(
                        "esperava a ação consultar o lembrete",
                        sqlGate.entered.await(10, TimeUnit.SECONDS),
                    )
                    rotatedAfterSqlErr = recreateActivity()
                } finally {
                    session.release(sqlGate)
                }

                rotatedAfterSqlErr.shows("Não deu para concluir agora. Tente de novo em instantes.")
                assertEquals("PENDING", runBlocking { dbLocal.dao().reminder("r-rot-sql")?.status })
            } finally {
                sqlDb.execSQL("DROP TRIGGER IF EXISTS fail_reminders_update")
            }
        } finally {
            closeLocalDb(session)
        }
    }
}
