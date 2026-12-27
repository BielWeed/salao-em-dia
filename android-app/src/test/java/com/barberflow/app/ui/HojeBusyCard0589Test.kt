package com.barberflow.app.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.AppointmentEntity
import com.barberflow.app.data.ClientEntity
import com.barberflow.app.data.ProfessionalEntity
import com.barberflow.app.data.ProfessionalServiceEntity
import com.barberflow.app.data.ServiceEntity
import com.barberflow.app.data.WorkingHoursEntity
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.screens.AppData
import com.barberflow.app.screens.HojeScreen
import com.barberflow.app.screens.ScreenHost
import com.barberflow.app.screens.hojeNowEpochMs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HojeBusyCard0589Test : ClientesHarness() {
    private val zone: ZoneId = ZoneId.of("America/Sao_Paulo")
    private val day: LocalDate = LocalDate.of(2031, 2, 12)
    private val fakeNow: Long = LocalDateTime.of(day, LocalTime.of(9, 0)).atZone(zone).toInstant().toEpochMilli()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var db: AppDatabase? = null

    @Before
    fun preparaAmbiente() {
        hojeNowEpochMs = { fakeNow }
    }

    @After
    fun limpaAmbiente() {
        fechaHarness()
        hojeNowEpochMs = System::currentTimeMillis
        MessagingSettings(context).apply {
            setListenerConnected(false)
            clearLocalData()
        }
        db?.close()
        db = null
    }

    @Test
    fun `UpcomingAppointmentCard fica desabilitado com host busy e reabilita quando livre`() {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build().also {
            it.openHelper.writableDatabase
            db = it
        }
        val startMs = LocalDateTime.of(day, LocalTime.of(10, 0)).atZone(zone).toInstant().toEpochMilli()
        val data = AppData(
            services = listOf(ServiceEntity("s1", "Corte", 30, 5_000L, active = true)),
            professionals = listOf(ProfessionalEntity("p1", "Rafael", active = true)),
            clients = listOf(ClientEntity("c1", "Maria Clara", "34991234567")),
            appointments = listOf(
                AppointmentEntity("a1", "c1", "p1", "s1", startMs, startMs + 1_800_000L, "CONFIRMED", 5_000L),
            ),
            workingHours = listOf(WorkingHoursEntity("w1", "p1", day.dayOfWeek.value, 9 * 60, 18 * 60)),
            timeBlocks = emptyList(),
            messagingBindings = emptyList(),
            botSettings = null,
            zone = zone,
            professionalServices = listOf(ProfessionalServiceEntity("p1", "s1")),
        )

        var busy by mutableStateOf(true)
        val openedIds = mutableListOf<String>()

        mostrar {
            HojeScreen(
                db = database,
                data = data,
                host = ScreenHost(
                    busy = busy,
                    execute = {},
                    navigate = {},
                    onOpenAppointment = { openedIds += it },
                ),
            )
        }

        var tries = 0
        while (
            allNodes().none { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.walk().any { child ->
                        child.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Maria Clara" }
                    }
            } && tries++ < 12
        ) {
            allNodes()
                .filter {
                    it.config.contains(SemanticsActions.ScrollBy) &&
                        it.config.contains(SemanticsProperties.VerticalScrollAxisRange)
                }
                .maxByOrNull { it.size.height }
                ?.config
                ?.getOrNull(SemanticsActions.ScrollBy)
                ?.action
                ?.invoke(0f, 300f)
            settle()
        }

        val cardWhenBusy = clickableWithText("Maria Clara")
        assertFalse(
            "cartão de próximo agendamento deve estar desabilitado com host.busy = true",
            cardWhenBusy.isEnabled(),
        )
        cardWhenBusy.config[SemanticsActions.OnClick].action?.invoke()
        settle()
        assertTrue(
            "clicar com host.busy = true não pode disparar onOpenAppointment; veio: $openedIds",
            openedIds.isEmpty(),
        )

        busy = false
        Snapshot.sendApplyNotifications()
        settle()

        val cardWhenIdle = clickableWithText("Maria Clara")
        assertTrue(
            "cartão de próximo agendamento deve habilitar quando host.busy = false",
            cardWhenIdle.isEnabled(),
        )
        clicar("Maria Clara")
        assertEquals(listOf("a1"), openedIds)
    }
}
