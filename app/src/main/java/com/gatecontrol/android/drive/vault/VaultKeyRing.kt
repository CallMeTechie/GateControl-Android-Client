package com.gatecontrol.android.drive.vault

/**
 * Keys in memory, by what they belong to ([K]: a vault, a folder) and version. Everybody gets a copy of their own: locking
 * overwrites the keys here, never one somebody is working with. Never written anywhere.
 */
internal class VaultKeyRing<K : Any> {
    private val keys = HashMap<K, HashMap<Int, ByteArray>>()

    @Synchronized
    fun get(of: K, version: Int): ByteArray? = keys[of]?.get(version)?.copyOf()

    /** Every version, as it is at this moment. */
    @Synchronized
    fun all(of: K): Map<Int, ByteArray> = keys[of]?.mapValues { it.value.copyOf() }.orEmpty()

    /** Keeps a copy of [key]; one that is empty is not taken. */
    @Synchronized
    fun put(of: K, version: Int, key: ByteArray) {
        if (!usable(key)) return
        keys.getOrPut(of) { HashMap() }.put(version, key.copyOf())?.fill(0)
    }

    @Synchronized
    fun has(of: K): Boolean = !keys[of].isNullOrEmpty()

    @Synchronized
    fun has(of: K, version: Int): Boolean = keys[of]?.containsKey(version) == true

    @Synchronized
    fun ids(): Set<K> = keys.filterValues { it.isNotEmpty() }.keys.toSet()

    @Synchronized
    fun any(): Boolean = keys.values.any { it.isNotEmpty() }

    @Synchronized
    fun newest(of: K): Int? = keys[of]?.keys?.maxOrNull()

    @Synchronized
    fun remove(of: K) {
        keys.remove(of)?.values?.forEach { it.fill(0) }
    }

    @Synchronized
    fun clear() {
        keys.values.forEach { m -> m.values.forEach { it.fill(0) } }
        keys.clear()
    }

    companion object {
        /** 32 bytes, not all of them zero. */
        fun usable(key: ByteArray): Boolean = key.size == 32 && key.any { it != 0.toByte() }
    }
}
