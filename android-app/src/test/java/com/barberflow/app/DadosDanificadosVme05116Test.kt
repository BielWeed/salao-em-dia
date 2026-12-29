package com.barberflow.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.barberflow.app.data.AppDatabase
import com.barberflow.app.data.BancoDanificado
import com.barberflow.app.data.DanoNoBanco
import com.barberflow.app.data.InboundEventEntity
import com.barberflow.app.ui.FreshSandboxRunner
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Regressão do lote 0.5.116: [reconciliarRecuperacaoConcluida], `sincronizarPendenciasCopia`
 * e [AvisoLimpezaPosDano] precisam propagar [VirtualMachineError] (ex.: [OutOfMemoryError])
 * sem apagar marca/sentinela nem gravar pendência parcial nova, preservando o tratamento de
 * melhor esforço para falhas comuns.
 */
@RunWith(FreshSandboxRunner::class)
@Config(sdk = [34])
class DadosDanificadosVme05116Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val marca get() = context.getSharedPreferences("banco_danificado", Context.MODE_PRIVATE)
    private val avisoPrefs get() = context.getSharedPreferences("dados_danificados_aviso", Context.MODE_PRIVATE)

    private val failNextWritable = AtomicBoolean(false)
    private val failNextCopiaDeleteExec = AtomicBoolean(false)
    private var writableErrorFactory: (() -> Throwable)? = null
    private var execErrorFactory: (() -> Throwable)? = null
    private var dbAberta: AppDatabase? = null

    private val reabrirOriginal = BancoDanificado.reabrirApp
    private val encerrarOriginal = BancoDanificado.encerrarProcesso

    @Before
    fun preparar() {
        BancoDanificado.reabrirApp = {}
        BancoDanificado.encerrarProcesso = {}
        AvisoLimpezaPosDano.resetMemoryForTest()
        failNextWritable.set(false)
        failNextCopiaDeleteExec.set(false)
        writableErrorFactory = null
        execErrorFactory = null
    }

    @After
    fun encerrar() {
        failNextWritable.set(false)
        failNextCopiaDeleteExec.set(false)
        writableErrorFactory = null
        execErrorFactory = null
        dbAberta?.close()
        dbAberta = null
        BancoDanificado.reabrirApp = reabrirOriginal
        BancoDanificado.encerrarProcesso = encerrarOriginal
        AvisoLimpezaPosDano.resetMemoryForTest()
    }

    private fun openHookedInMemoryDb(): AppDatabase {
        val delegateFactory = FrameworkSQLiteOpenHelperFactory()
        val factory = SupportSQLiteOpenHelper.Factory { config ->
            wrapHelper(delegateFactory.create(config))
        }
        return Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(factory)
            .build()
            .also {
                dbAberta = it
                it.openHelper.writableDatabase
            }
    }

    private fun wrapHelper(delegate: SupportSQLiteOpenHelper): SupportSQLiteOpenHelper {
        val lock = Any()
        var cachedRaw: SupportSQLiteDatabase? = null
        var cachedWrapped: SupportSQLiteDatabase? = null
        fun wrapped(raw: SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(lock) {
            if (cachedRaw === raw && cachedWrapped != null) {
                cachedWrapped!!
            } else {
                val created = wrapDatabase(raw)
                cachedRaw = raw
                cachedWrapped = created
                created
            }
        }
        return Proxy.newProxyInstance(
            SupportSQLiteOpenHelper::class.java.classLoader,
            arrayOf(SupportSQLiteOpenHelper::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "getWritableDatabase" -> {
                    if (failNextWritable.compareAndSet(true, false)) {
                        throw checkNotNull(writableErrorFactory) { "writableErrorFactory ausente" }.invoke()
                    }
                    wrapped(delegate.writableDatabase)
                }
                "getReadableDatabase" -> wrapped(delegate.readableDatabase)
                "toString" -> "DadosDanificados05116OpenHelper"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> args?.firstOrNull() === proxy
                else -> invokeTarget(delegate, method, args)
            }
        } as SupportSQLiteOpenHelper
    }

    private fun wrapDatabase(delegate: SupportSQLiteDatabase): SupportSQLiteDatabase =
        Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "execSQL" -> {
                    if (args != null && args.size == 2) {
                        val sql = args[0] as? String
                        val bindArgs = args[1] as? Array<*>
                        if (sql?.contains("DELETE FROM inbound_events") == true &&
                            bindArgs?.firstOrNull() == CopiaLimpezaPendente.CHAVE_ENCAIXE &&
                            failNextCopiaDeleteExec.compareAndSet(true, false)
                        ) {
                            throw checkNotNull(execErrorFactory) { "execErrorFactory ausente" }.invoke()
                        }
                    }
                    invokeTarget(delegate, method, args)
                }
                "toString" -> "DadosDanificados05116Database"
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

    private fun prefsWrapper(
        targetPrefs: String,
        onCommit: (() -> Throwable?)? = null,
        onGetString: (() -> Throwable?)? = null,
        afterCommit: (() -> Unit)? = null,
    ): Context {
        val realContext = context
        return object : ContextWrapper(realContext) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = realContext.getSharedPreferences(name, mode)
                if (name != targetPrefs) return delegate
                return object : SharedPreferences by delegate {
                    override fun getString(key: String?, defValue: String?): String? {
                        onGetString?.invoke()?.let { throw it }
                        return delegate.getString(key, defValue)
                    }

                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                                apply { editor.putLong(key, value) }

                            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                                apply { editor.putString(key, value) }

                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                                apply { editor.putBoolean(key, value) }

                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                                apply { editor.putInt(key, value) }

                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                                apply { editor.putFloat(key, value) }

                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                                apply { editor.putStringSet(key, values) }

                            override fun clear(): SharedPreferences.Editor =
                                apply { editor.clear() }

                            override fun remove(key: String?): SharedPreferences.Editor =
                                apply { editor.remove(key) }

                            override fun commit(): Boolean {
                                onCommit?.invoke()?.let { throw it }
                                val ok = editor.commit()
                                afterCommit?.invoke()
                                return ok
                            }
                        }
                    }
                }
            }
        }
    }

    private fun multiPrefsFailingWrapper(
        targets: Set<String>,
        createError: (String) -> Throwable,
    ): Context {
        val realContext = context
        return object : ContextWrapper(realContext) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                val delegate = realContext.getSharedPreferences(name, mode)
                if (name == null || name !in targets) return delegate
                return object : SharedPreferences by delegate {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = delegate.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putLong(key: String?, value: Long): SharedPreferences.Editor =
                                apply { editor.putLong(key, value) }

                            override fun putString(key: String?, value: String?): SharedPreferences.Editor =
                                apply { editor.putString(key, value) }

                            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor =
                                apply { editor.putBoolean(key, value) }

                            override fun putInt(key: String?, value: Int): SharedPreferences.Editor =
                                apply { editor.putInt(key, value) }

                            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor =
                                apply { editor.putFloat(key, value) }

                            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor =
                                apply { editor.putStringSet(key, values) }

                            override fun clear(): SharedPreferences.Editor =
                                apply { editor.clear() }

                            override fun remove(key: String?): SharedPreferences.Editor =
                                apply { editor.remove(key) }

                            override fun commit(): Boolean {
                                throw createError(name)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun gravarMarcaEmRecuperacao(dano: DanoNoBanco) {
        val ok = marca.edit().clear()
            .putLong("hora", dano.hora)
            .putString("arquivo", dano.arquivo)
            .putBoolean("recuperacao_em_curso", true)
            .commit()
        assertTrue("falha ao plantar marca em recuperacao", ok)
    }

    private suspend fun assertSemCopiaLimpeza(db: AppDatabase) {
        assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
        assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
        assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        assertNull(db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_DANIFICADOS))
    }

    private fun assertReconciliacaoAbortadaPorVme(
        targetPrefs: String,
        hora: Long,
        mensagemErro: String,
    ) = runBlocking {
        val db = openHookedInMemoryDb()
        val vista = DanoNoBanco(hora, "barber-flow.db.danificado-$hora")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        val boom = OutOfMemoryError(mensagemErro)
        db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL))
        gravarMarcaEmRecuperacao(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)
        val wrapper = prefsWrapper(targetPrefs = targetPrefs, onCommit = { boom })

        val caught = try {
            reconciliarRecuperacaoConcluida(wrapper, db, vista)
            fail("esperava OutOfMemoryError em $targetPrefs")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertEquals(vista, BancoDanificado.observar(context).value)
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
        assertFalse(BancoDanificado.posTrabalhoConcluido(context, vista))
        assertEquals(BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(chave))
        assertSemCopiaLimpeza(db)
    }

    @Test(timeout = 30_000)
    fun `reconciliarRecuperacaoConcluida propaga OutOfMemoryError em encaixe`() {
        assertReconciliacaoAbortadaPorVme(
            targetPrefs = "barber_flow_agenda",
            hora = 51_161L,
            mensagemErro = "oom encaixe",
        )
    }

    @Test(timeout = 30_000)
    fun `reconciliarRecuperacaoConcluida propaga OutOfMemoryError em cutoff`() {
        assertReconciliacaoAbortadaPorVme(
            targetPrefs = "robot_watch",
            hora = 51_162L,
            mensagemErro = "oom cutoff",
        )
    }

    @Test(timeout = 30_000)
    fun `reconciliarRecuperacaoConcluida propaga OutOfMemoryError em robotPrefs`() {
        assertReconciliacaoAbortadaPorVme(
            targetPrefs = "messaging_safety",
            hora = 51_163L,
            mensagemErro = "oom robot prefs",
        )
    }

    @Test(timeout = 30_000)
    fun `reconciliarRecuperacaoConcluida absorve IllegalStateException em encaixe cutoff e robotPrefs`() = runBlocking {
        val db = openHookedInMemoryDb()
        val vista = DanoNoBanco(51_164L, "barber-flow.db.danificado-51164")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL))
        gravarMarcaEmRecuperacao(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)
        val wrapper = multiPrefsFailingWrapper(
            targets = setOf("barber_flow_agenda", "robot_watch", "messaging_safety"),
            createError = { pref -> IllegalStateException("falha comum em $pref") },
        )

        val erro = reconciliarRecuperacaoConcluida(wrapper, db, vista)

        assertNull(erro)
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
        assertNull(db.dao().inboundEventAt(chave))
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE, db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_CUTOFF))
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_TRUE, db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ROBO))
        assertEquals(RESTORE_PREFERENCES_CLEANUP_NOTICE, avisoPrefs.getString("aviso", null))
    }

    @Test(timeout = 30_000)
    fun `sincronizarPendenciasCopia propaga OutOfMemoryError em writableDatabase com temPendencia false`() = runBlocking {
        val db = openHookedInMemoryDb()
        val vista = DanoNoBanco(51_165L, "barber-flow.db.danificado-51165")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        val boom = OutOfMemoryError("oom writable sincronizar")
        db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL))
        db.dao().insertEvent(
            InboundEventEntity(
                CopiaLimpezaPendente.CHAVE_ENCAIXE,
                CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL,
            ),
        )
        gravarMarcaEmRecuperacao(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)
        writableErrorFactory = { boom }
        val wrapper = prefsWrapper(
            targetPrefs = "messaging_safety",
            afterCommit = { failNextWritable.set(true) },
        )

        val caught = try {
            reconciliarRecuperacaoConcluida(wrapper, db, vista)
            fail("esperava OutOfMemoryError em writableDatabase")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertFalse("flag de writableDatabase deve ter sido consumido", failNextWritable.get())
        assertEquals(vista, BancoDanificado.observar(context).value)
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
        assertFalse(BancoDanificado.posTrabalhoConcluido(context, vista))
        assertEquals(BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(chave))
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
    }

    @Test(timeout = 30_000)
    fun `sincronizarPendenciasCopia propaga OutOfMemoryError em execSQL com temPendencia false`() = runBlocking {
        val db = openHookedInMemoryDb()
        val vista = DanoNoBanco(51_166L, "barber-flow.db.danificado-51166")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        val boom = OutOfMemoryError("oom execSQL sincronizar")
        db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL))
        db.dao().insertEvent(
            InboundEventEntity(
                CopiaLimpezaPendente.CHAVE_ENCAIXE,
                CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL,
            ),
        )
        gravarMarcaEmRecuperacao(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)
        execErrorFactory = { boom }
        val wrapper = prefsWrapper(
            targetPrefs = "messaging_safety",
            afterCommit = { failNextCopiaDeleteExec.set(true) },
        )

        val caught = try {
            reconciliarRecuperacaoConcluida(wrapper, db, vista)
            fail("esperava OutOfMemoryError em execSQL")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }

        assertSame(boom, caught)
        assertFalse("flag de execSQL deve ter sido consumido", failNextCopiaDeleteExec.get())
        assertEquals(vista, BancoDanificado.observar(context).value)
        assertEquals(vista.arquivo, marca.getString("arquivo", null))
        assertTrue(BancoDanificado.temRecuperacaoEmCurso(context, vista))
        assertFalse(BancoDanificado.posTrabalhoConcluido(context, vista))
        assertEquals(BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(chave))
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
    }

    @Test(timeout = 30_000)
    fun `sincronizarPendenciasCopia absorve IllegalStateException em execSQL com temPendencia false`() = runBlocking {
        val db = openHookedInMemoryDb()
        val vista = DanoNoBanco(51_167L, "barber-flow.db.danificado-51167")
        val chave = BancoDanificado.chaveSentinelaRecuperacao(vista)
        db.dao().insertEvent(InboundEventEntity(chave, BancoDanificado.SENTINELA_RESTORE_ENCAIXE_NULL))
        db.dao().insertEvent(
            InboundEventEntity(
                CopiaLimpezaPendente.CHAVE_ENCAIXE,
                CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL,
            ),
        )
        gravarMarcaEmRecuperacao(vista)
        assertEquals(vista, BancoDanificado.observar(context).value)
        execErrorFactory = { IllegalStateException("falha comum em execSQL") }
        val wrapper = prefsWrapper(
            targetPrefs = "messaging_safety",
            afterCommit = { failNextCopiaDeleteExec.set(true) },
        )

        val erro = reconciliarRecuperacaoConcluida(wrapper, db, vista)

        assertNull(erro)
        assertFalse(failNextCopiaDeleteExec.get())
        assertTrue(marca.all.isEmpty())
        assertNull(BancoDanificado.observar(context).value)
        assertNull(db.dao().inboundEventAt(chave))
        assertEquals(CopiaLimpezaPendente.SENTINELA_RESTORE_ENCAIXE_NULL, db.dao().inboundEventAt(CopiaLimpezaPendente.CHAVE_ENCAIXE))
    }

    @Test(timeout = 30_000)
    fun `AvisoLimpezaPosDano guardar ler e limpar propagam OutOfMemoryError e absorvem IllegalStateException`() {
        val oomGuardar = OutOfMemoryError("oom aviso guardar")
        val versaoAntes = AvisoLimpezaPosDano.versao.value
        val wrapperGuardar = prefsWrapper(targetPrefs = "dados_danificados_aviso", onCommit = { oomGuardar })
        val caughtGuardar = try {
            AvisoLimpezaPosDano.guardar(wrapperGuardar, "aviso-oom")
            fail("esperava OutOfMemoryError em guardar")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }
        assertSame(oomGuardar, caughtGuardar)
        assertEquals("versao nao deve avancar quando guardar relanca VME", versaoAntes, AvisoLimpezaPosDano.versao.value)

        AvisoLimpezaPosDano.resetMemoryForTest()
        val oomLer = OutOfMemoryError("oom aviso ler")
        val wrapperLer = prefsWrapper(targetPrefs = "dados_danificados_aviso", onGetString = { oomLer })
        val caughtLer = try {
            AvisoLimpezaPosDano.ler(wrapperLer)
            fail("esperava OutOfMemoryError em ler")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }
        assertSame(oomLer, caughtLer)

        val oomLimpar = OutOfMemoryError("oom aviso limpar")
        val wrapperLimpar = prefsWrapper(targetPrefs = "dados_danificados_aviso", onCommit = { oomLimpar })
        val caughtLimpar = try {
            AvisoLimpezaPosDano.limpar(wrapperLimpar)
            fail("esperava OutOfMemoryError em limpar")
            error("inalcancavel")
        } catch (error: OutOfMemoryError) {
            error
        }
        assertSame(oomLimpar, caughtLimpar)

        val iseWrapper = prefsWrapper(
            targetPrefs = "dados_danificados_aviso",
            onCommit = { IllegalStateException("falha comum aviso commit") },
            onGetString = { IllegalStateException("falha comum aviso ler") },
        )
        assertFalse(AvisoLimpezaPosDano.guardar(iseWrapper, "aviso-ise"))
        assertEquals(versaoAntes + 1L, AvisoLimpezaPosDano.versao.value)
        AvisoLimpezaPosDano.resetMemoryForTest()
        assertNull(AvisoLimpezaPosDano.ler(iseWrapper))
        assertFalse(AvisoLimpezaPosDano.limpar(iseWrapper))
    }
}
