package com.gatecontrol.android.mail

import com.gatecontrol.android.scan.MediaScan
import com.google.gson.JsonObject

/** Plugin id of GateControl Mail (contract C/D). */
const val MAIL_PLUGIN = "gatecontrol-mail"

/** The answer of a Mail call: never an exception (except cancellation). */
sealed class MResult<out T> {
    data class Ok<T>(val value: T) : MResult<T>()
    /** Refused or not understood: the plugin's `error.code` (or `http_<n>`), the HTTP status, the error object. */
    data class Failed(val code: String, val http: Int, val error: JsonObject? = null) : MResult<Nothing>()
    data object Offline : MResult<Nothing>()
    data object NotConfigured : MResult<Nothing>()

    fun valueOrNull(): T? = (this as? Ok)?.value
}

/** A result that is not [MResult.Ok] as one of another type (an `Ok` here is a bug: invalid). */
fun <T> MResult<*>.notOk(): MResult<T> = when (this) {
    is MResult.Ok -> MResult.Failed(MailApi.CODE_INVALID, 0)
    is MResult.Failed -> this
    MResult.Offline -> MResult.Offline
    MResult.NotConfigured -> MResult.NotConfigured
}

/** `GET me`: what the server offers and the person's accounts. */
data class MMe(
    val features: Set<String>,
    val limits: MLimits,
    val microsoft: MMicrosoft,
    val accounts: List<MAccount>,
    val unreadAll: Int,
    val unreadByAccount: Map<Long, Int>,
    val settings: MSettings,
) {
    fun has(feature: String): Boolean = feature in features

    fun account(id: Long?): MAccount? = id?.let { a -> accounts.firstOrNull { it.id == a } }

    companion object {
        const val FEATURE_MAIL = "mail"
        const val FEATURE_AI = "ai"
        const val FEATURE_MICROSOFT = "microsoft"
        const val FEATURE_DRIVE = "drive"
        const val FEATURE_FAMILY_CALENDAR = "familyCalendar"
        /** Since Mail 1.19.0: a to-do of the AI is a suggestion — `POST ai/<id>/todo/<n> { action: 'task' | 'untask' }`. */
        const val FEATURE_TODO_TASKS = "todoTasks"
        const val FEATURE_IMAGES = "images"
        /** Since Mail 1.2.0: calendars and contacts (the administrator switched them on). */
        const val FEATURE_CALENDAR = "calendar"
        const val FEATURE_CONTACTS = "contacts"
        /** Since Mail 1.9.0: free/busy in the event form, sharing GateControl calendars, resources, deciding requests. */
        const val FEATURE_FREE_BUSY = "freeBusy"
        const val FEATURE_SHARING = "calendarSharing"
        const val FEATURE_RESOURCES = "resources"
        const val FEATURE_BOOKING_REQUESTS = "bookingRequests"
        /** Since Mail 1.13.0: `POST messages/copy`. */
        const val FEATURE_COPY = "copy"
        /** Since Mail 1.13.0: `settings.swipe { left, right }` with seven actions and `settings.confirmDelete`. */
        const val FEATURE_SWIPE_V2 = "swipeV2"
        /** Since Mail 1.13.0: the bulk answers carry `undo`, `POST messages/undo`. */
        const val FEATURE_UNDO = "undo"
        /** Since Mail 1.13.0: `GET messages/ids` (every mail of a list, "Alle"), bulk calls with `all: true`. */
        const val FEATURE_BULK_ALL = "bulkAll"
        /** Since Mail 1.13.0: bulk calls with `threads: true` (the whole conversation in the folder). */
        const val FEATURE_THREAD_SCOPE = "threadScope"
    }
}

data class MLimits(val accountsMax: Int, val quotaBytes: Long, val usedBytes: Long, val retentionMonths: Int)

