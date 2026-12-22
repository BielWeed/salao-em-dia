package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.diskBoolean
import com.barberflow.app.messaging.sharedPrefsDiskText
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** Arquivo do banco danificado: guardar em vez de apagar, desligar o robô e deixar a marca (arquivos SQLite de verdade). */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class DanoNoBancoTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private var aberto: AppDatabase? = null

    @After fun fechar() {
        aberto?.close()
    }

    private fun abrir() = AppDatabase.open(context).also { aberto = it }

    private fun guardados(): List<File> =
        principal.parentFile?.listFiles { f -> f.name.startsWith("barber-flow.db.danificado-") }.orEmpty().sortedBy { it.name }

    private fun principaisGuardados() =
        guardados().filterNot { it.name.endsWith("-wal") || it.name.endsWith("-shm") || it.name.endsWith("-journal") }

    /** Cria o arquivo por fora do singleton (como um processo anterior), com dados inventados. */
    private fun semear(clientes: Int = 1) = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        db.dao().saveService(ServiceEntity("svc", "Corte", 30, 4_500L))
        for (i in 1..clientes) {
            db.dao().saveClient(ClientEntity("cli-$i", "Cliente Inventado $i ${"z".repeat(120)}", "(11) 90000-${1000 + i}"))
        }
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        db.close()
    }

    private fun estragarCabecalho(): ByteArray {
        val bytes = principal.readBytes()
        val lixo = "ISTO-NAO-E-UM-BANCO ".toByteArray()
        for (i in 0 until 100) bytes[i] = lixo[i % lixo.size]
        principal.writeBytes(bytes)
        return bytes
    }

    /** Estraga a folha de `clients` que guarda o cliente 140: o resto do arquivo continua abrindo. */
    private fun estragarPaginaDoMeio(): ByteArray {
        val bytes = principal.readBytes()
        val tamanho = (((bytes[16].toInt() and 0xFF) shl 8) or (bytes[17].toInt() and 0xFF)).let { if (it == 1) 65_536 else it }
        val achado = String(bytes, Charsets.ISO_8859_1).indexOf("Cliente Inventado 140 ", tamanho)
        assertTrue("esperava a página de clientes depois do cabeçalho", achado >= tamanho)
        val inicio = achado / tamanho * tamanho
        for (i in inicio until inicio + 256) bytes[i] = 0xFF.toByte()
        principal.writeBytes(bytes)
        return bytes
    }

    private fun ligarRobo() {
        val robo = MessagingSettings(context)
        robo.operationalEnabled = true
        robo.paused = false
    }

    private fun roboNoDisco(): String =
        sharedPrefsDiskText(context.getSharedPreferences("messaging_safety", Context.MODE_PRIVATE))

    @Test fun `cabecalho estragado guarda o arquivo, deixa a marca e reabre vazio`() = runBlocking {
        semear()
        val estragado = estragarCabecalho()

        assertTrue(abrir().dao().clients().first().isEmpty())

        val guardado = principaisGuardados().single()
        assertArrayEquals(estragado, guardado.readBytes())
        assertEquals(guardado.name, marca.getString("arquivo", null))
        assertTrue(marca.getLong("hora", 0L) > 0L)
    }

    @Test fun `pagina do meio estragada com o app aberto guarda o arquivo e a mesma instancia segue`() = runBlocking {
        semear(clientes = 220)
        val estragado = estragarPaginaDoMeio()
        val db = abrir()
        assertEquals("Corte", db.dao().services().first().single().name)
        assertTrue(guardados().isEmpty())

        val falha = runCatching { db.dao().clients().first() }.exceptionOrNull()

        assertTrue("esperava corrupção; veio $falha", falha is SQLiteDatabaseCorruptException)
        assertArrayEquals(estragado, principaisGuardados().single().readBytes())
        assertEquals(principaisGuardados().single().name, marca.getString("arquivo", null))
        // A mesma instância reabre um arquivo novo, vazio, e grava nele.
        assertTrue(db.dao().clients().first().isEmpty())
        db.dao().saveClient(ClientEntity("novo", "Pessoa Nova", "(11) 91111-2222"))
        assertEquals("Pessoa Nova", db.dao().client("novo")?.name)
    }

    @Test fun `robo ligado fica desligado no disco`() = runBlocking {
        semear()
        ligarRobo()
        assertEquals(true, diskBoolean(roboNoDisco(), "operational"))
        estragarCabecalho()

        abrir().dao().clients().first()

        assertEquals(false, diskBoolean(roboNoDisco(), "operational"))
        assertEquals(true, diskBoolean(roboNoDisco(), "paused"))
    }

    @Test fun `banco sao nao cria marca nem arquivo`() = runBlocking {
        semear()
        ligarRobo()

        assertEquals(1, abrir().dao().clients().first().size)

        assertTrue(guardados().isEmpty())
        assertTrue(marca.all.isEmpty())
        assertEquals(true, diskBoolean(roboNoDisco(), "operational"))
    }
}
