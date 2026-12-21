package com.barberflow.app.update

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Caca K4p (21/12/2026), achado do Gemini (verificado): `hydrateCachedUpdate` (a abertura do app trazendo o cache para a tela) lia o cache FORA
 * de `scopeLock`, decidia e so depois entrava na trava, ou gravava `null` fora dela. Duas ordens ruins, reproduzidas sem esperar sorte (o
 * `SharedPreferences` do contexto avisa logo DEPOIS da leitura e o teste solta ali a "outra thread" e espera ate 800 ms por ela):
 *  - a oferta que a hidratacao leu foi retirada no meio, e a hidratacao a trazia de volta para a tela (a tela mostrava a retirada);
 *  - o cache lido estava vencido, o vigia gravou uma versao valida no meio, e a hidratacao gravava `null` por cima dela.
 * Agora ler, decidir e gravar sao um passo so sob a trava, e o `null` so vale para a versao que foi lida.
 *
 * As outras duas rotas do achado (a abertura com o cache vazio e o vigia) ja eram cobertas pela K4b: aqui elas ganham o mesmo teste da
 * "leitura que viu `null`" para provar.
 */
class CacaK4pUpdateTest : CacaK4UpdateBase() {
    private class AfterFirstReadHook(
        private val inner: SharedPreferences,
        private val keyToWatch: String,
        private val onAfterFirstRead: () -> Unit,
    ) : SharedPreferences by inner {
        private val fired = AtomicBoolean(false)

        private fun after() {
            if (fired.compareAndSet(false, true)) onAfterFirstRead()
        }

        override fun getString(key: String?, defValue: String?): String? {
            val value = inner.getString(key, defValue)
            if (key == keyToWatch) after()
            return value
        }

        override fun getLong(key: String?, defValue: Long): Long {
            val value = inner.getLong(key, defValue)
            if (key == keyToWatch) after()
            return value
        }
    }

    private class HookedContext(base: Context, private val updatePrefs: SharedPreferences) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            if (name == SharedPrefsUpdateCheckStore.PREFS_NAME) updatePrefs else super.getSharedPreferences(name, mode)
    }

    private fun hooked(key: String, otherThread: () -> Unit): Pair<HookedContext, () -> Thread?> {
        var thread: Thread? = null
        val context = HookedContext(
            app,
            AfterFirstReadHook(prefs, key) {
                thread = Thread { otherThread() }.also { it.start(); it.join(800) }
            },
        )
        return context to { thread }
    }

    @Test fun `caca K4p - the offer the hydration read is withdrawn in the middle - the hydration does not bring the withdrawn offer back to the screen`() {
        cachedOffer(6, issuedAt = 2_000L)
        // O gancho e na ULTIMA chave que `readCachedUpdate` le: a hidratacao ja tem a oferta inteira na mao quando a retirada acontece.
        // Numa chave do meio a leitura voltava `null` e a oferta retirada nunca chegava a voltar (o vermelho saia pelo motivo errado).
        val (context, thread) = hooked(SharedPrefsUpdateCheckStore.KEY_CACHED_EXPIRES_AT) {
            UpdateRuntime.publishBackgroundNoUpdate(app, readingIssuedAt = 3_000L)
        }

        UpdateRuntime.ensureStartupCleanup(context)
        thread()!!.join(5_000)

        assertNull("o cache da retirada saiu", store.readCachedUpdate())
        assertNull("a tela nao mostra a oferta retirada", UpdateRuntime.availableBannerUpdate.value)
        assertEquals(UpdateCheckState.UpToDate, UpdateRuntime.state.value)
    }

    @Test fun `caca K4p - the cache the hydration read was expired and the watchdog stored a valid version in the middle - the valid version is not erased`() {
        val expired6 = update(6).copy(expiresAt = nowMs - 1_000L)
        store.writeCachedUpdate(expired6, 1_000L)
        val v7 = update(7)
        val (context, thread) = hooked(SharedPrefsUpdateCheckStore.KEY_CACHED_EXPIRES_AT) {
            UpdateRuntime.publishBackgroundUpdate(app, v7, manifestIssuedAt = 4_000L)
        }

        UpdateRuntime.ensureStartupCleanup(context)
        thread()!!.join(5_000)

        assertEquals("a 7 que o vigia gravou no meio nao foi apagada", v7, store.readCachedUpdate())
        assertEquals(4_000L, store.readCachedOfferIssuedAt(7))
        assertEquals(UpdateCheckState.Available(v7), UpdateRuntime.state.value)
    }

    @Test fun `caca K4p control - the cache is empty, the open-app check reads that and the watchdog stores a version in the middle - the version stays (K4b)`() {
        val v6 = update(6)
        val (context, thread) = hooked(SharedPrefsUpdateCheckStore.KEY_CACHED_VERSION_NAME) {
            UpdateRuntime.publishBackgroundUpdate(app, v6, manifestIssuedAt = 4_000L)
        }

        UpdateRuntime.publishBackgroundNoUpdate(context, readingIssuedAt = 3_000L)
        thread()!!.join(5_000)

        assertEquals("a 6 que o vigia gravou no meio nao foi apagada", v6, store.readCachedUpdate())
        assertEquals(4_000L, store.readCachedOfferIssuedAt(6))
    }

    @Test fun `caca K4p control - a hydration with nothing happening in the middle still shows the cached offer and drops an expired one`() {
        val (v6, _) = cachedOffer(6, issuedAt = 2_000L)
        UpdateRuntime.ensureStartupCleanup(app)
        assertEquals(UpdateCheckState.Available(v6), UpdateRuntime.state.value)

        setUpK4()
        store.writeCachedUpdate(update(6).copy(expiresAt = nowMs - 1_000L), 1_000L)
        UpdateRuntime.ensureStartupCleanup(app)
        assertNull(store.readCachedUpdate())
    }
}