/** Microsoft sign-in (public client with PKCE): no client id → not set up yet. */
data class MMicrosoft(
    val clientId: String?,
    val authority: String,
    val scopes: List<String>,
    /** Since Mail 1.2.0: the link a company's administrator opens to allow the new rights (null: none). */
    val adminConsentUrl: String? = null,
) {
    companion object {
        /** When the server names none (the sign-in itself, `MailMicrosoft`, stays in the phone app). */
        const val DEFAULT_AUTHORITY = "https://login.microsoftonline.com/common"
        val DEFAULT_SCOPES = listOf("openid", "profile", "email", "offline_access", "User.Read", "Mail.ReadWrite", "Mail.Send")
    }
}

/**
 * The person's list settings (`PUT settings`). [swipeLeft] / [swipeRight] are the actions as the app uses them: since
 * Mail 1.13 (`swipeV2`) the full ones of `settings.swipe` ([SWIPES_V2]), before the old four ([SWIPES]).
 * [confirmDelete] (Mail 1.13): ask before deleting (swipe and several mails); off: delete at once with "Rückgängig".
 */
data class MSettings(val threads: Boolean, val swipeLeft: String, val swipeRight: String, val confirmDelete: Boolean = false) {
    companion object {
        const val SWIPE_ARCHIVE = "archive"
        const val SWIPE_DELETE = "delete"
        const val SWIPE_READ = "read"
        const val SWIPE_NONE = "none"
        /** Mail 1.13 (`swipeV2`): flag or unflag, choose a folder, into spam. */
        const val SWIPE_FLAG = "flag"
        const val SWIPE_MOVE = "move"
        const val SWIPE_JUNK = "junk"
        /** The old four (`swipeLeft` / `swipeRight`, every server). */
        val SWIPES = listOf(SWIPE_ARCHIVE, SWIPE_DELETE, SWIPE_READ, SWIPE_NONE)
        /** The seven of `settings.swipe` (Mail 1.13), in the order of the settings page. */
        val SWIPES_V2 = listOf(SWIPE_ARCHIVE, SWIPE_DELETE, SWIPE_READ, SWIPE_FLAG, SWIPE_MOVE, SWIPE_JUNK, SWIPE_NONE)
        val DEFAULT = MSettings(threads = true, swipeLeft = SWIPE_ARCHIVE, swipeRight = SWIPE_READ)
    }
}

data class MAccount(
    val id: Long,
    /** gmx | webde | tonline | gmail | outlook | m365 | imap */
    val provider: String,
    val email: String,
    val name: String?,
    /** `#RRGGBB`, null when the server sends none or a bad one. */
    val color: String?,
    /** personal | business */
    val kind: String,
    /** ok | syncing | auth_failed | unreachable */
    val state: String,
    val errorCode: String?,
    val errorAt: Long?,
    /** off | relevant | all */
    val push: String,
    val ai: Boolean,
    /** off | suggest | auto */
    val attachments: String,
    val signature: String?,
    /** The account's picture at the provider (Microsoft only, since Mail 1.1.2), loaded as the plugin's media. */
    val avatar: MAvatar? = null,
    /** Since Mail 1.2.0: the account's calendar and address book side (null from older servers). */
    val calendar: MPimSide? = null,
    val contacts: MPimSide? = null,
    /** Microsoft scopes the account still lacks for calendar and contacts (`Calendars.ReadWrite` …). */
    val missingScopes: List<String> = emptyList(),
) {
    val label: String get() = name?.takeIf { it.isNotBlank() } ?: email

    val microsoft: Boolean get() = provider == PROVIDER_OUTLOOK || provider == PROVIDER_M365

    companion object {
        const val PROVIDER_GMX = "gmx"
        const val PROVIDER_WEBDE = "webde"
        const val PROVIDER_TONLINE = "tonline"
        const val PROVIDER_GMAIL = "gmail"
        const val PROVIDER_OUTLOOK = "outlook"
        const val PROVIDER_M365 = "m365"
        const val PROVIDER_IMAP = "imap"
        const val STATE_OK = "ok"
        const val STATE_SYNCING = "syncing"
        const val STATE_AUTH_FAILED = "auth_failed"
        const val STATE_UNREACHABLE = "unreachable"
        const val KIND_PERSONAL = "personal"
        const val KIND_BUSINESS = "business"
        val PUSH = listOf("off", "relevant", "all")
        val ATTACHMENTS = listOf("off", "suggest", "auto")
    }
}

