package com.gatecontrol.android.account

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Finds lists that ask the server and keep the answer without the common guard for a change of the sign-in
 * (`SetupRepository.withSignIn` / `keep`, core/data SignIn.kt). Red for a new one? Wrap its requests in `withSignIn`,
 * store through `keep`, and implement `KeepsSignInData` when it outlives the request (then FormerSignInCleanup).
 */
class SignInGuardTest {

    /** Singletons with the server behind them that keep something, without the guard: only with a reason. */
    private val known = mapOf(
        // Requests and bodies of the former sign-in are refused by the network layer (AuthInterceptor) for all of these.
        // Files named by an id or address of the server, no list:
        "ChatMediaStore" to "pictures by their media id; ChatRepository empties it with the chats",
        "HomeCameraMedia" to "a clip being shared, deleted after it",
        "MailAvatars" to "pictures, deleted with MailCache",
        "AvatarLoader" to "pictures by their full address",
        "DrivePreviews" to "pictures by server, file and revision",
        // Own handling of a change:
        "RemoteFiles" to "closes its session on `revision`, checks RemoteApi.still",
        "TermSessions" to "ends its sessions on `revision`, checks RemoteApi.still",
        "ScreenShareRepository" to "one running screen share, ended with the sign-in (`changed`)",
        "GateDropRepository" to "sends run under GateDropStore's sign-in (GateDropSendWorker), the lists are the store's, per sign-in",
        "DriveOfflineStore" to "watchAccount() on `revision`",
        // Memory only, emptied after a change (`changed`, FormerSignInCleanup):
        "DriveLive" to "the last `me`", "DriveFiling" to "one suggestion", "DriveOffline" to "the marks",
        "DriveLocal" to "which file here is which number in Drive", "DriveNodeResolver" to "nodes by id",
        // The phone's own files:
        "DriveScanner" to "a scan on its way to DriveTransfers (which remembers the sign-in)",
        "DeviceFiles" to "asks Drive whether a name is there",
        "DriveOps" to "the jobs of Drive, emptied with `changed`",
        // Its own handling:
        "DriveVaultLocalJobs" to "each job runs under the sign-in it was asked for (`signIn`), ended with `changed`",
        "MediaServerSources" to "told of every switch (MediaServerSwitch) and asks anew; an access counts only for the person the list names",
        // Nothing of a person:
        "DriveVaultSession" to "which keys of a vault this phone knows, by the vault's own random id; the keys themselves go with every lock. Two people on one phone with the same vault share which devices were compared",
        "TrustedNetworkMonitor" to "the phone's own networks",
        "ApkUpdater" to "the app's own update",
    )

    private val singleton = Regex("""@Singleton\s+(?:open |internal )?class (\w+)(?: @Inject)?(?: internal| private)? constructor\(""")
    private val asks = Regex(""":\s*(?:dagger\.Lazy<|Provider<)?(?:\w+Api|ApiClientProvider|FamiliePluginCalls)\b""")
    private val keeps = Regex("""MutableStateFlow|\.putString\(|writeText|writeBytes|storage\.write|\.edit \{|startWrite|cache\.put|store\.save""")
    private val guard = Regex("""withSignIn[(<]|signedIn \{""")

    /** The classes of [source] that ask, keep and do not guard. */
    private fun unguarded(source: String): List<String> {
        val classes = singleton.findAll(source).toList()
        return classes.mapIndexedNotNull { i, m ->
            val body = source.substring(m.range.first, classes.getOrNull(i + 1)?.range?.first ?: source.length)
            m.groupValues[1].takeIf { asks.containsMatchIn(body) && keeps.containsMatchIn(body) && !guard.containsMatchIn(body) }
        }
    }

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private val sources: List<File> = (listOf(File(root, "app")) + File(root, "core").listFiles().orEmpty())
        .map { File(it, "src/main/java") }.filter { it.isDirectory }
        .flatMap { d -> d.walkTopDown().filter { it.isFile && it.extension == "kt" } }

    @Test
    fun `every list that keeps answers of the server guards against a change of the sign-in`() {
        val found = sources.flatMap { unguarded(it.readText()) }.toSet()
        assertEquals(emptySet<String>(), found - known.keys, "asks the server and keeps the answer without withSignIn")
        assertEquals(emptySet<String>(), known.keys - found, "no longer needs its exception")
    }

    @Test
    fun `a new list without the guard is found`() {
        val list = """
            @Singleton
            class NewListRepository @Inject constructor(
                private val api: FamilieApi,
            ) {
                private val _list = MutableStateFlow<List<String>>(emptyList())
                suspend fun refresh() { _list.value = api.things() }
            }"""
        assertEquals(listOf("NewListRepository"), unguarded(list))
        // also with a constructor of its own for the tests
        assertEquals(listOf("NewListRepository"), unguarded(list.replace(" @Inject constructor(", " internal constructor(")))
        assertEquals(emptyList<String>(), unguarded(list.replace("{ _list.value = api.things() }", "= setup.withSignIn(changed = {}) { s -> val r = api.things(); setup.keep(s) { _list.value = r } }")))
    }

    @Test
    fun `whatever keeps something of a sign-in is cleaned after a change`() {
        val keepers = sources.flatMap { f ->
            Regex("""class (\w+)(?: @Inject)?(?: internal| private)? constructor\((?:(?!\nclass |\n\) )[\s\S])*?\n\) : [^{]*\bKeepsSignInData\b""").findAll(f.readText()).map { it.groupValues[1] }
        }.toSet()
        val cleanup = File(root, "app/src/main/java/com/gatecontrol/android/account/FormerSignInCleanup.kt").readText()
        val injected = Regex("""(\w+): (\w+),""").findAll(cleanup).associate { it.groupValues[2] to it.groupValues[1] }
        val cleaned = cleanup.substringAfter("listOf(").substringBefore(")").split(",").map { it.trim() }.toSet()
        assertTrue(keepers.size >= 14, "found: $keepers")
        assertEquals(emptySet<String>(), keepers.filter { injected[it] !in cleaned }.toSet(), "not in FormerSignInCleanup")
    }
}
