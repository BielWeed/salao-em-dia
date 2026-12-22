package com.barberflow.app.instalacao

import com.barberflow.app.messaging.BarberRequestAlerts
import com.barberflow.app.messaging.BlindWindowNotice
import com.barberflow.app.messaging.BookingAlerts
import com.barberflow.app.messaging.RobotAlertsState
import com.barberflow.app.messaging.RobotStatus
import com.barberflow.app.messaging.StoppedWithoutWarningCounts
import com.barberflow.app.screens.RobotBannerKind
import com.barberflow.app.screens.buildRobotBannerModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** Avisos do robô na tela Funcionamento e no banner de Hoje (spec A e D). */
class FuncionamentoAvisosTest {
    private val ok = RobotStatus(licensed = true, notificationPermission = true, listenerConnected = true, operationalConsent = true, paused = false)
    private val saoPaulo = ZoneId.of("America/Sao_Paulo")

    // ---------- RobotStatus ----------

    @Test fun `alertsEnabled never counts toward isActive`() {
        assertTrue(ok.alertsEnabled)
        assertTrue(ok.copy(alertsEnabled = false).isActive)
        assertFalse(ok.copy(alertsEnabled = false, paused = true).isActive)
        for (mask in 0 until 64) {
            val status = RobotStatus(
                licensed = mask and 1 != 0, notificationPermission = mask and 2 != 0, listenerConnected = mask and 4 != 0,
                operationalConsent = mask and 8 != 0, paused = mask and 16 != 0, whatsappBusinessInstalled = mask and 32 != 0,
            )
            assertEquals(status.isActive, status.copy(alertsEnabled = false).isActive)
        }
    }

    // ---------- banner de Hoje ----------

    @Test fun `active banner with alerts on has no extra line`() {
        val model = buildRobotBannerModel(ok)
        assertEquals(RobotBannerKind.ACTIVE, model.kind)
        assertNull(model.alertsOffText)
        assertNull(model.alertsActionLabel)
    }

    @Test fun `active banner with alerts off keeps the robot active and adds the approved line and button`() {
        val model = buildRobotBannerModel(ok.copy(alertsEnabled = false))
        assertEquals(RobotBannerKind.ACTIVE, model.kind)
        assertEquals("Robô respondendo no WhatsApp", model.text)
        assertEquals("Avisos desligados: se o robô parar, você não fica sabendo.", model.alertsOffText)
        assertEquals("Ligar avisos", model.alertsActionLabel)
    }

    @Test fun `other banners never offer the alerts button`() {
        for (status in listOf(null, ok.copy(paused = true, alertsEnabled = false), ok.copy(androidSupported = false, alertsEnabled = false), ok.copy(whatsappBusinessInstalled = false, alertsEnabled = false))) {
            val model = buildRobotBannerModel(status)
            assertNull(model.alertsOffText)
            assertNull(model.alertsActionLabel)
        }
    }

    // ---------- Funcionamento ----------

    @Test fun `alerts line is green when on and attention when off, using the same sentence as Hoje`() {
        val on = buildFuncionamentoAvisosLines(ok, null).single { it.id == "alerts" }
        assertEquals(FuncionamentoStatusTone.OK, on.tone)
        assertEquals("Avisos ligados: o celular te avisa se o robô parar", on.text)

        val off = buildFuncionamentoAvisosLines(ok.copy(alertsEnabled = false), null).single { it.id == "alerts" }
        assertEquals(FuncionamentoStatusTone.ATTENTION, off.tone)
        assertEquals("Avisos desligados: se o robô parar, você não fica sabendo.", off.text)
    }

    @Test fun `while the robot state is still loading there is no alerts line and no invented number`() {
        assertTrue(buildFuncionamentoAvisosLines(null, null).isEmpty())
    }

    @Test fun `stopped-without-warning counter shows zero, one and many with the last date`() {
        val zero = buildFuncionamentoAvisosLines(ok, StoppedWithoutWarningCounts()).single { it.id == "stopped_without_warning" }
        assertEquals("O celular ainda não parou o robô sem avisar", zero.text)
        assertEquals(FuncionamentoStatusTone.OK, zero.tone)

        // 14/11/2023 22:13:20 UTC = 19:13 em Brasília.
        val at = 1_700_000_000_000L
        val one = buildFuncionamentoAvisosLines(ok, StoppedWithoutWarningCounts(total = 1, withKeepAlive = 1, lastAt = at), saoPaulo)
            .single { it.id == "stopped_without_warning" }
        assertEquals("O celular parou o robô sem avisar 1 vez (última em 14/11 às 19:13)", one.text)
        assertEquals(FuncionamentoStatusTone.ATTENTION, one.tone)

        val many = buildFuncionamentoAvisosLines(ok, StoppedWithoutWarningCounts(total = 3, withoutKeepAlive = 3, lastAt = at), saoPaulo)
            .single { it.id == "stopped_without_warning" }
        assertEquals("O celular parou o robô sem avisar 3 vezes (última em 14/11 às 19:13)", many.text)
    }

