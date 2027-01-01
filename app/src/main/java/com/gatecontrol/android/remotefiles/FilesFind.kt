package com.gatecontrol.android.remotefiles

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Names below the folder that is shown. The server only searches while somebody asks. */
class FilesFind(private val core: FilesCore) {
    private var job: Job? = null
    private var search: String? = null
    private var where: Where? = null

    fun open() {
        val s = core.now
        if (s.dir == null || s.fault != null || s.bin != null) return
        where = core.here()
        core.set { copy(picked = emptySet(), find = FindUi(folderName)) }
    }

    /** Nobody asks any more: the search on the server ends. */
    fun halt() {
        job?.cancel()
        job = null
        val id = search
        search = null
        val w = where
        if (id != null && w != null && !core.now.over) {
            core.scope.launch {
                try {
                    core.act(w, "find_stop", "search" to id)
                } catch (_: FilesFault) {
                    // it ends by itself
                }
            }
        }
        core.set { copy(find = find?.copy(on = false)) }
    }

    fun none() {
        halt()
        core.set { copy(find = null) }
    }

    fun seek(raw: String) {
        val text = raw.trim().take(100)
        val w = where ?: return
        if (text.isEmpty() || core.now.find == null) return
        halt()
        core.set { copy(find = FindUi(find!!.name, text, on = true)) }
        job = core.scope.launch {
            try {
                val id = FilesJson.key(core.act(w, "find", "text" to text, "hidden" to core.now.hidden), "search") ?: throw FilesFault("other")
                search = id
                while (true) {
                    val r = FilesJson.find(core.act(w, "find_go", "search" to id))
                    core.set { copy(find = find?.let { f -> f.copy(items = (f.items + r.found).distinctBy { it.dir to it.id }, step = r, on = !r.done) }) }
                    if (r.done) break
                }
                search = null
            } catch (e: FilesFault) {
                search = null
                core.set { copy(find = find?.copy(on = false, error = e.code)) }
            }
        }
    }

    /** The same search once more, after something changed. */
    fun again() {
        core.now.find?.text?.takeIf { it.isNotEmpty() }?.let(::seek)
    }
}
