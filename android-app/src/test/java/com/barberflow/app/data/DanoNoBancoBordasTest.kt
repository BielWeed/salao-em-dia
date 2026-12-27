package com.barberflow.app.data

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.LocalDataTransfer
import com.barberflow.app.messaging.BrokenDisk
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.messaging.RobotAlerts
import com.barberflow.app.messaging.sharedPrefsDiskText
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Os limites do guardar: disco que falha, aviso repetido, poda, e o que o "Apagar tudo" leva junto. */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class DanoNoBancoBordasTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private var aberto: AppDatabase? = null
    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso
    private val resolverOriginal = BancoDanificado.resolverTelaInicial
    private val renomearOriginal = BancoDanificado.renomear

    @After fun fechar() {
        aberto?.close()
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        BancoDanificado.resolverTelaInicial = resolverOriginal
        BancoDanificado.renomear = renomearOriginal
    }

    private fun abrir() = AppDatabase.open(context).also { aberto = it }

    private fun nomesGuardados(): List<String> =
        principal.parentFile?.listFiles { f -> f.name.startsWith("barber-flow.db.danificado-") }.orEmpty().map { it.name }.sorted()

    private fun semear() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        db.dao().saveClient(ClientEntity("cli-1", "Cliente Inventado", "(11) 90000-1001"))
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

    private fun consultar(db: AppDatabase) = runCatching { runBlocking { db.dao().clients().first() } }

    @Test fun `marca que nao grava nao move nem apaga`() {
        semear()
        val estragado = estragarCabecalho()
        val disco = BrokenDisk(marca)
        disco.breakIt()

        val resultado = consultar(abrir())

        disco.heal()
        assertTrue("a falha tem de subir para a tela de erro: $resultado", resultado.exceptionOrNull() is SQLiteException)
        assertArrayEquals(estragado, principal.readBytes())
        assertTrue(nomesGuardados().isEmpty())
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test fun `trocar o nome falhando copia e so depois apaga o original`() {
        semear()
        val estragado = estragarCabecalho()
        BancoDanificado.renomear = { _, _ -> false }

        assertTrue(consultar(abrir()).getOrThrow().isEmpty())

        assertArrayEquals(estragado, File(principal.parentFile, marca.getString("arquivo", "")!!).readBytes())
    }

    @Test fun `sem trocar o nome nem copiar nada e apagado e a marca fica`() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val avisos = shadowOf(context.getSystemService(NotificationManager::class.java))
        MessagingSettings(context).operationalEnabled = true
        semear()
        val estragado = estragarCabecalho()
        // O destino vira uma pasta com coisa dentro: a cópia também falha.
        BancoDanificado.renomear = { _, para -> File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile(); false }

        val resultado = consultar(abrir())

        assertTrue("a falha tem de subir para a tela de erro: $resultado", resultado.exceptionOrNull() is SQLiteException)
        assertArrayEquals(estragado, principal.readBytes())
        assertFalse("o robô já foi desligado; a marca não pode sumir", MessagingSettings(context).operationalEnabled)
        val salva = marca.getString("arquivo", null)
        assertNotNull("a marca durável precisa ficar após desligar o robô e fechar o banco", salva)
        assertEquals(salva, BancoDanificado.observar(context).value?.arquivo)
        assertNotNull(avisos.getNotification(RobotAlerts.DATA_DAMAGED_ID))
    }

    @Test fun `copiado mas sem conseguir apagar um original tudo volta ao lugar e a marca fica`() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val avisos = shadowOf(context.getSystemService(NotificationManager::class.java))
        MessagingSettings(context).operationalEnabled = true
        semear()
        val estragado = estragarCabecalho()
        // Um dos arquivos ao lado não sai: vira uma pasta com coisa dentro logo antes da vez dele.
        BancoDanificado.renomear = { _, _ -> File(principal.path + "-journal/preso").mkdirs(); false }

        val resultado = consultar(abrir())

        assertTrue("a falha tem de subir para a tela de erro: $resultado", resultado.exceptionOrNull() is SQLiteException)
        assertArrayEquals(estragado, principal.readBytes())
        assertFalse("o robô já foi desligado; a marca não pode sumir", MessagingSettings(context).operationalEnabled)
        val salva = marca.getString("arquivo", null)
        assertNotNull("a marca durável precisa ficar após desligar o robô e fechar o banco", salva)
        assertEquals(salva, BancoDanificado.observar(context).value?.arquivo)
        assertNotNull(avisos.getNotification(RobotAlerts.DATA_DAMAGED_ID))
        assertTrue("a cópia do que voltou não sobra", nomesGuardados().isEmpty())
    }

    @Test fun `reabrirApp encerra o processo mesmo sem launchIntent`() {
        val aberturas = AtomicInteger(0)
        val encerramentos = AtomicInteger(0)
        BancoDanificado.resolverTelaInicial = { null }
        BancoDanificado.encerrarProcesso = { encerramentos.incrementAndGet() }
        val wrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                aberturas.incrementAndGet()
            }
        }

        BancoDanificado.reabrirApp(wrapper)

        assertEquals(0, aberturas.get())
        assertEquals(1, encerramentos.get())
    }

    @Test fun `reabrirApp encerra o processo mesmo quando startActivity falha`() {
        val aberturas = AtomicInteger(0)
        val encerramentos = AtomicInteger(0)
        BancoDanificado.resolverTelaInicial = { ComponentName(context.packageName, "com.barberflow.app.MainActivity") }
        BancoDanificado.encerrarProcesso = { encerramentos.incrementAndGet() }
        val wrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                aberturas.incrementAndGet()
                throw SecurityException("background blocked")
            }
        }

        BancoDanificado.reabrirApp(wrapper)

        assertEquals(1, aberturas.get())
        assertEquals(1, encerramentos.get())
    }

    @Test fun `tirar com banco trocado em uso encerra o processo mesmo quando startActivity falha`() {
        val aberturas = AtomicInteger(0)
        val encerramentos = AtomicInteger(0)
        BancoDanificado.resolverTelaInicial = { ComponentName(context.packageName, "com.barberflow.app.MainActivity") }
        BancoDanificado.encerrarProcesso = { encerramentos.incrementAndGet() }
        val wrapper = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                aberturas.incrementAndGet()
                throw SecurityException("background blocked")
            }
        }

        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        assertTrue("a conexão em uso precisa estar aberta para ligar trocadoEmUso", conexao.isOpen)
        BancoDanificado.guardar(context, conexao)
        assertTrue(consultar(db).getOrThrow().isEmpty())
        val vista = requireNotNull(BancoDanificado.observar(context).value)

        BancoDanificado.tirar(wrapper, vista)

        assertEquals(1, aberturas.get())
        assertEquals(1, encerramentos.get())
        assertNull(marca.getString("arquivo", null))
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test fun `segundo aviso da mesma conexao nao leva o arquivo novo`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase

        BancoDanificado.guardar(context, conexao)
        val primeiro = nomesGuardados()
        assertTrue(consultar(db).getOrThrow().isEmpty())
        BancoDanificado.guardar(context, conexao)

        assertEquals(primeiro, nomesGuardados())
        assertTrue(principal.exists())
    }

    @Test fun `aviso atrasado da conexao velha em outro involucro nao leva o arquivo novo`() {
        semear()
        lateinit var guarda: SupportSQLiteOpenHelper.Callback
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
            .openHelperFactory { c ->
                guarda = BancoDanificado.Guarda(c.context, c.name, c.callback)
                FrameworkSQLiteOpenHelperFactory().create(
                    SupportSQLiteOpenHelper.Configuration.builder(c.context).name(c.name).callback(guarda).build(),
                )
            }
            .build().also { aberto = it }
        val velha = db.openHelper.writableDatabase
        guarda.onCorruption(velha)
        val primeiro = nomesGuardados()
        assertTrue(consultar(db).getOrThrow().isEmpty())
        runBlocking { db.dao().saveClient(ClientEntity("cli-2", "Cliente Novo", "(11) 90000-1002")) }

        val outro = object : SupportSQLiteDatabase by velha {}
        assertFalse("a conexão velha já fechou", outro.isOpen)
        guarda.onCorruption(outro)

        assertEquals(primeiro, nomesGuardados())
        assertEquals(listOf("Cliente Novo"), consultar(db).getOrThrow().map { it.name })
    }

    @Test fun `escolha que nao grava no disco pode ser repetida`() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        semear()
        estragarCabecalho()
        assertTrue(consultar(abrir()).getOrThrow().isEmpty())
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val disco = BrokenDisk(marca)
        disco.breakIt()

        assertFalse("sem gravar, tirar devolve false", BancoDanificado.tirar(context, vista))
        assertEquals("sem gravar, a tela continua", vista, BancoDanificado.observar(context).value)

        disco.heal()
        assertTrue("a segunda tentativa devolve true", BancoDanificado.tirar(context, vista))
        assertNull("a segunda tentativa tem de valer", BancoDanificado.observar(context).value)
        assertNull(marca.getString("arquivo", null))
    }

    @Test fun `terceira corrupcao mantem so os dois conjuntos mais novos`() {
        val vistos = mutableListOf<String>()
        repeat(3) {
            semear()
            estragarCabecalho()
            val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
                .openHelperFactory(BancoDanificado.fabrica).build()
            assertTrue(consultar(db).getOrThrow().isEmpty())
            db.close()
            vistos += marca.getString("arquivo", "")!!
            principal.delete()
            Thread.sleep(5)
        }

        assertEquals(vistos.takeLast(2), nomesGuardados())
    }

    @Test fun `na poda fica o conjunto maior, que e o que tem os dados`() {
        plantarGuardado("barber-flow.db.danificado-1000").writeBytes(ByteArray(3_000_000))
        plantarGuardado("barber-flow.db.danificado-2000")
        semear()
        estragarCabecalho()

        assertTrue(consultar(abrir()).getOrThrow().isEmpty())

        assertEquals(setOf("barber-flow.db.danificado-1000", marca.getString("arquivo", "")!!), nomesGuardados().toSet())
    }

    @Test fun `o dono e avisado mesmo com o app fechado e o aviso sai quando ele escolhe`() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val avisos = shadowOf(context.getSystemService(NotificationManager::class.java))
        semear()
        estragarCabecalho()

        consultar(abrir()).getOrThrow()

        val aviso = requireNotNull(avisos.getNotification(RobotAlerts.DATA_DAMAGED_ID))
        assertEquals("Os dados deste celular se danificaram", aviso.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("canal que toca", RobotAlerts.CHANNEL_PARADO, aviso.channelId)

        BancoDanificado.reabrirApp = {}
        BancoDanificado.tirar(context, requireNotNull(BancoDanificado.observar(context).value))
        assertNull(avisos.getNotification(RobotAlerts.DATA_DAMAGED_ID))
    }

    @Test fun `banco em memoria segue o comportamento de sempre`() {
        var recebido = false
        val helper = BancoDanificado.fabrica.create(
            SupportSQLiteOpenHelper.Configuration.builder(context).callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) { recebido = true }
            }).build(),
        )
        helper.writableDatabase

        assertTrue(recebido)
        assertTrue(marca.all.isEmpty())
        helper.close()
    }

    private fun plantarGuardado(nome: String) = File(principal.parentFile, nome).apply { parentFile!!.mkdirs(); writeText("antigo") }

    @Test fun `apagar tudo leva os arquivos guardados`() = runBlocking {
        val db = abrir()
        db.dao().saveClient(ClientEntity("cli-1", "Cliente Inventado", "(11) 90000-1001"))
        plantarGuardado("barber-flow.db.danificado-1000")
        plantarGuardado("barber-flow.db.danificado-1000-wal")

        LocalDataTransfer(db).erase(context)

        assertTrue(nomesGuardados().isEmpty())
        assertTrue(consultar(db).getOrThrow().isEmpty())
    }

    @Test fun `apagar tudo nao leva o que nasceu durante a propria limpeza`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor()
        try {
            plantarGuardado("barber-flow.db.danificado-1000")
            // O executor de transação roda depois de a limpeza começar: é o "nasceu no meio".
            val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
                .setQueryExecutor(executor)
                .setTransactionExecutor { tarefa -> plantarGuardado("barber-flow.db.danificado-2000"); executor.execute(tarefa) }
                .build().also { aberto = it }

            LocalDataTransfer(db).erase(context)

            assertEquals(listOf("barber-flow.db.danificado-2000"), nomesGuardados())
            assertFalse(File(principal.parentFile, "barber-flow.db.danificado-1000").exists())
        } finally {
            runCatching { aberto?.close() }
            aberto = null
            executor.shutdownNow()
        }
    }

    @Test fun `prepararRecuperacao conclui guarda pendente com destino ocupado e atualiza a marca`() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        semear()
        val estragado = estragarCabecalho()
        BancoDanificado.renomear = { _, para ->
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }
        val db = abrir()
        assertTrue(consultar(db).exceptionOrNull() is SQLiteException)
        val vistaOriginal = requireNotNull(BancoDanificado.observar(context).value)
        // Garante um -wal residual preso ao lado do arquivo corrompido (como em falha parcial de mover).
        val wal = File(principal.path + "-wal").apply { writeText("wal-residual") }
        assertTrue(marca.getBoolean("mover_falhou", false))
        assertTrue(principal.exists())
        assertTrue(wal.exists())

        BancoDanificado.renomear = renomearOriginal
        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vistaOriginal)

        assertTrue("precisou escolher novo nome livre", vistaAtual != vistaOriginal)
        assertEquals(vistaAtual, BancoDanificado.observar(context).value)
        assertFalse(marca.getBoolean("mover_falhou", false))
        assertFalse(principal.exists())
        assertFalse(wal.exists())
        assertArrayEquals(estragado, File(principal.parentFile, vistaAtual.arquivo).readBytes())
        assertFalse("marca antiga nao apaga a marca atualizada", BancoDanificado.tirar(context, vistaOriginal))
        assertTrue("marca atualizada sai ao concluir", BancoDanificado.tirar(context, vistaAtual))
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test fun `prepararRecuperacao nao toca em banco saudavel cuja marca ja foi guardada`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        assertTrue(consultar(db).getOrThrow().isEmpty())
        runBlocking { db.dao().saveClient(ClientEntity("novo", "Cliente Novo", "(11) 90000-9999")) }
        val vista = requireNotNull(BancoDanificado.observar(context).value)

        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)

        assertEquals(vista, vistaAtual)
        assertEquals(listOf("Cliente Novo"), consultar(db).getOrThrow().map { it.name })
    }

    @Test fun `prepararRecuperacao move lados orfaos sem principal`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        assertTrue(consultar(db).getOrThrow().isEmpty())
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        db.openHelper.close()
        principal.delete()
        val walOrfao = File(principal.path + "-wal").apply { writeText("wal-orfao") }
        val shmOrfao = File(principal.path + "-shm").apply { writeText("shm-orfao") }

        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)

        assertEquals(vista, vistaAtual)
        assertFalse(walOrfao.exists())
        assertFalse(shmOrfao.exists())
        assertTrue(nomesGuardados().any { it.endsWith("-wal") })
        assertTrue(nomesGuardados().any { it.endsWith("-shm") })
    }

    @Test fun `prepararRecuperacao move lados orfaos para novo destino quando colide, atualiza marca e poda`() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        val antigo = plantarGuardado("barber-flow.db.danificado-1000").apply { writeText("pequeno") }
        semear()
        estragarCabecalho()
        val db = abrir()
        assertTrue(consultar(db).getOrThrow().isEmpty())
        val vistaOriginal = requireNotNull(BancoDanificado.observar(context).value)
        assertTrue(File(principal.parentFile, vistaOriginal.arquivo).length() > antigo.length())
        db.openHelper.close()
        principal.delete()
        val colisao = File(principal.parentFile, vistaOriginal.arquivo + "-wal").apply { writeText("wal-ja-guardado") }
        val walOrfao = File(principal.path + "-wal").apply { writeText("wal-orfao") }
        val shmOrfao = File(principal.path + "-shm").apply { writeText("shm-orfao") }
        marca.edit().putBoolean("mover_falhou", true).commit()

        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vistaOriginal)

        assertTrue("precisou escolher novo nome livre", vistaAtual != vistaOriginal)
        assertEquals(vistaAtual, BancoDanificado.observar(context).value)
        assertEquals(vistaAtual.hora, marca.getLong("hora", 0L))
        assertEquals(vistaAtual.arquivo, marca.getString("arquivo", null))
        assertFalse(marca.getBoolean("mover_falhou", false))
        assertFalse(walOrfao.exists())
        assertFalse(shmOrfao.exists())
        assertEquals("wal-orfao", File(principal.parentFile, vistaAtual.arquivo + "-wal").readText())
        assertEquals("shm-orfao", File(principal.parentFile, vistaAtual.arquivo + "-shm").readText())
        assertEquals("wal-ja-guardado", colisao.readText())
        assertFalse("conjunto antigo menor deve ser podado", antigo.exists())
        val conjuntos = nomesGuardados()
            .map { it.removePrefix("barber-flow.db.danificado-").substringBefore('-') }
            .toSet()
        assertEquals(setOf(vistaOriginal.hora.toString(), vistaAtual.hora.toString()), conjuntos)
        assertFalse("marca antiga nao apaga a marca atualizada", BancoDanificado.tirar(context, vistaOriginal))
        assertTrue("marca atualizada sai ao concluir", BancoDanificado.tirar(context, vistaAtual))
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test fun `prepararRecuperacao em lados orfaos com colisao reverte para vista se mover falhar`() {
        semear()
        estragarCabecalho()
        val db = abrir()
        assertTrue(consultar(db).getOrThrow().isEmpty())
        val vistaOriginal = requireNotNull(BancoDanificado.observar(context).value)
        db.openHelper.close()
        principal.delete()
        val colisao = File(principal.parentFile, vistaOriginal.arquivo + "-wal").apply { writeText("wal-ja-guardado") }
        val walOrfao = File(principal.path + "-wal").apply { writeText("wal-orfao") }
        BancoDanificado.renomear = { _, para ->
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }

        val tentativa = runCatching { BancoDanificado.prepararRecuperacao(context, db, vistaOriginal) }

        assertTrue(tentativa.exceptionOrNull() is SQLiteException)
        assertEquals(vistaOriginal, BancoDanificado.observar(context).value)
        assertEquals(vistaOriginal.hora, marca.getLong("hora", 0L))
        assertEquals(vistaOriginal.arquivo, marca.getString("arquivo", null))
        assertTrue(marca.getBoolean("mover_falhou", false))
        assertEquals("wal-orfao", walOrfao.readText())
        assertEquals("wal-ja-guardado", colisao.readText())
    }

    @Test fun `prepararRecuperacao mantem vista original quando mover falha de novo com destino ocupado`() {
        semear()
        val estragado = estragarCabecalho()
        BancoDanificado.renomear = { _, para ->
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }
        val db = abrir()
        assertTrue(consultar(db).exceptionOrNull() is SQLiteException)
        val vistaOriginal = requireNotNull(BancoDanificado.observar(context).value)

        val tentativa = runCatching { BancoDanificado.prepararRecuperacao(context, db, vistaOriginal) }

        assertTrue(tentativa.exceptionOrNull() is SQLiteException)
        assertEquals(vistaOriginal, BancoDanificado.observar(context).value)
        assertEquals(vistaOriginal.arquivo, marca.getString("arquivo", null))
        assertTrue(marca.getBoolean("mover_falhou", false))
        assertArrayEquals(estragado, principal.readBytes())
    }

    @Test fun `prepararRecuperacao mantem danoAtual em estado quando falha no mover e no rollback de gravar`() {
        semear()
        val estragado = estragarCabecalho()
        BancoDanificado.renomear = { _, para ->
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }
        val db = abrir()
        assertTrue(consultar(db).exceptionOrNull() is SQLiteException)
        val vistaOriginal = requireNotNull(BancoDanificado.observar(context).value)

        val disco = BrokenDisk(marca)
        var discoQuebrado = false
        BancoDanificado.renomear = { _, para ->
            if (!discoQuebrado) {
                discoQuebrado = true
                // Nesse ponto danoAtual já foi gravado em disco com mover_falhou = true; o rollback seguinte falha.
                disco.breakIt()
            }
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }
        val tentativa = try {
            runCatching { BancoDanificado.prepararRecuperacao(context, db, vistaOriginal) }
        } finally {
            disco.heal()
        }

        assertTrue(tentativa.exceptionOrNull() is SQLiteException)
        assertTrue("renomear deveria ter disparado a quebra do disco", discoQuebrado)
        val danoDisco = DanoNoBanco(marca.getLong("hora", 0L), requireNotNull(marca.getString("arquivo", null)))
        assertTrue("disco deve continuar em danoAtual, diferente de vistaOriginal", danoDisco != vistaOriginal)
        assertEquals("estado em memória deve permanecer alinhado ao disco", danoDisco, BancoDanificado.observar(context).value)
        assertTrue(marca.getBoolean("mover_falhou", false))
        assertArrayEquals(estragado, principal.readBytes())
    }

    @Test fun `prepararRecuperacao fecha openHelper antes do retorno antecipado para nao gravar no arquivo danificado renomeado`() {
        var reabriu = false
        BancoDanificado.reabrirApp = { reabriu = true }
        semear()
        val db = abrir()
        assertEquals(1, consultar(db).getOrThrow().size)
        assertTrue(db.isOpen)
        val hora = System.currentTimeMillis()
        val destino = File(principal.path + ".danificado-$hora")
        // Move principal e eventuais lados enquanto o handle segue aberto (POSIX), simulando inode antigo ainda em uso.
        val ladosMovidos = listOf("", "-wal", "-shm", "-journal").filter { lado ->
            val origem = File(principal.path + lado)
            origem.exists() && origem.renameTo(File(destino.path + lado))
        }
        assertTrue("principal deve ter sido movido para o arquivo danificado", "" in ladosMovidos)
        assertFalse(principal.exists())
        assertTrue(listOf("-wal", "-shm", "-journal").none { File(principal.path + it).exists() })
        assertTrue(destino.isFile)
        assertTrue(marca.edit().clear().putLong("hora", hora).putString("arquivo", destino.name).putBoolean("mover_falhou", false).commit())
        val vista = DanoNoBanco(hora, destino.name)
        assertEquals(vista, BancoDanificado.observar(context).value)

        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)

        assertEquals(vista, vistaAtual)
        assertFalse("prepararRecuperacao deve fechar openHelper antes do retorno antecipado", db.isOpen)
        val bytesGuardadosAposFechar = ladosMovidos.associateWith { lado -> File(destino.path + lado).takeIf { it.exists() }?.readBytes() }

        runBlocking { db.dao().saveClient(ClientEntity("restaurado", "Cliente Restaurado", "(11) 92222-3333")) }

        assertTrue("gravacao apos recuperar deve criar um novo arquivo principal", principal.exists())
        assertEquals(listOf("Cliente Restaurado"), consultar(db).getOrThrow().map { it.name })
        for (lado in ladosMovidos) {
            assertArrayEquals(
                "dados restaurados nao podem ser gravados no arquivo .danificado$lado renomeado",
                bytesGuardadosAposFechar[lado],
                File(destino.path + lado).takeIf { it.exists() }?.readBytes(),
            )
        }
        assertTrue("marca deve sair apos recuperar", BancoDanificado.tirar(context, vistaAtual))
        assertTrue("fechar openHelper deve ligar trocadoEmUso para reiniciar com InvalidationTracker limpo", reabriu)
    }

    @Test(timeout = 30_000)
    fun `tirar mantem estado durante reabrirApp, solta trava e zera ao retornar`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        assertTrue("a conexão em uso precisa estar aberta para ligar trocadoEmUso", conexao.isOpen)
        BancoDanificado.guardar(context, conexao)
        assertTrue(consultar(db).getOrThrow().isEmpty())
        val vista = requireNotNull(BancoDanificado.observar(context).value)

        val reabriu = AtomicInteger(0)
        val probeConcluiu = AtomicBoolean(false)
        val valorNaOutraThread = AtomicReference<DanoNoBanco?>(vista)
        val recuperacaoNaOutraThread = AtomicReference<DanoNoBanco?>(vista)
        val erroNaOutraThread = AtomicReference<Throwable?>(null)
        BancoDanificado.reabrirApp = {
            reabriu.incrementAndGet()
            val probe = Thread {
                try {
                    valorNaOutraThread.set(BancoDanificado.observar(context).value)
                    // Adquire BancoDanificado.trava de fato (observar() sai no fast-path apos inicializado).
                    recuperacaoNaOutraThread.set(BancoDanificado.recuperacaoEmCurso(context))
                    probeConcluiu.set(true)
                } catch (t: Throwable) {
                    erroNaOutraThread.set(t)
                }
            }
            probe.isDaemon = true
            probe.start()
            probe.join(2_000L)
        }

        assertTrue(BancoDanificado.tirar(context, vista))

        assertEquals(1, reabriu.get())
        assertNull(erroNaOutraThread.get())
        assertTrue("recuperacaoEmCurso(context) em outra thread nao pode bloquear esperando trava durante reabrirApp", probeConcluiu.get())
        assertNull("marca ja foi limpa antes de reabrirApp executar", recuperacaoNaOutraThread.get())
        assertEquals("estado deve permanecer preenchido durante reabrirApp", vista, valorNaOutraThread.get())
        assertNull(marca.getString("arquivo", null))
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test fun `gravar faz rollback sincrono com commit quando disco falha e heal preserva a marca`() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        semear()
        estragarCabecalho()
        assertTrue(consultar(abrir()).getOrThrow().isEmpty())
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val realContext = context
        val commitCalls = AtomicInteger(0)
        val applyCalls = AtomicInteger(0)
        val spyContext = object : ContextWrapper(realContext) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = realContext.getSharedPreferences(name, mode)
                if (name != "banco_danificado") return delegate
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { editor.putLong(key, value) }
                            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { editor.putString(key, value) }
                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }
                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { editor.putInt(key, value) }
                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { editor.putFloat(key, value) }
                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }
                            override fun clear(): SharedPreferences.Editor = apply { editor.clear() }
                            override fun remove(key: String?): SharedPreferences.Editor = apply { editor.remove(key) }
                            override fun apply() {
                                applyCalls.incrementAndGet()
                                editor.apply()
                            }
                            override fun commit(): Boolean {
                                commitCalls.incrementAndGet()
                                return editor.commit()
                            }
                        }
                    }
                }
            }
        }
        val disco = BrokenDisk(marca)
        disco.breakIt()

        val resultado = try {
            BancoDanificado.tirar(spyContext, vista)
        } finally {
            disco.heal()
        }

        assertFalse("sem gravar, tirar devolve false", resultado)
        assertEquals("rollback em gravar nao pode usar apply assincrono", 0, applyCalls.get())
        assertEquals("gravar faz commit da tentativa e commit sincrono do rollback", 2, commitCalls.get())
        assertEquals("apos heal, a marca original permanece na memoria", vista.arquivo, marca.getString("arquivo", null))
        assertTrue("apos heal, a marca original permanece no disco", sharedPrefsDiskText(marca).contains(vista.arquivo))
        assertEquals(vista, BancoDanificado.observar(context).value)
        assertTrue("apos heal, a segunda tentativa limpa a marca", BancoDanificado.tirar(context, vista))
        assertNull(marca.getString("arquivo", null))
        assertNull(BancoDanificado.observar(context).value)
        assertFalse("apos segunda tentativa, a marca sai do disco", sharedPrefsDiskText(marca).contains(vista.arquivo))
    }
}
