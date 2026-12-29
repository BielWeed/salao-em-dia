package com.barberflow.app.messaging

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import com.barberflow.app.activation.ActivationController
import com.barberflow.app.activation.ActivationResult
import com.barberflow.app.activation.ActivationRuntime
import com.barberflow.app.activation.ActivationStore
import com.barberflow.app.activation.MemoryActivationStore
import com.barberflow.app.activation.MemoryClockStore
import com.barberflow.app.activation.TestKeys
import com.barberflow.licensing.DeviceCode
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A chave geral do robô num lugar só: o que a Instalação faz hoje ao ligar e desligar, agora chamável também de Clientes.
 * Controller de ativação real (chave descartável do `KeepAlive`/`PaidRobotTest`), serviço em primeiro plano falso.
 * Os resultados e os textos são os de hoje da Instalação.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RobotToggleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val alarmManager: AlarmManager get() = context.getSystemService(AlarmManager::class.java)
    private val settings get() = MessagingSettings(context)
    private val originalEnabled = KeepAlive.enabled
    private val originalStarter = KeepAlive.starter
    private val originalSdk = robotSdkIntProvider
    private val distribuicao: String = System.getProperty("salaoemdia.distribuicao")
        ?: error("o Gradle deve passar -Dsalaoemdia.distribuicao aos testes")

    private lateinit var keys: TestKeys
    private lateinit var device: UUID
    private lateinit var controller: ActivationController
    private val now = Instant.parse("2026-03-18T15:00:00Z")
    private val pedidosDeServico = mutableListOf<Intent>()

    @Before fun setUp() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, "0123456789abcdef")
        device = DeviceCode.deviceIdFor("0123456789abcdef", context.packageName)
        keys = TestKeys(temporary.newFolder("vault"))
        controller = ActivationController(MemoryActivationStore(), keys.verifier, { device }, MemoryClockStore()) { now }
        runBlocking { controller.initialize() }
        ActivationRuntime.setForTest(controller)
        context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("robot_watch", Context.MODE_PRIVATE).edit().clear().commit()
        KeepAlive.resetPendingForTest()
        // Serviço em primeiro plano falso: conta os pedidos. O `enabled` é o REAL (a flag da distribuição que o Gradle compilou).
        pedidosDeServico.clear()
        KeepAlive.starter = { _, intent -> pedidosDeServico += intent }
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun restore() {
        ActivationRuntime.resetForTest()
        KeepAlive.enabled = originalEnabled
        KeepAlive.starter = originalStarter
        robotSdkIntProvider = originalSdk
        MessagingSettings(context).setListenerConnected(false)
    }

    private fun ativar() {
        val emitido = keys.issuer(issuedAt = now).issuePaid(device, 1, null)
        assertEquals(ActivationResult.ACTIVATED, runBlocking { controller.activate(emitido.token) })
    }

    private fun liberarNotificacoes() {
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            "${context.packageName}/com.barberflow.app.messaging.WhatsAppNotificationService",
        )
    }

    private fun instalarWhatsAppBusiness() {
        val info = PackageInfo().apply {
            packageName = WHATSAPP_BUSINESS_PACKAGE
            applicationInfo = ApplicationInfo().apply { packageName = WHATSAPP_BUSINESS_PACKAGE }
        }
        shadowOf(context.packageManager).installPackage(info)
    }

    /** Tudo pronto para ligar: termo aceito, notificações, aparelho ativado, WhatsApp Business, serviço conectado, robô pausado. */
    private fun tudoPronto(servicoConectado: Boolean = true) {
        ativar()
        liberarNotificacoes()
        instalarWhatsAppBusiness()
        settings.operationalEnabled = true
        settings.setListenerConnected(servicoConectado)
        settings.paused = true
    }

    private fun ligar(): ResultadoRobo = runBlocking { ligarRobo(context) }

    private fun desligar(): ResultadoRobo = runBlocking { desligarRobo(context) }

    private fun alarmes() = shadowOf(alarmManager).scheduledAlarms

    @Test fun `turning off pauses by owner and clears alerts`() {
        tudoPronto()
        settings.paused = false
        RobotWatchState(context).disconnectedStrikes = 2
        assertTrue("o aviso entra antes", RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO))
        assertTrue(RobotAlerts(context).hasActiveAlert())

        val resultado = desligar()

        assertEquals(ResultadoRobo("Automação pausada.", aviso = false), resultado)
        assertTrue(settings.paused)
        assertEquals("pausar pelo dono zera as quedas contadas", 0, RobotWatchState(context).disconnectedStrikes)
        assertFalse("o aviso de parada perdeu o sentido", RobotAlerts(context).hasActiveAlert())
        assertTrue("desligar nunca pede o serviço em primeiro plano", pedidosDeServico.isEmpty())
        // Desligar não mexe no que o dono aceitou no passo a passo.
        assertTrue(settings.operationalEnabled)
        // Repetir é seguro: continua pausado, mesma resposta.
        assertEquals(resultado, desligar())
        assertTrue(settings.paused)
    }

    @Test fun `turning on without consent returns the setup reason and stays paused`() {
        tudoPronto()
        settings.operationalEnabled = false
        RobotWatchState(context).disconnectedStrikes = 2

        val resultado = ligar()

        assertEquals(ResultadoRobo("Termine o passo a passo “Ligar o robô”.", aviso = true), resultado)
        assertTrue("continua pausado", settings.paused)
        assertEquals("quem não ligou não apaga os avisos nem as quedas", 2, RobotWatchState(context).disconnectedStrikes)
        assertTrue("sem ligar, nada de vigia", alarmes().isEmpty())
        assertTrue("sem ligar, nada de serviço em primeiro plano", pedidosDeServico.isEmpty())
    }

    @Test fun `turning on without notification access asks to finish the guide too`() {
        tudoPronto()
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "")
        val resultado = ligar()
        assertEquals(ResultadoRobo("Termine o passo a passo “Ligar o robô”.", aviso = true), resultado)
        assertTrue(settings.paused)
        assertTrue(pedidosDeServico.isEmpty())
    }

    @Test fun `turning on without activation says to activate the device first`() {
        liberarNotificacoes()
        instalarWhatsAppBusiness()
        settings.operationalEnabled = true
        settings.setListenerConnected(true)
        settings.paused = true
        val resultado = ligar()
        assertEquals(ResultadoRobo("Ative o aparelho primeiro.", aviso = true), resultado)
        assertTrue(settings.paused)
        assertTrue(alarmes().isEmpty())
    }

    @Test fun `turning on without whatsapp business says to install it`() {
        ativar()
        liberarNotificacoes()
        settings.operationalEnabled = true
        settings.setListenerConnected(true)
        settings.paused = true
        val resultado = ligar()
        assertEquals(ResultadoRobo("Instale o WhatsApp Business para o robô responder.", aviso = true), resultado)
        assertTrue(settings.paused)
    }

    @Test fun `turning on on an old android returns the unsupported message and stays paused`() {
        tudoPronto()
        robotSdkIntProvider = { 27 }
        val resultado = ligar()
        assertEquals(ResultadoRobo(UNSUPPORTED_ANDROID_ROBOT_MESSAGE, aviso = true), resultado)
        assertTrue(settings.paused)
        assertTrue(pedidosDeServico.isEmpty())
    }

    @Test fun `with several things missing the reason follows the order of the guide`() {
        // Sem termo E sem ativação: o passo a passo vem primeiro (a mesma ordem do guia).
        liberarNotificacoes()
        instalarWhatsAppBusiness()
        settings.operationalEnabled = false
        settings.paused = true
        assertEquals("Termine o passo a passo “Ligar o robô”.", ligar().mensagem)
    }

    @Test fun `turning on with listener disconnected unpauses and warns`() {
        tudoPronto(servicoConectado = false)
        KeepAlive.enabled = { true } // o aviso vale nas duas distribuições; o serviço é só da que o tem
        RobotWatchState(context).disconnectedStrikes = 2
        RobotAlerts(context).raise(RobotAlertKind.DESCONECTADO)

        val resultado = ligar()

        assertEquals(
            ResultadoRobo("Serviço de notificações desconectado. O robô não responde até reconectar no passo a passo “Ligar o robô”.", aviso = true),
            resultado,
        )
        assertFalse("o robô fica ligado (só avisa que falta o serviço)", settings.paused)
        assertEquals("ligar pelo dono zera as quedas", 0, RobotWatchState(context).disconnectedStrikes)
        assertFalse(RobotAlerts(context).hasActiveAlert())
        assertEquals("o vigia fica armado", 1, alarmes().size)
        assertEquals("o serviço em primeiro plano é pedido uma vez", 1, pedidosDeServico.size)
    }

    @Test fun `turning on when everything is ready says robo ligado and arms the watchdog`() {
        tudoPronto()
        val resultado = ligar()
        assertEquals(ResultadoRobo("Robô ligado.", aviso = false), resultado)
        assertFalse(settings.paused)
        assertEquals(1, alarmes().size)
        // Ligar de novo não arma outro vigia por cima.
        assertEquals(ResultadoRobo("Robô ligado.", aviso = false), ligar())
        assertEquals(1, alarmes().size)
        assertFalse(settings.paused)
    }

    @Test fun `play build turn on never starts the foreground service`() {
        tudoPronto()
        val resultado = ligar()
        // O caminho de sucesso foi percorrido de verdade (senão "nenhum pedido" não provaria nada).
        assertEquals(ResultadoRobo("Robô ligado.", aviso = false), resultado)
        assertFalse(settings.paused)
        assertEquals(1, alarmes().size)
        when (distribuicao) {
            "play" -> {
                assertTrue("na Play, ligar nunca inicia o serviço em primeiro plano", pedidosDeServico.isEmpty())
            }
            "apk" -> {
                // No APK normal o serviço continua como está: um pedido para o RoboLigadoService.
                assertEquals(1, pedidosDeServico.size)
                assertEquals(RoboLigadoService::class.java.name, pedidosDeServico.single().component?.className)
            }
            else -> error("distribuição desconhecida: $distribuicao")
        }
        // Mesma coisa quando o serviço de notificações está desconectado.
        pedidosDeServico.clear()
        settings.paused = true
        settings.setListenerConnected(false)
        assertTrue(ligar().aviso)
        if (distribuicao == "play") assertTrue(pedidosDeServico.isEmpty()) else assertEquals(1, pedidosDeServico.size)
    }

    @Test fun `a refused foreground service never breaks turning on`() {
        tudoPronto()
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> throw IllegalStateException("Android 12 recusa o início em segundo plano") }
        val resultado = ligar()
        assertEquals(ResultadoRobo("Robô ligado.", aviso = false), resultado)
        assertFalse(settings.paused)
    }

    @Test fun `refused foreground service while turning on marks keepAliveStartRefused so clock change retries`() {
        tudoPronto()
        KeepAlive.enabled = { true }
        KeepAlive.starter = { _, _ -> throw IllegalStateException("Android 12 recusa o início em segundo plano") }
        try {
            val resultado = ligar()
            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), resultado)
            assertTrue(
                "recusa ao ligar pela chave precisa gravar keepAliveStartRefused para novas tentativas",
                RobotWatchState(context).keepAliveStartRefused,
            )

            pedidosDeServico.clear()
            KeepAlive.starter = { _, intent -> pedidosDeServico += intent }
            RobotWatchdog.onClockChanged(context)
            assertEquals("mudança de hora precisa tentar religar o serviço recusado ao ligar o robô", 1, pedidosDeServico.size)
            assertFalse(RobotWatchState(context).keepAliveStartRefused)
        } finally {
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test fun `turning off by the switch removes the battery reminder and keeps its 24h interval`() {
        tudoPronto()
        settings.paused = false
        val notifications = context.getSystemService(NotificationManager::class.java)
        val reminderPrefs = context.getSharedPreferences(BatteryReminder.PREFS_FILE, Context.MODE_PRIVATE)
        reminderPrefs.edit().clear().commit()
        val t0 = 1_700_000_000_000L
        try {
            BatteryReminder(context, now = { t0 }).check(false)
            assertNotNull(
                "o lembrete de bateria subiu antes de pausar",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )

            assertEquals(ResultadoRobo("Automação pausada.", aviso = false), desligar())

            assertNull(
                "pausar pela chave tira o lembrete de bateria da bandeja",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )
            // O prazo de 24 h continua guardado: religar logo em seguida não reposta o lembrete.
            BatteryReminder(context, now = { t0 + 60_000L }).check(false)
            assertNull(
                "o intervalo de 24 h deve continuar valendo após cancelar o aviso",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )
            BatteryReminder(context, now = { t0 + BatteryReminder.INTERVAL_MS }).check(false)
            assertNotNull(
                "depois de 24 h o lembrete pode voltar normalmente",
                shadowOf(notifications).getNotification(BatteryReminder.NOTIFICATION_ID),
            )
        } finally {
            BatteryReminder.cancel(context)
            reminderPrefs.edit().clear().commit()
        }
    }

    @Test(timeout = 30_000)
    fun `turning off stops keep-alive service immediately when enabled and skips in play build`() {
        tudoPronto()
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        try {
            // 1) Distribuição APK (KeepAlive ligado): desligar pela chave para o serviço imediatamente.
            KeepAlive.enabled = { true }
            settings.paused = false
            while (appShadow.nextStoppedService != null) Unit

            val resultadoApk = desligar()

            assertEquals(ResultadoRobo("Automação pausada.", aviso = false), resultadoApk)
            assertTrue(settings.paused)
            assertEquals(
                "desligar no APK deve parar o RoboLigadoService imediatamente",
                RoboLigadoService::class.java.name,
                appShadow.nextStoppedService?.component?.className,
            )

            // 2) Distribuição Play (KeepAlive desligado): desligar pausa sem tocar em stopService.
            KeepAlive.enabled = { false }
            settings.paused = false
            while (appShadow.nextStoppedService != null) Unit

            val resultadoPlay = desligar()

            assertEquals(ResultadoRobo("Automação pausada.", aviso = false), resultadoPlay)
            assertTrue(settings.paused)
            assertNull(
                "na Play, desligar não pode chamar stopService",
                appShadow.nextStoppedService,
            )
        } finally {
            KeepAlive.enabled = originalEnabled
            KeepAlive.resetPendingForTest()
        }
    }

    @Test(timeout = 30_000)
    fun `turning off while keep-alive start is pending skips stopService and lets service self-stop`() {
        val originalServiceBackground = RoboLigadoService.background
        tudoPronto()
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        try {
            KeepAlive.enabled = { true }
            RoboLigadoService.background = { it.run() }

            val ligado = ligar()
            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), ligado)
            assertTrue("ligar deve deixar o início do serviço pendente até onStartCommand", KeepAlive.isStartPending())
            assertEquals(1, pedidosDeServico.size)
            val startIntent = pedidosDeServico.single()

            appShadow.clearStartedServices()
            while (appShadow.nextStoppedService != null) Unit

            var pausedWhenStopChecked: Boolean? = null
            KeepAlive.enabled = {
                if (pausedWhenStopChecked == null) pausedWhenStopChecked = settings.paused
                true
            }
            val desligado = desligar()

            assertEquals(ResultadoRobo("Automação pausada.", aviso = false), desligado)
            assertEquals("setPausedByOwner(true) precisa concluir antes de KeepAlive.stop", true, pausedWhenStopChecked)
            assertTrue(settings.paused)
            assertNull(
                "com início pendente não pode chamar stopService antes de startForeground",
                appShadow.nextStoppedService,
            )
            assertTrue("início continua pendente até o serviço cumprir startForeground", KeepAlive.isStartPending())

            val service = Robolectric.buildService(RoboLigadoService::class.java).create().get()
            service.onStartCommand(startIntent, 0, 1)

            assertTrue("serviço deve se encerrar sozinho após cumprir startForeground", shadowOf(service).isStoppedBySelf)
            assertTrue("serviço deve remover o modo primeiro plano ao se encerrar", shadowOf(service).isForegroundStopped)
            assertFalse("token de início pendente deve ter sido baixado após startForeground", KeepAlive.isStartPending())
            assertFalse("serviço não pode permanecer marcado como ativo", RoboLigadoService.isRunning)
            assertFalse("pausa manual não marca parada por licença", RobotWatchState(context).keepAliveStoppedForLicense)
        } finally {
            RoboLigadoService.background = originalServiceBackground
            KeepAlive.enabled = originalEnabled
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test(timeout = 30_000)
    fun `turning off waits for robotToggleMutex while turning on is blocked in KeepAlive starter`() {
        tudoPronto()
        val appShadow = shadowOf(RuntimeEnvironment.getApplication())
        val executor = Executors.newFixedThreadPool(2)
        val starterEntered = CountDownLatch(1)
        val releaseStarter = CountDownLatch(1)
        val offStarted = CountDownLatch(1)
        val offFinished = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        try {
            KeepAlive.enabled = { true }
            while (appShadow.nextStoppedService != null) Unit
            KeepAlive.starter = { _, intent ->
                events += "start-enter"
                starterEntered.countDown()
                check(releaseStarter.await(15, TimeUnit.SECONDS)) { "releaseStarter expirou" }
                events += "start-exit"
                pedidosDeServico += intent
                KeepAlive.startHandled(intent.getLongExtra(KeepAlive.EXTRA_START_TOKEN, 0L))
            }

            val ligarFuture = executor.submit<ResultadoRobo> { ligar() }
            assertTrue("ligarRobo deve entrar em KeepAlive.starter", starterEntered.await(10, TimeUnit.SECONDS))

            val offFuture = executor.submit<ResultadoRobo> {
                offStarted.countDown()
                desligar().also {
                    events += "off-done"
                    offFinished.countDown()
                }
            }
            assertTrue("thread de desligarRobo deve iniciar", offStarted.await(5, TimeUnit.SECONDS))
            assertFalse(
                "desligarRobo deve aguardar robotToggleMutex enquanto ligarRobo está em KeepAlive.starter",
                offFinished.await(200, TimeUnit.MILLISECONDS),
            )
            assertFalse("paused não pode virar true antes de ligarRobo liberar robotToggleMutex", settings.paused)
            assertNull("stopService não pode rodar enquanto ligarRobo segura robotToggleMutex", appShadow.nextStoppedService)

            releaseStarter.countDown()
            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), ligarFuture.get(10, TimeUnit.SECONDS))
            assertEquals(ResultadoRobo("Automação pausada.", aviso = false), offFuture.get(10, TimeUnit.SECONDS))

            assertTrue("estado final deve ficar pausado", settings.paused)
            assertEquals(1, pedidosDeServico.size)
            assertEquals(
                "após ligarRobo concluir e liberar o mutex, desligarRobo deve chamar stopService",
                RoboLigadoService::class.java.name,
                appShadow.nextStoppedService?.component?.className,
            )
            assertEquals(
                "KeepAlive.starter deve terminar antes de desligarRobo concluir",
                listOf("start-enter", "start-exit", "off-done"),
                events,
            )
        } finally {
            releaseStarter.countDown()
            executor.shutdownNow()
            executor.awaitTermination(2, TimeUnit.SECONDS)
            KeepAlive.enabled = originalEnabled
            KeepAlive.starter = originalStarter
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test(timeout = 30_000)
    fun `turning off waits for robotToggleMutex while turning on is suspended in activation initialize`() {
        val emitido = keys.issuer(issuedAt = now).issuePaid(device, 1, null)
        liberarNotificacoes()
        instalarWhatsAppBusiness()
        settings.operationalEnabled = true
        settings.setListenerConnected(true)
        settings.paused = true

        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val offStarted = CountDownLatch(1)
        val offFinished = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val blockingStore = object : ActivationStore {
            override fun read(): String? {
                readEntered.countDown()
                check(releaseRead.await(15, TimeUnit.SECONDS)) { "releaseRead expirou" }
                return emitido.token
            }

            override fun write(value: String) = Unit
            override fun clear() = Unit
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            ActivationRuntime.setForTest(
                ActivationController(blockingStore, keys.verifier, { device }, MemoryClockStore()) { now },
            )
            KeepAlive.enabled = { true }
            KeepAlive.starter = { _, intent ->
                events += "start"
                pedidosDeServico += intent
            }

            val ligarFuture = executor.submit<ResultadoRobo> { ligar() }
            assertTrue("ligarRobo deve suspender em activation.initialize()", readEntered.await(10, TimeUnit.SECONDS))

            val offFuture = executor.submit<ResultadoRobo> {
                offStarted.countDown()
                desligar().also {
                    events += "off-done"
                    offFinished.countDown()
                }
            }
            assertTrue("thread de desligarRobo deve iniciar", offStarted.await(5, TimeUnit.SECONDS))
            assertFalse(
                "desligarRobo deve aguardar robotToggleMutex enquanto ligarRobo está em activation.initialize()",
                offFinished.await(200, TimeUnit.MILLISECONDS),
            )
            assertTrue("KeepAlive.start não pode ter rodado ainda", pedidosDeServico.isEmpty())

            releaseRead.countDown()
            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), ligarFuture.get(10, TimeUnit.SECONDS))
            assertEquals(ResultadoRobo("Automação pausada.", aviso = false), offFuture.get(10, TimeUnit.SECONDS))

            assertTrue("estado final deve ficar pausado", settings.paused)
            assertEquals(1, pedidosDeServico.size)
            assertEquals(listOf("start", "off-done"), events)
        } finally {
            releaseRead.countDown()
            executor.shutdownNow()
            executor.awaitTermination(2, TimeUnit.SECONDS)
            ActivationRuntime.setForTest(controller)
            KeepAlive.enabled = originalEnabled
            KeepAlive.starter = originalStarter
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test(timeout = 30_000)
    fun `turning on clears license stop flags before arming watchdog and starting keep-alive`() {
        tudoPronto()
        val watchState = RobotWatchState(context)
        try {
            // 1) APK (KeepAlive ativo): limpa stoppedForLicense e stoppedForUnconfirmedClock antes de vigia/start;
            //    preserva startRefused para KeepAlive.start() decidir.
            KeepAlive.enabled = { true }
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = true,
                startRefused = true,
            )
            RobotWatchdog.cancel(context)
            assertTrue(alarmes().isEmpty())

            var snapshotDuringStart: KeepAliveSnapshot? = null
            var alarmsDuringStart = -1
            KeepAlive.starter = { _, intent ->
                snapshotDuringStart = watchState.keepAliveSnapshot()
                alarmsDuringStart = alarmes().size
                pedidosDeServico += intent
            }

            val apkResult = ligar()

            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), apkResult)
            assertFalse(settings.paused)
            assertNotNull("KeepAlive.starter deve ter sido chamado no APK", snapshotDuringStart)
            assertFalse("stoppedForLicense deve ser limpo antes de KeepAlive.start", snapshotDuringStart!!.stoppedForLicense)
            assertFalse(
                "stoppedForUnconfirmedClock deve ser limpo antes de KeepAlive.start",
                snapshotDuringStart!!.stoppedForUnconfirmedClock,
            )
            assertTrue("startRefused só muda pelo resultado de KeepAlive.start", snapshotDuringStart!!.startRefused)
            assertEquals("vigia deve estar armado antes de KeepAlive.start", 1, alarmsDuringStart)
            assertFalse(watchState.keepAliveSnapshot().stoppedForLicense)
            assertFalse(watchState.keepAliveSnapshot().stoppedForUnconfirmedClock)
            assertFalse("KeepAlive.start aceito deve limpar startRefused", watchState.keepAliveSnapshot().startRefused)
            assertEquals(1, pedidosDeServico.size)
            assertEquals(1, alarmes().size)

            // 2) Se start() re-gravar parada por licença durante o início, ligarRobo não sobrescreve no retorno.
            KeepAlive.resetPendingForTest()
            pedidosDeServico.clear()
            RobotWatchdog.cancel(context)
            settings.paused = true
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = true,
                startRefused = true,
            )
            KeepAlive.starter = { _, intent ->
                pedidosDeServico += intent
                RobotWatchState(context).setKeepAliveLicenseState(
                    stoppedForLicense = true,
                    stoppedForUnconfirmedClock = true,
                )
            }

            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), ligar())
            assertEquals(1, pedidosDeServico.size)
            assertEquals(1, alarmes().size)
            assertTrue(
                "stoppedForLicense re-gravado em start() precisa permanecer true",
                watchState.keepAliveSnapshot().stoppedForLicense,
            )
            assertTrue(
                "stoppedForUnconfirmedClock re-gravado em start() precisa permanecer true",
                watchState.keepAliveSnapshot().stoppedForUnconfirmedClock,
            )

            // 3) Play (KeepAlive desativado): limpa flags, arma vigia e nunca chama KeepAlive.start.
            KeepAlive.resetPendingForTest()
            pedidosDeServico.clear()
            RobotWatchdog.cancel(context)
            settings.paused = true
            KeepAlive.enabled = { false }
            KeepAlive.starter = { _, intent -> pedidosDeServico += intent }
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = true,
                startRefused = true,
            )

            val playResult = ligar()

            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), playResult)
            assertFalse(settings.paused)
            assertTrue("na Play, não pode chamar KeepAlive.start", pedidosDeServico.isEmpty())
            assertEquals("na Play, vigia deve ser armado após limpar stoppedForLicense", 1, alarmes().size)
            assertFalse(watchState.keepAliveSnapshot().stoppedForLicense)
            assertFalse(watchState.keepAliveSnapshot().stoppedForUnconfirmedClock)
            assertFalse(watchState.keepAliveSnapshot().startRefused)
        } finally {
            KeepAlive.enabled = originalEnabled
            KeepAlive.starter = originalStarter
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test(timeout = 30_000)
    fun `turning on respects keepAlivePermanentFailure in apk and clears it in play`() {
        tudoPronto()
        val watchState = RobotWatchState(context)
        try {
            // 1) APK (KeepAlive ativo): permanentFailure impede KeepAlive.start, arma vigia e limpa só as demais marcas.
            KeepAlive.enabled = { true }
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = true,
                startRefused = true,
            )
            watchState.keepAlivePermanentFailure = true
            pedidosDeServico.clear()
            RobotWatchdog.cancel(context)

            val apkResult = ligar()

            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), apkResult)
            assertFalse(settings.paused)
            assertTrue("com permanentFailure no APK, não pode iniciar KeepAlive em loop", pedidosDeServico.isEmpty())
            assertEquals("vigia deve ser armado mesmo com permanentFailure", 1, alarmes().size)
            val apkSnap = watchState.keepAliveSnapshot()
            assertTrue("no APK, permanentFailure deve permanecer true", apkSnap.permanentFailure)
            assertFalse("stoppedForLicense deve ser limpo", apkSnap.stoppedForLicense)
            assertFalse("stoppedForUnconfirmedClock deve ser limpo", apkSnap.stoppedForUnconfirmedClock)
            assertFalse("startRefused deve ser limpo quando KeepAlive não será iniciado", apkSnap.startRefused)

            // 2) Play (KeepAlive desativado): limpa permanentFailure e startRefused, arma vigia e não inicia KeepAlive.
            KeepAlive.enabled = { false }
            settings.paused = true
            watchState.setKeepAliveLicenseState(
                stoppedForLicense = true,
                stoppedForUnconfirmedClock = true,
                startRefused = true,
            )
            watchState.keepAlivePermanentFailure = true
            pedidosDeServico.clear()
            RobotWatchdog.cancel(context)

            val playResult = ligar()

            assertEquals(ResultadoRobo("Robô ligado.", aviso = false), playResult)
            assertFalse(settings.paused)
            assertTrue("na Play, não pode iniciar KeepAlive", pedidosDeServico.isEmpty())
            assertEquals("na Play, vigia deve ser armado", 1, alarmes().size)
            val playSnap = watchState.keepAliveSnapshot()
            assertFalse("na Play, permanentFailure deve ser limpo", playSnap.permanentFailure)
            assertFalse("stoppedForLicense deve ser limpo", playSnap.stoppedForLicense)
            assertFalse("stoppedForUnconfirmedClock deve ser limpo", playSnap.stoppedForUnconfirmedClock)
            assertFalse("startRefused deve ser limpo", playSnap.startRefused)
        } finally {
            KeepAlive.enabled = originalEnabled
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }

    @Test(timeout = 30_000)
    fun `ligarRoboDetalhado skips beforeEnable when prerequisites fail and runs it before unpausing even with listener disconnected`() {
        try {
            // 1) Sem termo aceito: beforeEnable não executa, permanece pausado e devolve ligou = false.
            tudoPronto(servicoConectado = true)
            settings.operationalEnabled = false
            var hookCalls = 0
            val denied = runBlocking {
                ligarRoboDetalhado(context, db = null, beforeEnable = { hookCalls++ })
            }
            assertFalse(denied.ligou)
            assertEquals(0, hookCalls)
            assertEquals(ResultadoRobo("Termine o passo a passo “Ligar o robô”.", aviso = true), denied.resultado)
            assertFalse(denied.termo)
            assertTrue(denied.notificacoes)
            assertTrue(denied.servico)
            assertTrue(denied.pausado)
            assertTrue(denied.licencaAtiva)
            assertTrue(denied.whatsappBusinessInstalado)
            assertTrue(settings.paused)
            assertTrue(alarmes().isEmpty())

            // 2) Com requisitos ok e serviço desconectado: beforeEnable roda antes de paused = false e ligou = true.
            settings.operationalEnabled = true
            settings.setListenerConnected(false)
            KeepAlive.enabled = { false }
            var pausedDuringHook: Boolean? = null
            val disconnected = runBlocking {
                ligarRoboDetalhado(
                    context,
                    db = null,
                    beforeEnable = {
                        hookCalls++
                        pausedDuringHook = settings.paused
                    },
                )
            }
            assertEquals(1, hookCalls)
            assertEquals(true, pausedDuringHook)
            assertTrue(disconnected.ligou)
            assertEquals(ResultadoRobo(LIGAR_ROBO_DESCONECTADO_MESSAGE, aviso = true), disconnected.resultado)
            assertTrue(disconnected.termo)
            assertTrue(disconnected.notificacoes)
            assertFalse(disconnected.servico)
            assertFalse(disconnected.pausado)
            assertTrue(disconnected.licencaAtiva)
            assertTrue(disconnected.whatsappBusinessInstalado)
            assertFalse(settings.paused)
            assertEquals(1, alarmes().size)
        } finally {
            KeepAlive.enabled = originalEnabled
            KeepAlive.resetPendingForTest()
            RobotWatchdog.cancel(context)
        }
    }
}
