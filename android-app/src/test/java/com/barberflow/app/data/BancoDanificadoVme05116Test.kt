package com.barberflow.app.data

import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.messaging.MessagingSettings
import com.barberflow.app.ui.FreshSandboxRunner
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regressão do lote 0.5.116: [BancoDanificado] propaga [VirtualMachineError] e
 * [CancellationException] em `reabrirApp`, `tirar`, `prepararRecuperacao`, `guardar`
 * e `mover`, mantendo `estado.value` e `mover_falhou` coerentes com o disco e
 * preservando o comportamento de melhor esforço para falhas comuns.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class BancoDanificadoVme05116Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val principal: File get() = context.getDatabasePath("barber-flow.db")
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val bancosExtras = mutableListOf<AppDatabase>()

    private val onOpenHelperClose = AtomicReference<((SupportSQLiteOpenHelper) -> Unit)?>(null)
    private val onDbIsOpen = AtomicReference<((SupportSQLiteDatabase) -> Boolean)?>(null)
    private val onDbClose = AtomicReference<((SupportSQLiteDatabase) -> Unit)?>(null)

    private val renomearOriginal = BancoDanificado.renomear
    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso
    private val resolverOriginal = BancoDanificado.resolverTelaInicial

    @Before
    fun preparar() {
        onOpenHelperClose.set(null)
        onDbIsOpen.set(null)
        onDbClose.set(null)
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
    }

    @After
    fun encerrar() {
        onOpenHelperClose.set(null)
        onDbIsOpen.set(null)
        onDbClose.set(null)
        bancosExtras.forEach { runCatching { it.close() } }
        bancosExtras.clear()
        BancoDanificado.renomear = renomearOriginal
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        BancoDanificado.resolverTelaInicial = resolverOriginal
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

    private fun abrir(): AppDatabase = AppDatabase.open(context).also { bancosExtras += it }

    private fun abrirComHooks(): AppDatabase {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "barber-flow.db")
            .openHelperFactory { config ->
                val lock = Any()
                val wrappedByRaw = WeakHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>()
                fun wrapped(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
                    wrappedByRaw.getOrPut(raw) { wrapDatabase(raw) }
                }
                val originalCallback = config.callback
                val wrappedCallback = object : SupportSQLiteOpenHelper.Callback(originalCallback.version) {
                    override fun onConfigure(db: SupportSQLiteDatabase) {
                        originalCallback.onConfigure(db)
                    }

                    override fun onCreate(db: SupportSQLiteDatabase) {
                        originalCallback.onCreate(db)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        originalCallback.onUpgrade(db, oldVersion, newVersion)
                    }

                    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        originalCallback.onDowngrade(db, oldVersion, newVersion)
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        // RoomDatabase.mDatabase é atribuído dentro de onOpen: envolver aqui garante que db.isOpen passe pelo proxy.
                        originalCallback.onOpen(wrapped(db))
                    }

                    override fun onCorruption(db: SupportSQLiteDatabase) {
                        originalCallback.onCorruption(db)
                    }
                }
                val wrappedConfig = SupportSQLiteOpenHelper.Configuration.builder(config.context)
                    .name(config.name)
                    .callback(wrappedCallback)
                    .noBackupDirectory(config.useNoBackupDirectory)
                    .allowDataLossOnRecovery(config.allowDataLossOnRecovery)
                    .build()
                val delegate = BancoDanificado.fabrica.create(wrappedConfig)
                wrapHelper(delegate, ::wrapped)
            }
            .build()
        bancosExtras += db
        return db
    }

    private fun wrapHelper(
        delegate: SupportSQLiteOpenHelper,
        wrapped: (SupportSQLiteDatabase) -> SupportSQLiteDatabase,
    ): SupportSQLiteOpenHelper {
        return object : SupportSQLiteOpenHelper by delegate {
            override val writableDatabase: SupportSQLiteDatabase
                get() = wrapped(delegate.writableDatabase)

            override val readableDatabase: SupportSQLiteDatabase
                get() = wrapped(delegate.readableDatabase)

            override fun close() {
                val hook = onOpenHelperClose.get()
                if (hook != null) {
                    hook(delegate)
                } else {
                    delegate.close()
                }
            }
        }
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "isOpen" -> {
                    val hook = onDbIsOpen.get()
                    if (hook != null) hook(delegate) else delegate.isOpen
                }
                "close" -> {
                    val hook = onDbClose.get()
                    if (hook != null) {
                        hook(delegate)
                        null
                    } else {
                        invokeTarget(delegate, method, args)
                    }
                }
                "toString" -> "BancoDanificado05116Database"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteDatabase

    private fun invokeTarget(target: Any, method: Method, args: Array<out Any?>?): Any? = try {
        if (args == null) method.invoke(target) else method.invoke(target, *args)
    } catch (error: InvocationTargetException) {
        throw error.targetException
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

    @Test(timeout = 30_000)
    fun `reabrirApp padrao propaga OutOfMemoryError e CancellationException e encerra processo`() {
        val encerramentos = AtomicInteger(0)
        BancoDanificado.encerrarProcesso = { encerramentos.incrementAndGet() }

        val boom = OutOfMemoryError("oom resolver tela")
        BancoDanificado.resolverTelaInicial = { throw boom }
        val caughtOom = try {
            reabrirOriginal(context)
            fail("esperava OutOfMemoryError")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }
        assertSame(boom, caughtOom)
        assertEquals(1, encerramentos.get())

        val cancel = CancellationException("cancel resolver tela")
        BancoDanificado.resolverTelaInicial = { throw cancel }
        val caughtCancel = try {
            reabrirOriginal(context)
            fail("esperava CancellationException")
            error("inalcancavel")
        } catch (error: CancellationException) {
            error
        }
        assertSame(cancel, caughtCancel)
        assertEquals(2, encerramentos.get())

        BancoDanificado.resolverTelaInicial = { throw IllegalStateException("falha comum") }
        reabrirOriginal(context)
        assertEquals(3, encerramentos.get())
    }

    @Test(timeout = 30_000)
    fun `prepararRecuperacao propaga OutOfMemoryError em openHelper close sem mover arquivos`() {
        semear()
        val db = abrirComHooks()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)
        val vista = DanoNoBanco(51_161L, "barber-flow.db.danificado-51161")
        gravarMarca(vista, moverFalhou = true)
        val boom = OutOfMemoryError("oom openHelper close")
        onOpenHelperClose.set { throw boom }

        val caught = try {
            BancoDanificado.prepararRecuperacao(context, db, vista)
            fail("esperava OutOfMemoryError")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertTrue(marca.getBoolean("mover_falhou", false))
    }

    @Test(timeout = 30_000)
    fun `prepararRecuperacao propaga CancellationException em openHelper close sem mover arquivos`() {
        semear()
        val db = abrirComHooks()
        assertEquals(1, runBlocking { db.dao().clients().first() }.size)
        val vista = DanoNoBanco(51_162L, "barber-flow.db.danificado-51162")
        gravarMarca(vista, moverFalhou = true)
        val cancel = CancellationException("cancel openHelper close")
        onOpenHelperClose.set { throw cancel }

        val caught = try {
            BancoDanificado.prepararRecuperacao(context, db, vista)
            fail("esperava CancellationException")
            error("inalcancavel")
        } catch (error: CancellationException) {
            error
        }

        assertSame(cancel, caught)
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertTrue(marca.getBoolean("mover_falhou", false))
    }

    @Test(timeout = 30_000)
    fun `prepararRecuperacao propaga OutOfMemoryError em db isOpen antes e apos close`() {
        semear()
        val dbAntes = abrirComHooks()
        assertEquals(1, runBlocking { dbAntes.dao().clients().first() }.size)
        val vistaAntes = DanoNoBanco(51_163L, "barber-flow.db.danificado-51163")
        gravarMarca(vistaAntes, moverFalhou = true)
        val boomAntes = OutOfMemoryError("oom isOpen antes")
        val chamadasAntes = AtomicInteger(0)
        val testThread = Thread.currentThread()
        onDbIsOpen.set { delegate ->
            if (Thread.currentThread() !== testThread) return@set delegate.isOpen
            if (chamadasAntes.incrementAndGet() == 1) false else throw boomAntes
        }

        val caughtAntes = try {
            BancoDanificado.prepararRecuperacao(context, dbAntes, vistaAntes)
            fail("esperava OutOfMemoryError em db.isOpen antes do close")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }
        assertSame(boomAntes, caughtAntes)
        assertEquals(2, chamadasAntes.get())
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())

        onDbIsOpen.set(null)
        dbAntes.close()
        val dbApos = abrirComHooks()
        assertEquals(1, runBlocking { dbApos.dao().clients().first() }.size)
        val vistaApos = DanoNoBanco(51_164L, "barber-flow.db.danificado-51164")
        gravarMarca(vistaApos, moverFalhou = true)
        val boomApos = OutOfMemoryError("oom isOpen apos")
        val armou = AtomicBoolean(false)
        onOpenHelperClose.set { delegate ->
            delegate.close()
            armou.set(true)
            onDbIsOpen.set { raw ->
                if (Thread.currentThread() !== testThread) raw.isOpen else throw boomApos
            }
        }

        val caughtApos = try {
            BancoDanificado.prepararRecuperacao(context, dbApos, vistaApos)
            fail("esperava OutOfMemoryError em db.isOpen apos close")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }
        assertTrue(armou.get())
        assertSame(boomApos, caughtApos)
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())
    }

    @Test(timeout = 30_000)
    fun `prepararRecuperacao propaga CancellationException em db isOpen antes e apos close`() {
        semear()
        val dbAntes = abrirComHooks()
        assertEquals(1, runBlocking { dbAntes.dao().clients().first() }.size)
        val vistaAntes = DanoNoBanco(51_165L, "barber-flow.db.danificado-51165")
        gravarMarca(vistaAntes, moverFalhou = true)
        val cancelAntes = CancellationException("cancel isOpen antes")
        val chamadasAntes = AtomicInteger(0)
        val testThread = Thread.currentThread()
        onDbIsOpen.set { delegate ->
            if (Thread.currentThread() !== testThread) return@set delegate.isOpen
            if (chamadasAntes.incrementAndGet() == 1) false else throw cancelAntes
        }

        val caughtAntes = try {
            BancoDanificado.prepararRecuperacao(context, dbAntes, vistaAntes)
            fail("esperava CancellationException em db.isOpen antes do close")
            error("inalcancavel")
        } catch (error: CancellationException) {
            error
        }
        assertSame(cancelAntes, caughtAntes)
        assertEquals(2, chamadasAntes.get())
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())

        onDbIsOpen.set(null)
        dbAntes.close()
        val dbApos = abrirComHooks()
        assertEquals(1, runBlocking { dbApos.dao().clients().first() }.size)
        val vistaApos = DanoNoBanco(51_166L, "barber-flow.db.danificado-51166")
        gravarMarca(vistaApos, moverFalhou = true)
        val cancelApos = CancellationException("cancel isOpen apos")
        val armou = AtomicBoolean(false)
        onOpenHelperClose.set { delegate ->
            delegate.close()
            armou.set(true)
            onDbIsOpen.set { raw ->
                if (Thread.currentThread() !== testThread) raw.isOpen else throw cancelApos
            }
        }

        val caughtApos = try {
            BancoDanificado.prepararRecuperacao(context, dbApos, vistaApos)
            fail("esperava CancellationException em db.isOpen apos close")
            error("inalcancavel")
        } catch (error: CancellationException) {
            error
        }
        assertTrue(armou.get())
        assertSame(cancelApos, caughtApos)
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())
    }

    @Test(timeout = 30_000)
    fun `guardar propaga OutOfMemoryError em db close grava mover_falhou observa dano e desliga robo`() {
        semear()
        MessagingSettings(context).operationalEnabled = true
        val db = abrirComHooks()
        val conexao = db.openHelper.writableDatabase
        assertTrue(conexao.isOpen)
        val boom = OutOfMemoryError("oom db close")
        val closeCalls = AtomicInteger(0)
        onDbClose.set {
            closeCalls.incrementAndGet()
            throw boom
        }

        val caught = try {
            BancoDanificado.guardar(context, conexao)
            fail("esperava OutOfMemoryError em db.close")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertEquals(1, closeCalls.get())
        assertTrue("mover_falhou precisa ficar gravado no disco", marca.getBoolean("mover_falhou", false))
        val observado = BancoDanificado.observar(context).value
        assertNotNull(observado)
        assertEquals(marca.getString("arquivo", null), observado?.arquivo)
        assertFalse("robo precisa permanecer desligado", MessagingSettings(context).operationalEnabled)
        assertTrue("arquivo principal nao foi movido", principal.exists())
        assertTrue("fechouAberta precisa ligar trocadoEmUso mesmo quando db.close lanca VME", BancoDanificado.precisaReabrirAoTirar())

        // Como tratadas.add(db) rodou, segunda chamada da mesma conexao nao tenta fechar de novo.
        BancoDanificado.guardar(context, conexao)
        assertEquals(1, closeCalls.get())
    }

    @Test(timeout = 30_000)
    fun `guardar absorve IllegalStateException em db close e conclui mover`() {
        semear()
        MessagingSettings(context).operationalEnabled = true
        val db = abrirComHooks()
        val conexao = db.openHelper.writableDatabase
        assertTrue(conexao.isOpen)
        val closeCalls = AtomicInteger(0)
        onDbClose.set { delegate ->
            closeCalls.incrementAndGet()
            delegate.close()
            throw IllegalStateException("falha comum em db.close")
        }

        BancoDanificado.guardar(context, conexao)

        assertEquals(1, closeCalls.get())
        assertFalse(principal.exists())
        assertFalse(marca.getBoolean("mover_falhou", false))
        val observado = requireNotNull(BancoDanificado.observar(context).value)
        assertTrue(File(principal.parentFile, observado.arquivo).isFile)
        assertFalse(MessagingSettings(context).operationalEnabled)
    }

    @Test(timeout = 30_000)
    fun `mover nao embrulha CancellationException em SQLiteException`() {
        semear()
        val db = abrir()
        val conexao = db.openHelper.writableDatabase
        val cancel = CancellationException("cancel mover")
        BancoDanificado.renomear = { _, _ -> throw cancel }

        val caught = try {
            BancoDanificado.guardar(context, conexao)
            fail("esperava CancellationException")
            error("inalcancavel")
        } catch (error: CancellationException) {
            error
        }

        assertSame(cancel, caught)
        assertFalse(caught is SQLiteException)
        assertTrue(principal.exists())
        assertTrue(nomesGuardados().isEmpty())
        assertTrue(marca.getBoolean("mover_falhou", false))
        assertNotNull(BancoDanificado.observar(context).value)
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso propaga OutOfMemoryError em aposLimpar e zera estado`() {
        semear()
        val db = abrir()
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val reaberturas = AtomicInteger(0)
        BancoDanificado.reabrirApp = { reaberturas.incrementAndGet() }
        val boom = OutOfMemoryError("oom aposLimpar")

        val caught = try {
            BancoDanificado.tirar(context, vista) { throw boom }
            fail("esperava OutOfMemoryError em aposLimpar")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertEquals(0, reaberturas.get())
        assertTrue(marca.all.isEmpty())
        assertNull("finally deve zerar estado.value quando ler == null", BancoDanificado.observar(context).value)
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso propaga OutOfMemoryError em reabrirApp e zera estado`() {
        semear()
        val db = abrir()
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val boom = OutOfMemoryError("oom reabrirApp")
        val estadoDuranteReabrir = AtomicReference<DanoNoBanco?>(null)
        BancoDanificado.reabrirApp = {
            estadoDuranteReabrir.set(BancoDanificado.observar(context).value)
            throw boom
        }

        val caught = try {
            BancoDanificado.tirar(context, vista)
            fail("esperava OutOfMemoryError em reabrirApp")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertEquals(vista, estadoDuranteReabrir.get())
        assertTrue(marca.all.isEmpty())
        assertNull("finally deve zerar estado.value quando ler == null", BancoDanificado.observar(context).value)
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso preserva dano novo quando reabrirApp lanca OutOfMemoryError`() {
        semear()
        val db = abrir()
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista1 = requireNotNull(BancoDanificado.observar(context).value)
        val vista2Ref = AtomicReference<DanoNoBanco?>(null)
        val boom = OutOfMemoryError("oom reabrirApp com dano novo")
        BancoDanificado.reabrirApp = {
            BancoDanificado.guardar(context, db.openHelper.writableDatabase)
            vista2Ref.set(BancoDanificado.observar(context).value)
            throw boom
        }

        val caught = try {
            BancoDanificado.tirar(context, vista1)
            fail("esperava OutOfMemoryError")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        val vista2 = requireNotNull(vista2Ref.get())
        assertEquals(vista2, BancoDanificado.observar(context).value)
        assertEquals(vista2.arquivo, marca.getString("arquivo", null))
    }

    @Test(timeout = 30_000)
    fun `tirar com trocadoEmUso absorve IllegalStateException em aposLimpar e reabrirApp e retorna true`() {
        semear()
        val db = abrir()
        BancoDanificado.guardar(context, db.openHelper.writableDatabase)
        val vista = requireNotNull(BancoDanificado.observar(context).value)
        val reaberturas = AtomicInteger(0)
        BancoDanificado.reabrirApp = {
            reaberturas.incrementAndGet()
            throw IllegalStateException("falha comum em reabrirApp")
        }

        val tirou = BancoDanificado.tirar(context, vista) {
            throw IllegalStateException("falha comum em aposLimpar")
        }

        assertTrue(tirou)
        assertEquals(1, reaberturas.get())
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
    }
}
