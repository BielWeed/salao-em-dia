package com.barberflow.app.ui

import com.barberflow.app.agenda.agendaNowEpochMs
import com.barberflow.app.clientesconversas.ClientesTextos
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.screens.AgendaScreen
import com.barberflow.app.screens.AppData
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Testes focados dos edge cases de telas (lote 0.5.91-telas-edge):
 * - AgendaScreen: FreeSlots em queda de horário de verão (DST fall-back) com mesmo horário local usam sortEpochMs na key.
 * - ClientesTela: mudança de data.zone com a ficha ClienteDetalheSheet aberta recomputa o detalhe para o novo fuso.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TelasEdge0591Test : ClientesTelaHarness() {

    @Test
    fun `AgendaScreen renders two DST fall-back FreeSlots at the same local time with unique LazyColumn keys`() {
        val nyZone = ZoneId.of("America/New_York")
        val dstDate = LocalDate.of(2026, 11, 1)
        val t0000Edt = Instant.parse("2026-11-01T04:00:00Z").toEpochMilli()
        val t0100Edt = Instant.parse("2026-11-01T05:00:00Z").toEpochMilli()
        val t0130Edt = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
        val t0100Est = Instant.parse("2026-11-01T06:00:00Z").toEpochMilli()

        val pro = ProfessionalEntity("pro-1", "Rafael", active = true)
        val cli = ClientEntity("cli-1", "Bruno", "")
        val svc = ServiceEntity("svc-1", "Corte", 30, 3_500L, active = true)
        val wh = WorkingHoursEntity("wh-1", pro.id, dstDate.dayOfWeek.value, 0, 240)
        // 00:00-01:00 EDT e 01:30 EDT-01:00 EST deixam duas lacunas livres começando às 01:00 locais (EDT e EST).
        val apptFirst = AppointmentEntity("a-edt", cli.id, pro.id, svc.id, t0000Edt, t0100Edt, "CONFIRMED")
        val apptSecond = AppointmentEntity("a-est", cli.id, pro.id, svc.id, t0130Edt, t0100Est, "CONFIRMED")

        val data = AppData(
            services = listOf(svc),
            professionals = listOf(pro),
            clients = listOf(cli),
            appointments = listOf(apptFirst, apptSecond),
            workingHours = listOf(wh),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = nyZone,
            professionalServices = listOf(ProfessionalServiceEntity(pro.id, svc.id)),
        )

        agendaNowEpochMs = { t0000Edt }
        try {
            mostrar {
                AgendaScreen(db = db, data = data, host = hostTela())
            }
            textoSolto("Livre até 01:30")
            textoSolto("Livre até 04:00")
            naoMostra("Livre até 01:30", "Livre até 04:00")
            val descs = descriptions()
            assertTrue("esperava descrição do primeiro slot 01:00 EDT; tem: $descs", "01:00, livre até 01:30, agendar" in descs)
            assertTrue("esperava descrição do segundo slot 01:00 EST; tem: $descs", "01:00, livre até 04:00, agendar" in descs)
        } finally {
            agendaNowEpochMs = System::currentTimeMillis
        }
    }

    @Test
    fun `ClientesTela updates ClienteDetalheSheet when data zone changes while sheet is open`() {
        // 2026-12-19 15:00Z = 12:00 em America/Sao_Paulo (-03) e 11:00 em America/Manaus (-04), ambas "Ontem" em 20/12.
        // Com paused = true e pausedAt = 0L (ComVoceCorrigiu), a linha na lista é idêntica nos dois fusos.
        val desconhecido = conversa(
            id = "t1",
            rotulo = "Thiago",
            cliente = null,
            paused = true,
            pausedAt = 0L,
            lastSeenAt = Instant.parse("2026-12-19T15:00:00Z").toEpochMilli(),
        )
        semear(conversas = listOf(desconhecido))
        abrirTela()
        abrirSemCadastro()
        mostraUnmerged("Thiago")

        clicarLinha("Thiago")
        mostra(ClientesTextos.semCadastro(ClientesTextos.escreveu("às 12:00")))

        dados = requireNotNull(dados).copy(zone = ZoneId.of("America/Manaus"))
        settle()

        mostra(ClientesTextos.semCadastro(ClientesTextos.escreveu("às 11:00")))
        naoMostra(ClientesTextos.semCadastro(ClientesTextos.escreveu("às 12:00")))
    }
}
