package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.BrokenDisk
import com.barberflow.app.ui.FreshSandboxRunner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Cobertura contra deadlock AB-BA e perda de `trocadoEmUso` em `BancoDanificado.prepararRecuperacao` (0.5.107). */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class BancoDanificadoDeadlock05107Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val bancosExtras = mutableListOf<AppDatabase>()
    private val helpersExtras = mutableListOf<SupportSQLiteOpenHelper>()

    private val renomearOriginal = BancoDanificado.renomear
    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso
    private val resolverOriginal = BancoDanificado.resolverTelaInicial

    @Before
    fun preparar() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
    }

    @After
    fun encerrar() {
        bancosExtras.forEach { runCatching { it.close() } }
        bancosExtras.clear()
        helpersExtras.forEach { runCatching { it.close() } }
        helpersExtras.clear()
        BancoDanificado.renomear = renomearOriginal
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        BancoDanificado.resolverTelaInicial = resolverOriginal
    }

    private fun abrir(): AppDatabase = AppDatabase.open(context).also { bancosExtras += it }

    private fun abrirComCloseInterceptado(aoFechar: (SupportSQLiteOpenHelper) -> Unit): AppDatabase {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
            .openHelperFactory { config ->
                val delegate = BancoDanificado.fabrica.create(config)
                object : SupportSQLiteOpenHelper by delegate {
                    override fun close() {
                        aoFechar(delegate)
                    }
                }
            }
            .build()
        bancosExtras += db
        return db
    }

    private fun abrirHelperAuxiliar(nome: String): SupportSQLiteOpenHelper {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(nome)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(1) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    },
                )
                .build(),
        )
        helpersExtras += helper
        return helper
    }

    private fun semear() = runBlocking {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db").build()
        try {
            db.dao().saveClient(ClientEntity("cli-1", "Cliente Inventado", "(11) 90000-1001"))
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        } finally {
            db.close()
        }
    }

    private fun gravarMarca(dano: DanoNoBanco, moverFalhou: Boolean = false) {
        val ok = marca.edit().clear()
            .putLong("hora", dano.hora)
            .putString("arquivo", dano.arquivo)
            .apply {
                if (moverFalhou) putBoolean("mover_falhou", true)
            }
            .commit()
        assertTrue("falha ao plantar marca de teste", ok)
    }

    private fun nomesGuardados(): List<String> =
        principal.parentFile?.listFiles { f -> f.name.startsWith("barber-flow.db.danificado-") }.orEmpty().map { it.name }.sorted()

    @Test(timeout = 10_000L)
    fun `prepararRecuperacao solta trava antes de close em pendentePrincipal`() {
        semear()
        val outroHelper = abrirHelperAuxiliar("outro-corrompido.db")
        val outroConn = outroHelper.writableDatabase
        assertTrue(outroConn.isOpen)

        val armado = AtomicBoolean(false)
        val closeChamadas = AtomicInteger(0)
        val guardarSemDeadlock = AtomicBoolean(false)
        val guardarErro = AtomicReference<Throwable?>(null)
        val threadGuardar = AtomicReference<Thread?>(null)

        val db = abrirComCloseInterceptado { delegate ->
            if (armado.compareAndSet(true, false)) {
                closeChamadas.incrementAndGet()
                val concluido = CountDownLatch(1)
                val worker = Thread({
                    try {
                        BancoDanificado.guardar(context, outroConn)
                    } catch (erro: Throwable) {
                        guardarErro.set(erro)
                    } finally {
                        concluido.countDown()
                    }
                }, "teste-guardar-pendente-close").apply { isDaemon = true }
                threadGuardar.set(worker)
                worker.start()
                guardarSemDeadlock.set(concluido.await(3, TimeUnit.SECONDS))
            }
            delegate.close()
        }
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)
        assertTrue("conexao precisa estar aberta antes de prepararRecuperacao", db.isOpen)

        val vistaOriginal = DanoNoBanco(1_000L, "barber-flow.db.danificado-1000")
        gravarMarca(vistaOriginal, moverFalhou = true)
        assertEquals(vistaOriginal, BancoDanificado.observar(context).value)
        armado.set(true)

        val retorno = try {
            BancoDanificado.prepararRecuperacao(context, db, vistaOriginal)
        } finally {
            threadGuardar.get()?.join(2_000L)
        }

        assertEquals(1, closeChamadas.get())
        assertNull("guardar em outra thread nao pode falhar", guardarErro.get())
        assertTrue(
            "guardar em outra thread deve concluir dentro de openHelper.close sem deadlock AB-BA",
            guardarSemDeadlock.get(),
        )
        assertFalse("thread de guardar nao pode permanecer bloqueada", threadGuardar.get()?.isAlive == true)
        assertFalse("openHelper deve estar fechado apos prepararRecuperacao", db.isOpen)
        val vistaNova = requireNotNull(BancoDanificado.observar(context).value)
        assertNotEquals(vistaOriginal, vistaNova)
        assertTrue(vistaNova.arquivo.startsWith("outro-corrompido.db.danificado-"))
        assertEquals("ao revalidar ler(context) != vista deve devolver vista sem sobrescrever dano novo", vistaOriginal, retorno)
        assertEquals(vistaNova.arquivo, marca.getString("arquivo", null))
        assertTrue("nao pode mover principal depois que a marca ativa mudou", principal.exists())
    }

    @Test(timeout = 10_000L)
    fun `prepararRecuperacao solta trava antes de close no retorno antecipado`() {
        semear()
        val outroHelper = abrirHelperAuxiliar("outro-antecipado.db")
        val outroConn = outroHelper.writableDatabase
        assertTrue(outroConn.isOpen)

        val armado = AtomicBoolean(false)
        val closeChamadas = AtomicInteger(0)
        val guardarSemDeadlock = AtomicBoolean(false)
        val guardarErro = AtomicReference<Throwable?>(null)
        val threadGuardar = AtomicReference<Thread?>(null)

        val db = abrirComCloseInterceptado { delegate ->
            if (armado.compareAndSet(true, false)) {
                closeChamadas.incrementAndGet()
                val concluido = CountDownLatch(1)
                val worker = Thread({
                    try {
                        BancoDanificado.guardar(context, outroConn)
                    } catch (erro: Throwable) {
                        guardarErro.set(erro)
                    } finally {
                        concluido.countDown()
                    }
                }, "teste-guardar-antecipado-close").apply { isDaemon = true }
                threadGuardar.set(worker)
                worker.start()
                guardarSemDeadlock.set(concluido.await(3, TimeUnit.SECONDS))
            }
            delegate.close()
        }
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)
        val conexao = db.openHelper.writableDatabase
        assertTrue("conexao em uso precisa estar aberta para ligar trocadoEmUso", conexao.isOpen)
        BancoDanificado.guardar(context, conexao)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        assertFalse(principal.exists())
        assertTrue(File(principal.parentFile, vista.arquivo).isFile)
        armado.set(true)

        val retorno = try {
            BancoDanificado.prepararRecuperacao(context, db, vista)
        } finally {
            threadGuardar.get()?.join(2_000L)
        }

        assertEquals(1, closeChamadas.get())
        assertNull("guardar em outra thread nao pode falhar", guardarErro.get())
        assertTrue(
            "guardar em outra thread deve concluir no close do retorno antecipado sem deadlock AB-BA",
            guardarSemDeadlock.get(),
        )
        assertFalse("thread de guardar nao pode permanecer bloqueada", threadGuardar.get()?.isAlive == true)
        assertEquals(vista, retorno)
        val vistaNova = requireNotNull(BancoDanificado.observar(context).value)
        assertNotEquals(vista, vistaNova)
        assertTrue(vistaNova.arquivo.startsWith("outro-antecipado.db.danificado-"))
        assertEquals(vistaNova.arquivo, marca.getString("arquivo", null))
    }

    @Test(timeout = 10_000L)
    fun `prepararRecuperacao em ladosOrfaos solta trava e revalida apos tirar`() {
        semear()
        val armado = AtomicBoolean(false)
        val closeChamadas = AtomicInteger(0)
        val tirarSemDeadlock = AtomicBoolean(false)
        val tirarResultado = AtomicBoolean(false)
        val tirarErro = AtomicReference<Throwable?>(null)
        val threadTirar = AtomicReference<Thread?>(null)
        val destinoOriginal = File(principal.parentFile, "barber-flow.db.danificado-3000")
        val vista = DanoNoBanco(3_000L, destinoOriginal.name)

        val db = abrirComCloseInterceptado { delegate ->
            if (armado.compareAndSet(true, false)) {
                closeChamadas.incrementAndGet()
                val concluido = CountDownLatch(1)
                val worker = Thread({
                    try {
                        tirarResultado.set(BancoDanificado.tirar(context, vista))
                    } catch (erro: Throwable) {
                        tirarErro.set(erro)
                    } finally {
                        concluido.countDown()
                    }
                }, "teste-tirar-orfaos-close").apply { isDaemon = true }
                threadTirar.set(worker)
                worker.start()
                tirarSemDeadlock.set(concluido.await(3, TimeUnit.SECONDS))
            }
            delegate.close()
        }
        db.openHelper.close()
        listOf("", "-wal", "-shm", "-journal").forEach { File(principal.path + it).delete() }
        assertFalse(principal.exists())
        destinoOriginal.writeText("ja-guardado")
        val walOrfao = File(principal.path + "-wal").apply { writeText("wal-orfao") }
        gravarMarca(vista, moverFalhou = false)
        assertEquals(vista, BancoDanificado.observar(context).value)
        armado.set(true)

        val retorno = try {
            BancoDanificado.prepararRecuperacao(context, db, vista)
        } finally {
            threadTirar.get()?.join(2_000L)
        }

        assertEquals(1, closeChamadas.get())
        assertNull("tirar em outra thread nao pode falhar", tirarErro.get())
        assertTrue("tirar em outra thread deve concluir dentro de openHelper.close sem deadlock", tirarSemDeadlock.get())
        assertTrue("tirar deve limpar a marca vista", tirarResultado.get())
        assertFalse("thread de tirar nao pode permanecer bloqueada", threadTirar.get()?.isAlive == true)
        assertEquals(vista, retorno)
        assertTrue("marca limpa por tirar nao pode ser regravada", marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
        assertTrue("wal orfao nao pode ser movido depois que tirar limpou a marca", walOrfao.exists())
        assertFalse(File(destinoOriginal.path + "-wal").exists())
    }

    @Test(timeout = 10_000L)
    fun `falha em mover apos close com db aberta mantem trocadoEmUso na retentativa`() {
        val reaberturas = AtomicInteger(0)
        BancoDanificado.reabrirApp = { reaberturas.incrementAndGet() }
        semear()
        val db = abrir()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)
        assertTrue("db precisa estar aberta antes da primeira tentativa", db.isOpen)

        val vista = DanoNoBanco(4_000L, "barber-flow.db.danificado-4000")
        gravarMarca(vista, moverFalhou = true)
        assertEquals(vista, BancoDanificado.observar(context).value)
        BancoDanificado.renomear = { _, para ->
            File(para, "ocupado").apply { parentFile!!.mkdirs() }.createNewFile()
            false
        }

        val primeira = runCatching { BancoDanificado.prepararRecuperacao(context, db, vista) }

        assertTrue("primeira tentativa deve falhar em mover", primeira.exceptionOrNull() is SQLiteException)
        assertFalse("db.openHelper.close() ja rodou antes de mover falhar", db.isOpen)
        assertTrue("principal continua no lugar apos falha de mover", principal.exists())

        BancoDanificado.renomear = renomearOriginal
        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)

        assertNotEquals(vista, vistaAtual)
        assertFalse(principal.exists())
        assertTrue(File(principal.parentFile, vistaAtual.arquivo).isFile)
        assertTrue("segunda tentativa deve concluir e permitir tirar a marca", BancoDanificado.tirar(context, vistaAtual))
        assertEquals(
            "trocadoEmUso deve ficar true apos close com db aberta mesmo quando mover falha",
            1,
            reaberturas.get(),
        )
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test(timeout = 10_000L)
    fun `falha em gravar apos close com db aberta mantem trocadoEmUso na retentativa`() {
        val reaberturas = AtomicInteger(0)
        BancoDanificado.reabrirApp = { reaberturas.incrementAndGet() }
        semear()
        val db = abrir()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)
        assertTrue("db precisa estar aberta antes da primeira tentativa", db.isOpen)

        val destinoOriginal = File(principal.parentFile, "barber-flow.db.danificado-5000").apply {
            writeText("ocupado")
        }
        val vista = DanoNoBanco(5_000L, destinoOriginal.name)
        gravarMarca(vista, moverFalhou = true)
        assertEquals(vista, BancoDanificado.observar(context).value)

        val disco = BrokenDisk(marca)
        disco.breakIt()
        val primeira = try {
            runCatching { BancoDanificado.prepararRecuperacao(context, db, vista) }
        } finally {
            disco.heal()
        }

        assertTrue("primeira tentativa deve falhar em gravar", primeira.exceptionOrNull() is SQLiteException)
        assertFalse("db.openHelper.close() ja rodou antes de gravar falhar", db.isOpen)
        assertTrue("principal continua intacto apos falha de gravar", principal.exists())

        val vistaAtual = BancoDanificado.prepararRecuperacao(context, db, vista)

        assertNotEquals(vista, vistaAtual)
        assertFalse(principal.exists())
        assertTrue(File(principal.parentFile, vistaAtual.arquivo).isFile)
        assertTrue("segunda tentativa deve concluir e permitir tirar a marca", BancoDanificado.tirar(context, vistaAtual))
        assertEquals(
            "trocadoEmUso deve ficar true apos close com db aberta mesmo quando gravar falha",
            1,
            reaberturas.get(),
        )
        assertNull(BancoDanificado.observar(context).value)
    }

    @Test(timeout = 10_000L)
    fun `prepararRecuperacao concorrente nao sobrescreve marca nem cria backup vazio`() {
        semear()
        val entrouClose1 = CountDownLatch(1)
        val liberarClose1 = CountDownLatch(1)
        val armado = AtomicBoolean(false)
        val db1 = abrirComCloseInterceptado { delegate ->
            if (armado.compareAndSet(true, false)) {
                entrouClose1.countDown()
                check(liberarClose1.await(3, TimeUnit.SECONDS)) { "timeout liberando close da thread 1" }
            }
            delegate.close()
        }
        val db2 = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
            .openHelperFactory(BancoDanificado.fabrica)
            .build()
            .also { bancosExtras += it }

        val vista = DanoNoBanco(6_000L, "barber-flow.db.danificado-6000")
        gravarMarca(vista, moverFalhou = true)
        assertEquals(vista, BancoDanificado.observar(context).value)
        armado.set(true)

        val retorno1 = AtomicReference<DanoNoBanco?>(null)
        val erro1 = AtomicReference<Throwable?>(null)
        val thread1 = Thread({
            try {
                retorno1.set(BancoDanificado.prepararRecuperacao(context, db1, vista))
            } catch (erro: Throwable) {
                erro1.set(erro)
            }
        }, "teste-preparar-concorrente").apply { isDaemon = true }

        try {
            thread1.start()
            assertTrue("thread 1 deve entrar em openHelper.close()", entrouClose1.await(3, TimeUnit.SECONDS))

            val retorno2 = BancoDanificado.prepararRecuperacao(context, db2, vista)

            assertEquals(vista, retorno2)
            assertFalse(principal.exists())
            assertFalse(marca.getBoolean("mover_falhou", false))
            val backup = File(principal.parentFile, vista.arquivo)
            assertTrue("backup original deve ter sido movido pela thread 2", backup.isFile && backup.length() > 0L)
        } finally {
            liberarClose1.countDown()
            thread1.join(3_000L)
        }

        assertFalse("thread 1 nao pode permanecer bloqueada", thread1.isAlive)
        assertNull("thread 1 nao pode falhar ao reavaliar estado", erro1.get())
        assertEquals(vista, retorno1.get())
        assertEquals(vista, BancoDanificado.observar(context).value)
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertTrue(
            "reavaliacao sob trava nao pode criar backup vazio duplicado",
            nomesGuardados().all { it.startsWith(vista.arquivo) },
        )
        assertTrue(File(principal.parentFile, vista.arquivo).length() > 0L)
    }
}
