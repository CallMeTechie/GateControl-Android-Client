package com.gatecontrol.android.media.offline

import com.gatecontrol.android.account.PersonMark
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.SignInChangedException
import com.gatecontrol.android.data.dataOwner
import com.gatecontrol.android.data.keep
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.profile.MyProfile

/**
 * Whose the downloads are. A source of the server keeps its id when somebody else signs in at the same server, so each
 * download names the sign-in it was loaded under. Another sign-in's are not loaded on, and what was watched in them is
 * not reported. They are deleted only once it is certain that another person is signed in: the server's user numbers of
 * both ([people]) are known and differ. The same person with a new token gets them back; while nobody can say (no
 * answer yet, a server without people, the same number that does not fit otherwise ([PersonMark]), a sign-in Android cannot read)
 * nothing is deleted and nothing reported.
 */
class MediaOfflineOwner(
    private val store: MediaOfflineStore,
    private val setup: SetupRepository,
    private val people: People,
    /** The source was added on this phone with its own access: it is nobody's at the server. */
    private val ownAccess: (sourceId: String) -> Boolean,
) {
    /** The person ([PersonMark.of]) of each sign-in the downloads name, kept beyond its end. */
    interface People {
        fun get(owner: String): String?
        fun put(owner: String, person: String)
        fun keep(owners: Set<String>)
    }

    /** Loaded under the present sign-in. */
    fun mine(item: OfflineItem): Boolean = item.owner != null && item.owner == setup.dataOwner()

    /** [personOf] the key of the present sign-in: its profile, as far as the server said it. */
    fun known(personOf: (owner: String) -> MyProfile?) {
        present()?.let { now -> personOf(now.owner)?.let { people.put(now.owner, PersonMark.of(now.serverUrl, it)) } }
        settle()
    }

    /** Each download to the present sign-in, or deleted, or — while it is not certain — left as it is. */
    @Synchronized
    fun settle() {
        // downloads of an older version while nobody is signed in: whoever comes next is not simply their owner
        if (setup.readSignIn()?.let { it.serverUrl.isEmpty() && it.header().isEmpty() } == true) {
            store.items.value.filter { it.owner == null }.forEach { i -> store.update(i.id) { it.copy(owner = NOBODY) } }
        }
        val now = present() ?: return
        val me = people.get(now.owner)
        for (item in store.items.value) {
            val owner = item.owner
            if (owner == now.owner) continue
            val verdict = PersonMark.compare(owner?.let(people::get), me)
            val settled: () -> Unit = {
                when {
                    owner == null || ownAccess(item.sourceId) || verdict == PersonMark.Verdict.SAME -> store.update(item.id) { it.copy(owner = now.owner) }
                    verdict == PersonMark.Verdict.OTHER -> store.remove(item.id)
                }
            }
            // a change of the sign-in waits, or came first: then that one decides
            try {
                setup.keep(now) { settled() }
            } catch (e: SignInChangedException) {
                return
            }
        }
        people.keep(store.items.value.mapNotNull { it.owner }.toSet() + now.owner)
    }

    /** The person let go of what was loaded under the sign-in [former] (they were asked), now that another one is there. */
    @Synchronized
    fun letGo(former: String) {
        val now = present() ?: return
        if (former == now.owner) return
        store.items.value.filter { it.owner == former && !ownAccess(it.sourceId) }.forEach { store.remove(it.id) }
    }

    private companion object {
        /** No sign-in has this key: never certain, never reported. */
        const val NOBODY = "nobody"
    }

    /** Who is signed in; null while nobody is, or nobody can say. */
    private fun present(): SignIn? = setup.readSignIn()?.takeIf { it.complete && !setup.isExpired() }
}
