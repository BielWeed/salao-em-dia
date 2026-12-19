package com.barberflow.app.activation

import java.time.Instant

/**
 * Discos em memória para os testes do teste grátis que rodam em SDK 30 ou mais (telas e vigia).
 *
 * Por quê: o `AtomicFile` do Robolectric nessas versões troca o arquivo com `File.renameTo`, que no Windows recusa
 * sobrescrever. Gravar POR CIMA de um código já guardado (o caso "permanente substitui teste") falha só na máquina
 * Windows, nunca no celular nem no Linux do CI. A gravação em arquivo de verdade é coberta em SDK 28
 * (`ActivationStoreTest`, `ActivationRuntimeTest`).
 */
internal class MemoryActivationStore(@Volatile var value: String? = null) : ActivationStore {
    override fun read(): String? = value
    override fun write(value: String) { this.value = value }
    override fun clear() { value = null }
}

internal class MemoryClockStore(@Volatile var value: Instant? = null) : ActivationClockStore {
    override fun read(): Instant? = value
    override fun write(value: Instant) { this.value = value }
}