    @Test fun `counter not read yet shows no line`() {
        assertTrue(buildFuncionamentoAvisosLines(ok, null).none { it.id == "stopped_without_warning" })
    }

    @Test fun `existing status lines are untouched by the new ones`() {
        val lines = buildFuncionamentoStatusLines(robot = ok, outbox = null, batteryRestricted = false)
        assertTrue(lines.none { it.id == "alerts" || it.id == "stopped_without_warning" })
    }

    @Test fun `only barber request channel blocked names that channel in Hoje and Funcionamento instead of claiming stop alerts are off`() {
        val status = ok.copy(
            alertsEnabled = false,
            alertsState = RobotAlertsState.ChannelsOff(
                channelNames = listOf(BarberRequestAlerts.CHANNEL_NAME),
                includesBarberRequest = true,
            ),
        )
        val banner = buildRobotBannerModel(status)
        assertEquals(RobotBannerKind.ACTIVE, banner.kind)
        assertEquals("Um aviso está desligado no celular: Cliente pediu atendimento", banner.alertsOffText)
        assertEquals("Ligar avisos", banner.alertsActionLabel)

        val line = buildFuncionamentoAvisosLines(status, null).single { it.id == "alerts" }
        assertEquals(FuncionamentoStatusTone.ATTENTION, line.tone)
        assertEquals("Um aviso está desligado no celular: Cliente pediu atendimento", line.text)
    }

    @Test fun `blind window and booking channels blocked show only in Funcionamento and stay quiet in Hoje`() {
        val onlyBooking = ok.copy(
            alertsEnabled = false,
            alertsState = RobotAlertsState.ChannelsOff(
                channelNames = listOf(BookingAlerts.CHANNEL_NAME),
                includesBarberRequest = false,
            ),
        )
        val bookingBanner = buildRobotBannerModel(onlyBooking)
        assertEquals(RobotBannerKind.ACTIVE, bookingBanner.kind)
        assertNull("Horários marcados desligado não pode gerar alerta em Hoje", bookingBanner.alertsOffText)
        assertNull(bookingBanner.alertsActionLabel)

        val bookingLine = buildFuncionamentoAvisosLines(onlyBooking, null).single { it.id == "alerts" }
        assertEquals(FuncionamentoStatusTone.ATTENTION, bookingLine.tone)
        assertEquals("Um aviso está desligado no celular: Horários marcados pelo robô", bookingLine.text)

        val bothNew = ok.copy(
            alertsEnabled = false,
            alertsState = RobotAlertsState.ChannelsOff(
                channelNames = listOf(BlindWindowNotice.CHANNEL_NAME, BookingAlerts.CHANNEL_NAME),
                includesBarberRequest = false,
            ),
        )
        val bothBanner = buildRobotBannerModel(bothNew)
        assertNull("Clientes sem resposta e Horários marcados não mostram alerta em Hoje", bothBanner.alertsOffText)
        assertNull(bothBanner.alertsActionLabel)

        val bothLine = buildFuncionamentoAvisosLines(bothNew, null).single { it.id == "alerts" }
        assertEquals(FuncionamentoStatusTone.ATTENTION, bothLine.tone)
        assertEquals("Avisos desligados no celular: Clientes sem resposta e Horários marcados pelo robô", bothLine.text)

        val barberAndBooking = ok.copy(
            alertsEnabled = false,
            alertsState = RobotAlertsState.ChannelsOff(
                channelNames = listOf(BarberRequestAlerts.CHANNEL_NAME, BookingAlerts.CHANNEL_NAME),
                includesBarberRequest = true,
            ),
        )
        val mixedBanner = buildRobotBannerModel(barberAndBooking)
        assertEquals("Um aviso está desligado no celular: Cliente pediu atendimento", mixedBanner.alertsOffText)
        assertEquals("Ligar avisos", mixedBanner.alertsActionLabel)
        val mixedLine = buildFuncionamentoAvisosLines(barberAndBooking, null).single { it.id == "alerts" }
        assertEquals("Avisos desligados no celular: Cliente pediu atendimento e Horários marcados pelo robô", mixedLine.text)
    }
}
