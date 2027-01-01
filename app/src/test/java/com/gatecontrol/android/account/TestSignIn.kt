package com.gatecontrol.android.account

import com.gatecontrol.android.data.EncryptedStorage
import com.gatecontrol.android.data.SetupRepository
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.ConcurrentHashMap

/** The real [SetupRepository] over a map. [readable] false: Android does not give away what is stored. */
internal class TestSignIn {
    private val stored = ConcurrentHashMap<String, Any>()
    @Volatile var readable = true
    val setup = SetupRepository(
        mockk<EncryptedStorage> {
            every { getString(any(), any()) } answers { (stored[firstArg<String>()] as? String)?.takeIf { readable } ?: secondArg() }
            every { getInt(any(), any()) } answers { stored[firstArg<String>()] as? Int ?: secondArg() }
            every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
            every { putString(any(), any()) } answers { stored[firstArg()] = secondArg<String>() }
            every { putInt(any(), any()) } answers { stored[firstArg()] = secondArg<Int>() }
            every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
            every { clear(any()) } answers { stored.keys.retainAll(firstArg<Set<String>>()); Unit }
            every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
        },
    )

    fun first() = setup.save(SERVER, "token-1", 1)
    fun other() = setup.save(SERVER, "token-2", 2)
    fun samePerson() = setup.save(SERVER, "token-1b", 1, samePerson = true)

    companion object { const val SERVER = "https://one.example" }
}
