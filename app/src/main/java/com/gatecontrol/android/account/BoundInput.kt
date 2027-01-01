package com.gatecontrol.android.account

import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.asContext
import com.gatecontrol.android.data.isStill
import com.gatecontrol.android.data.signIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import java.util.Collections
import java.util.WeakHashMap

/**
 * Something the person types on a screen belongs to the sign-in the screen was opened under. Tabs keep their screens while
 * the app is signed in anew in the settings: without this a mail begun before would go out (or be saved as a draft) under
 * the other account. All the screen asks and saves runs through [launch]: after a change nothing of it is sent, and
 * [changed] says why. [unsaved]: something typed here is not on the server yet (counted before a change, [OpenInputs]).
 */
class BoundInput(private val setup: SetupRepository, private val scope: CoroutineScope, private val unsaved: () -> Boolean = { false }) {
    val signIn: SignIn = setup.signIn()

    /** The app is signed in as somebody else by now; a sign-in Android cannot read for a moment has not changed. */
    val changed: Boolean get() = !setup.isStill(signIn)

    internal val waiting: Boolean get() = unsaved() && !changed

    init {
        OpenInputs.add(this)
        scope.coroutineContext[Job]?.invokeOnCompletion { OpenInputs.remove(this) }
    }

    /** The screen's scope under its sign-in (for a part of the screen that starts something itself). */
    val bound: CoroutineScope = scope + signIn.asContext()

    fun launch(block: suspend CoroutineScope.() -> Unit): Job = bound.launch(block = block)

    companion object {
        /** The code the screens show as `account_input_former`. */
        const val CHANGED = "sign_in_changed"
    }
}

/** The screens with something typed in that is not on the server yet: asked about before another sign-in. */
object OpenInputs : HoldsUnsent {
    /** Weak: a screen that is gone without its scope having ended is not kept for the count. */
    private val open = Collections.newSetFromMap(WeakHashMap<BoundInput, Boolean>())

    internal fun add(i: BoundInput) = synchronized(open) { open.add(i) }
    internal fun remove(i: BoundInput) = synchronized(open) { open.remove(i) }

    override suspend fun unsent(): Int = synchronized(open) { open.toList() }.count { it.waiting }
}
