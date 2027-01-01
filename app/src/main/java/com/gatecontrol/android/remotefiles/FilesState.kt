package com.gatecontrol.android.remotefiles

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/** A text of the app, put together where it is shown (language, plural). [args] may be [Words] themselves. */
sealed interface Words {
    data class Text(@StringRes val id: Int, val args: List<Any> = emptyList()) : Words
    data class Count(@PluralsRes val id: Int, val n: Int, val args: List<Any> = emptyList()) : Words
    /** Foreign or finished text: a name, a path. */
    data class Plain(val text: String) : Words
    data class Join(val parts: List<Words>, val by: String = " ") : Words
}

internal fun t(@StringRes id: Int, vararg args: Any): Words = Words.Text(id, args.toList())
internal fun n(@PluralsRes id: Int, n: Int, vararg args: Any): Words = Words.Count(id, n, args.toList())
internal fun p(text: String): Words = Words.Plain(text)
internal fun j(vararg parts: Words?): Words = Words.Join(parts.filterNotNull())

/** What the list cannot show and why; [dir] is where it was tried. */
data class Fault(val code: String, val dir: String?, /** From the plugin: why there is no ticket. */ val plugin: Boolean = false)

/** The search below a folder. */
data class FindUi(
    val name: String,
    val text: String = "",
    val items: List<FEntry> = emptyList(),
    val on: Boolean = false,
    val step: FindStep? = null,
    val error: String? = null,
)

/** One line of the transfers. */
data class TransferUi(
    val id: Long,
    val kind: Kind,
    val name: String,
    val state: State,
    val done: Long = 0,
    val size: Long? = null,
    val note: Words? = null,
    /** Seconds that are left, once that can be said. */
    val left: Int? = null,
    val root: Boolean = false,
    /** Where a finished download lies on the phone (content://). */
    val saved: String? = null,
) {
    enum class Kind { UP, DOWN, COPY, MOVE }
    enum class State { WAIT, RUN, DONE, FAILED, STOPPED }

    val active: Boolean get() = state == State.WAIT || state == State.RUN
}

/** Files another app shared, waiting for the person to choose the folder. */
data class ShareUi(val count: Int)

/** Everything the page shows. Nothing of it is ever written to disk (no saved state, no log). */
data class FilesState(
    val deviceId: Long,
    val deviceName: String,
    val opening: Boolean = true,
    val busy: Boolean = false,
    /** The ticket ended; only the person opens a new one. */
    val over: Boolean = false,
    /** The person said no to „Verbinden?“: there is nothing to show. */
    val declined: Boolean = false,
    val fault: Fault? = null,
    val dir: String? = null,
    val home: String? = null,
    val write: Boolean = false,
    val sudo: Boolean = false,
    val root: Boolean = false,
    val account: String? = null,
    val crumbs: List<Crumb> = emptyList(),
    val entries: List<FEntry> = emptyList(),
    val more: Boolean = false,
    val free: Long? = null,
    val owner: String? = null,
    val ask: Boolean = false,
    /** As administrator: who changes something in the folder shown. */
    val way: Way? = null,
    val by: SortBy = SortBy.NAME,
    val desc: Boolean = false,
    val hidden: Boolean = false,
    val picked: Set<String> = emptySet(),
    val bin: List<BinItem>? = null,
    /** Why the bin of the account cannot be read; what is shown is not all then. */
    val unread: String? = null,
    val find: FindUi? = null,
    val transfers: List<TransferUi> = emptyList(),
    val asks: List<FilesAsk> = emptyList(),
    val text: TextEdit? = null,
    val picture: PictureUi? = null,
    val share: ShareUi? = null,
    /** While a big deletion or the counting for a ZIP runs. */
    val note: Words? = null,
    /** The path can go into the terminal of this device. */
    val terminal: Boolean = false,
) {
    val chosen: List<FEntry> get() = entries.filter { it.id in picked }
    val folderName: String get() = crumbs.lastOrNull()?.name ?: "/"
    val transferring: Boolean get() = transfers.any { it.active }
}

/** A picture that is open. */
data class PictureUi(
    val entry: FEntry,
    val w: Where,
    val got: Long = 0,
    val bitmap: android.graphics.Bitmap? = null,
    val size: PictureSize? = null,
    val bytes: Long? = null,
    val fault: Words? = null,
    /** Shown it would need a lot of memory: up to the person. */
    val huge: Words? = null,
)

/**
 * Where and as whom something is done: taken when it begins and kept to its end. What the page shows by then may be
 * another folder or another role. [turn]: which time as administrator.
 */
data class Where(val dir: String?, val root: Boolean, val turn: Int)

/** A question to the person; [FilesCore.answer] ends it, null = cancelled. */
sealed class FilesAsk {
    val id: Long = next.incrementAndGet()

    /** Title, lines and buttons; without buttons only „Schließen“. */
    class Choice(
        val title: Words,
        val lines: List<Words>,
        val actions: List<Action> = emptyList(),
        val names: List<FEntry> = emptyList(),
        val warn: Boolean = false,
    ) : FilesAsk()

    data class Action(val value: String, val label: Words, val danger: Boolean = false, val primary: Boolean = false)

    class Name(val title: Words, val value: String, val label: Words) : FilesAsk()

    /** Something of the system: its name has to be typed. */
    class TypeName(val title: Words, val name: String, val label: Words) : FilesAsk()

    /** Answer: true = for good. [whose]: it goes into the bin of this account. */
    class Delete(val title: Words, val names: List<FEntry>, val whose: String? = null, /** Is „for good“ offered? */ val mayForever: Boolean = true) : FilesAsk()

    class Taken(val name: String, val many: Boolean) : FilesAsk()

    /** Answer: the password as characters; whoever takes it wipes them. */
    class Password(val account: String, val wrong: Words?) : FilesAsk()

    class Whose(val n: Int, val made: Boolean, val folder: String, val owner: String, val account: String?) : FilesAsk()

    class Folder(val title: Words, val label: Words, val browse: FolderBrowser) : FilesAsk()

    class RightsOf(val entry: FEntry, val rights: Rights, val write: Boolean, val viaRoot: Boolean) : FilesAsk()

    private companion object {
        val next = java.util.concurrent.atomic.AtomicLong()
    }
}

data class TakenAnswer(val taken: String, val all: Boolean)