/** `Account.calendar` / `Account.contacts` (Mail 1.2.0): the account's calendar or address book side. */
data class MPimSide(
    val sync: Boolean,
    /** ok | syncing | auth_failed | unreachable | consent_required | none | off */
    val state: String,
    val readOnly: Boolean,
    val server: String?,
) {
    companion object {
        const val STATE_OK = "ok"
        const val STATE_SYNCING = "syncing"
        const val STATE_AUTH_FAILED = "auth_failed"
        const val STATE_UNREACHABLE = "unreachable"
        const val STATE_CONSENT = "consent_required"
        const val STATE_NONE = "none"
        const val STATE_OFF = "off"
    }
}

/** `Account.avatar`: `{ mediaId, mime }`. */
data class MAvatar(val mediaId: String, val mime: String)

/** `GET providers`: one entry of "Konto hinzufügen". */
data class MProvider(
    val id: String,
    val label: String,
    /** password | app_password | microsoft | imap */
    val auth: String,
    val hintDe: String?,
    val hintEn: String?,
    val help: String?,
) {
    fun hint(lang: String): String? = if (lang == "en") hintEn ?: hintDe else hintDe ?: hintEn

    companion object {
        const val AUTH_PASSWORD = "password"
        const val AUTH_APP_PASSWORD = "app_password"
        const val AUTH_MICROSOFT = "microsoft"
        const val AUTH_IMAP = "imap"
    }
}

data class MServer(val host: String, val port: Int, val security: String)

/** `POST accounts/discover`. */
data class MDiscover(val provider: String?, val auth: String?, val imap: MServer?, val smtp: MServer?, val hintDe: String?, val hintEn: String?)

data class MFolder(
    val id: Long,
    val accountId: Long,
    val name: String,
    val path: String,
    /** inbox | sent | drafts | archive | junk | trash | null */
    val role: String?,
    val parentId: Long?,
    val unread: Int,
    val total: Int,
) {
    companion object {
        const val ROLE_INBOX = "inbox"
        const val ROLE_SENT = "sent"
        const val ROLE_DRAFTS = "drafts"
        const val ROLE_ARCHIVE = "archive"
        const val ROLE_JUNK = "junk"
        const val ROLE_TRASH = "trash"
    }
}

data class MAddress(val name: String?, val email: String) {
    val label: String get() = name?.takeIf { it.isNotBlank() } ?: email
}

/** A mail in a list (`Summary`). */
data class MSummary(
    val id: Long,
    val accountId: Long,
    val folderId: Long?,
    val threadId: Long?,
    val threadCount: Int,
    val from: MAddress,
    val to: List<MAddress>,
    val subject: String,
    val snippet: String,
    val date: Long,
    val unread: Boolean,
    val flagged: Boolean,
    val answered: Boolean,
    val hasAttachments: Boolean,
    /** relevant | other */
    val tab: String,
    val savedToDrive: Boolean,
    val aiSummary: String?,
    /** Since Mail 1.2.0: request | cancel | reply | counter (the label "Einladung"), null for other mails. */
    val invite: String? = null,
) {
    companion object {
        const val TAB_RELEVANT = "relevant"
        const val TAB_OTHER = "other"
        const val TAB_ALL = "all"
    }
}

data class MCounts(val relevant: Int, val other: Int)

/** `GET messages`: a page of a list. */
data class MPage(val items: List<MSummary>, val next: String?, val counts: MCounts?)

/** `GET search`. */
data class MSearchPage(val items: List<MSummary>, val next: String?, val remote: Boolean)

data class MSavedTo(val nodeId: Long, val where: String)

/** Where Drive would put an attachment. */
data class MSuggestion(
    val folderId: Long,
    val areaId: String?,
    val path: String?,
    val where: String?,
    val name: String?,
    val confidence: Double,
    /** rule | learned | ai | kind */
    val reason: String,
)

