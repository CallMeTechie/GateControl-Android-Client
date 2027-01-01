package com.gatecontrol.android.remotefiles

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.gatecontrol.android.chat.ChatShareRules
import com.gatecontrol.android.gatedrop.GateDropJson
import com.gatecontrol.android.gatedrop.GateDropSaver
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** A file of the phone to send; [name] comes from another app and is checked like foreign text. */
interface FilesSource {
    val name: String
    /** The number of bytes; it has to be known before the first one is sent. */
    fun size(): Long
    fun open(): InputStream
}

/** What goes up: [file] null = an empty folder; [folders] = the folders it lies in, from the chosen one on. */
class UpItem(val file: FilesSource?, val folders: List<String> = emptyList())

/** Where downloads go. */
interface FilesStore {
    /** How many bytes a download may bring; what the phone needs for itself is not counted. */
    fun room(): Long

    /** null: the phone gives no place. */
    fun create(name: String): Pending?

    /** Written under a mark of the system („pending“): no other app sees it before [publish]. */
    interface Pending {
        val uri: String
        val name: String
        fun open(): OutputStream
        fun publish(): Boolean
        fun discard()
    }
}

/** Downloads/GateControl through MediaStore, like GateDrop: no storage permission, two files of one name get a number. */
@Singleton
class DownloadsStore @Inject constructor(private val saver: GateDropSaver, @ApplicationContext private val context: Context) : FilesStore {
    override fun room(): Long = (StatFs(Environment.getExternalStorageDirectory().path).availableBytes - RESERVE).coerceAtLeast(0)

    override fun create(name: String): FilesStore.Pending? {
        val safe = safeName(name)
        val p = saver.create(safe, mime(safe)) ?: return null
        return object : FilesStore.Pending {
            override val uri = p.uri.toString()
            override val name: String get() = shown(p.uri) ?: safe
            override fun open() = p.open()
            override fun publish() = p.publish() != null
            override fun discard() = p.discard()
        }
    }

    /** The name the phone gave it („bild (1).png“). */
    private fun shown(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    companion object {
        /** Below this Android itself gets into trouble. */
        const val RESERVE = 500L * 1024 * 1024

        /**
         * A name of the device as one the phone takes: no path, nothing invisible or turning, no leading dot, and no row of
         * blanks that could push the real ending out of sight („rechnung.pdf          .apk“).
         */
        fun safeName(name: String): String {
            val plain = FilesKit.plainName(name)
            return GateDropJson.safeName(plain, "datei").trimEnd('.', ' ').ifBlank { "datei" }
        }

        /**
         * The type by the end of the name. Whatever Android does not know stays „unknown“: with a type that does not
         * fit, it would add an ending of its own.
         */
        fun mime(name: String): String =
            name.substringAfterLast('.', "").lowercase().takeIf { it.isNotEmpty() }?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) } ?: "application/octet-stream"
    }
}

/** A `content://` address the person chose in a dialog of Android or another app shared. */
class UriSource(private val resolver: ContentResolver, val uri: Uri, override val name: String, private val known: Long?) : FilesSource {
    override fun size(): Long {
        val exact = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()?.takeIf { it >= 0 }
        if (exact != null) return exact
        known?.takeIf { it > 0 }?.let { return it }
        // the other app does not say: read it once
        return open().use { input ->
            var n = 0L
            val buf = ByteArray(64 * 1024)
            while (true) {
                val got = input.read(buf)
                if (got < 0) break
                n += got
                if (n > MAX_FILE) throw FilesFault("too_large")
            }
            n
        }
    }

    override fun open(): InputStream = resolver.openInputStream(uri) ?: throw IOException("not readable")

    companion object {
        const val MAX_FILE = 10L * 1024 * 1024 * 1024
    }
}

/** What Android's dialogs and other apps hand over, as [UpItem]s. Reads names and sizes; call it off the main thread. */
class PhoneFiles(private val context: Context) {
    private val resolver get() = context.contentResolver

    /**
     * May this address be read for the person? Only `content://`. Chosen in Android's dialog ([shared] false) also the
     * Drive of this app, which stands there as a place; shared by another app never anything of this app.
     */
    fun allowed(uri: Uri, shared: Boolean): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        if (!shared && uri.authority == context.packageName + ".drive.documents") return true
        return ChatShareRules.acceptable(uri.scheme, uri.authority, context.packageName)
    }

    fun files(uris: List<Uri>, unnamed: String): List<UpItem> = uris.map { uri ->
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                    size = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getLong(it) }
                }
            }
        }
        UpItem(UriSource(resolver, uri, remoteName(name, unnamed), size))
    }

    /** A folder chosen in Android's dialog with all that is in it. */
    fun folder(tree: Uri): List<UpItem> {
        val out = mutableListOf<UpItem>()
        val top = DocumentsContract.getTreeDocumentId(tree)
        val name = runCatching {
            resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, top), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        walk(tree, top, listOf(remoteName(name, "ordner")), out, mutableSetOf())
        return out
    }

    private fun walk(tree: Uri, id: String, folders: List<String>, out: MutableList<UpItem>, seen: MutableSet<String>) {
        if (!seen.add(id)) return // a provider that leads in a circle
        if (folders.size > 64) throw FilesFault("phone_folder")
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE)
        val inside = mutableListOf<Pair<String, String>>()
        var n = 0
        val c = try {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), cols, null, null, null)
        } catch (_: Exception) {
            null
        } ?: throw FilesFault("phone_folder")
        try {
          c.use {
            while (it.moveToNext()) {
                val child = it.getString(0) ?: continue
                val name = remoteName(it.getString(1), "datei")
                n++
                if (it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    inside += child to name
                } else {
                    val size = if (it.isNull(3)) null else it.getLong(3)
                    out += UpItem(UriSource(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, child), name, size), folders)
                }
                if (out.size + inside.size > MAX_FILES || Thread.interrupted()) throw FilesFault("phone_many")
            }
          }
        } catch (_: RuntimeException) {
            throw FilesFault("phone_folder") // the other app broke off in the middle of its list
        }
        if (n == 0) out += UpItem(null, folders)
        inside.forEach { (child, name) -> walk(tree, child, folders + name, out, seen) }
    }

    companion object {
        const val MAX_FILES = 20_000

        /** The name another app gives, as one that may stand on the device: only its last part, nothing invisible. */
        fun remoteName(v: String?, unnamed: String): String {
            val s = FilesKit.plainName(v.orEmpty().substringAfterLast('/')).trim()
            return if (s.isEmpty() || s == "." || s == "..") unnamed else s
        }
    }
}