data class MAttachment(
    val id: Long,
    val name: String,
    val mime: String,
    val size: Long,
    val inline: Boolean,
    val cid: String?,
    val savedTo: MSavedTo?,
    val suggestion: MSuggestion?,
    /** The host's virus scan of the attachment's copy (Mail 1.8, feature `scan`); null when the server says nothing. */
    val scan: MediaScan? = null,
)

data class MUnsubscribe(val url: String?, val mail: String?)

/** `GET messages/<id>`: a mail to read. */
data class MMessage(
    val summary: MSummary,
    val cc: List<MAddress>,
    val bcc: List<MAddress>,
    val replyTo: List<MAddress>,
    /** Cleaned by the server; external pictures as `img/<token>`, embedded ones as `cid:`. */
    val html: String?,
    val text: String?,
    val imagesBlocked: Boolean,
    val trackers: Int,
    val attachments: List<MAttachment>,
    val unsubscribe: MUnsubscribe?,
    /**
     * The body is not here yet: the server did not get it from the provider in time (`text` is the snippet then); the
     * live event `mail` with this mail's id (or its thread's) tells when it is there.
     */
    val bodyMissing: Boolean = false,
    /**
     * Since Mail 1.2.0: the invitation the mail carries (the card above the text), as the server sent it — read by
     * the phone app's calendar part (`MMessage.invite`); GateControl TV leaves it.
     */
    val inviteJson: JsonObject? = null,
) {
    val id: Long get() = summary.id
}

/** `GET/POST ai/<messageId>`: "Kurz gesagt", "Zu tun", answer suggestions. */
data class MAi(val done: Boolean, val summary: String?, val todos: List<MTodo>, val replies: List<MReply>) {
    companion object {
        val NONE = MAi(done = false, summary = null, todos = emptyList(), replies = emptyList())
    }
}

data class MTodo(
    /** question | deadline | event | amount | task */
    val kind: String,
    val text: String,
    /** `YYYY-MM-DD` */
    val date: String?,
    /** `HH:mm` */
    val time: String?,
    val amount: Double?,
    val currency: String?,
    /** Mail 1.19.0: taken over as a task into „Notizen & Aufgaben“ (only then is it there). */
    val taken: Boolean = false,
    /** Its position in the server's list (`POST ai/<id>/todo/<index>`); -1: not known (the order of the list). */
    val index: Int = -1,
) {
    companion object {
        const val QUESTION = "question"
        const val DEADLINE = "deadline"
        const val EVENT = "event"
        const val AMOUNT = "amount"
        const val TASK = "task"
    }
}

data class MReply(val label: String, val text: String)

/** One attachment of a draft as the server lists it. */
data class MDraftAttachment(
    val id: Long,
    val name: String,
    val size: Long,
    val mime: String,
    val asLink: Boolean,
    val url: String?,
    /** Mail 1.8 (`scan`): a forwarded attachment the virus scan blocked goes along marked; the send refuses it. */
    val scan: MediaScan? = null,
)

data class MWarning(val kind: String, val text: String)

data class MDraft(
    val id: Long,
    val accountId: Long,
    val to: List<MAddress>,
    val cc: List<MAddress>,
    val bcc: List<MAddress>,
    val subject: String,
    val html: String,
    val attachments: List<MDraftAttachment>,
    val warnings: List<MWarning>,
)

/** An attachment to send with a draft (`Att`). */
sealed class MAtt {
    /** Already on the draft (kept when the draft is saved again). */
    data class Kept(val id: Long) : MAtt()
    /** Uploaded from the device (plugin media); the name rides along, the media itself has none ([mime] stays here). */
    data class Upload(val mediaId: String, val name: String, val mime: String) : MAtt()
    /** An attachment of the mail being forwarded. */
    data class Forwarded(val messageId: Long, val attachmentId: Long) : MAtt()
    /** A Drive file as a copy or as a link. */
    data class Drive(val nodeId: Long, val asLink: Boolean, val expiresDays: Int? = null, val password: String? = null) : MAtt()
}

/** `POST drafts/<id>/send`. */
data class MSend(val outboxId: Long, val undoUntil: Long?, val sendAt: Long?)

data class MOutboxItem(
    val id: Long,
    val draftId: Long?,
    val accountId: Long?,
    val subject: String,
    val sendAt: Long?,
    /** waiting | sending | failed */
    val state: String,
    val error: String?,
)

/**
 * A suggestion of `GET contacts?q=`: an own contact (`contact`, since Mail 1.2.0, with [contactId]), a group
 * (`group`: [email] empty, its [members] go in), a GateControl person (`person`) or someone written with lately.
 */
data class MContact(
    val name: String?,
    val email: String,
    val source: String,
    val contactId: Long? = null,
    val photo: Boolean = false,
    val groupId: Long? = null,
    val members: List<MAddress> = emptyList(),
) {
    val group: Boolean get() = source == SOURCE_GROUP

    companion object {
        const val SOURCE_CONTACT = "contact"
        const val SOURCE_GROUP = "group"
        /** Someone of this GateControl with a Mail account; `recent`: someone written with lately. */
        const val SOURCE_PERSON = "person"
        const val SOURCE_RECENT = "recent"
    }
}

/** "Zum Ablegen": an attachment the AI was not sure about. */
data class MFilingItem(
    val id: Long,
    val messageId: Long,
    val attachmentId: Long,
    val name: String,
    val from: MAddress?,
    val date: Long?,
    val suggestion: MSuggestion?,
)

/** `GET messages/<id>/attachments/<aid>`: where its file lies. */
data class MAttachmentMedia(
    val mediaId: String,
    val name: String,
    val mime: String,
    val size: Long,
    /** Mail 1.8: the virus scan of the copy (e.g. marked: warn); null when the server says nothing. */
    val scan: MediaScan? = null,
)

/** A picture of a mail's HTML (`img/…`, `cid/…`) as the app got it. */
sealed class MPicture {
    class Got(val bytes: ByteArray, val mime: String) : MPicture()
    /** `409 busy { reason: 'loading' }`: an embedded picture still on its way — ask again after [retryAfter] s. */
    data class Busy(val retryAfter: Int) : MPicture()
    data object None : MPicture()
}

data class MSaveAll(val saved: List<Pair<Long, MSavedTo>>, val failed: List<Pair<Long, String>>)

/** `POST messages/<id>/attachments/<aid>/drive/suggest`. */
data class MSuggest(val suggestion: MSuggestion?, val duplicate: Boolean)

/**
 * Realtime event `mail` `{ kind: 'changed', accountId, folderId }` — since Mail 1.1.2 also with [messageId] (a body
 * the answer did not wait for is there; with [attachmentId]: that attachment) or [threadId]; since Mail 1.8 [draftId].
 */
data class MChanged(
    val accountId: Long?,
    val folderId: Long?,
    val messageId: Long? = null,
    val threadId: Long? = null,
    val attachmentId: Long? = null,
    /** Mail 1.8: the scan of an attachment of this draft changed. */
    val draftId: Long? = null,
)

/**
 * The answer of a bulk action (`messages/flags|move|copy|archive|delete|junk|tab`): the mails as they lie now
 * ([items], in their new folder), since Mail 1.13 also how many there were ([count], after `threads`), their ids
 * before ([ids]), the token to take it back ([undo], move/copy/archive/delete/junk) and the mails deleted for good
 * ([purged], they lay in the trash).
 */
data class MBulkDone(
    val items: List<MSummary>,
    val count: Int,
    val ids: List<Long>,
    val undo: MBulkUndo?,
    val purged: List<Long>,
)

/** `undo` of a bulk answer (Mail 1.13): `POST messages/undo { token }` within two minutes. */
data class MBulkUndo(val token: String, val kind: String, val count: Int, val expiresAt: Long?)

/** `POST messages/undo`: how many came back (copies: deleted), how many not, the mails as they lie again. */
data class MUndone(val kind: String?, val restored: Int, val failed: Int, val items: List<MSummary>)

/** `GET messages/ids` (Mail 1.13): the ids of every mail of a list, newest first, at most [max]. */
data class MIds(val ids: List<Long>, val total: Int, val max: Int, val truncated: Boolean)
