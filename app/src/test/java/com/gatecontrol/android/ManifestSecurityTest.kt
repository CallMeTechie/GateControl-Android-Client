package com.gatecontrol.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards security-relevant manifest/source decisions that no ViewModel test
 * can see. Gradle runs unit tests with the module directory as working dir.
 */
class ManifestSecurityTest {

    private val androidNs = "http://schemas.android.com/apk/res/android"

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("$path not found from ${File(".").absolutePath}")

    private val manifest: Element by lazy {
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(moduleFile("src/main/AndroidManifest.xml"))
            .documentElement
    }

    private fun components(tag: String): List<Element> {
        val nodes = manifest.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.androidAttr(name: String): String = getAttributeNS(androidNs, name)

    @Test
    fun `tile action activity is not exported`() {
        val tileActivity = components("activity")
            .firstOrNull { it.androidAttr("name").endsWith("TileActionActivity") }
        assertNotNull(tileActivity, "TileActionActivity must be declared")
        assertEquals("false", tileActivity!!.androidAttr("exported"))
        assertEquals(0, tileActivity.getElementsByTagName("intent-filter").length)
    }

    @Test
    fun `quick action activity is not exported and has no intent filter`() {
        val activity = components("activity")
            .firstOrNull { it.androidAttr("name").endsWith("QuickActionActivity") }
        assertNotNull(activity, "QuickActionActivity must be declared")
        assertEquals("false", activity!!.androidAttr("exported"))
        assertEquals(0, activity.getElementsByTagName("intent-filter").length)
    }

    @Test
    fun `quick action tiles can only be bound by the system`() {
        val tiles = components("service").filter { it.androidAttr("name").contains("QuickActionTile") }
        assertEquals(3, tiles.size)
        tiles.forEach { assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", it.androidAttr("permission")) }
    }

    @Test
    fun `exported MainActivity no longer handles tile extras`() {
        val source = moduleFile("src/main/java/com/gatecontrol/android/MainActivity.kt").readText()
        assertFalse(source.contains("TILE_ACTION"), "MainActivity must not act on tile extras")
        assertFalse(source.contains("getStringExtra"), "MainActivity must not act on intent extras")
        assertFalse(source.contains("tunnelConnector"), "MainActivity must not connect the VPN itself")
    }

    @Test
    fun `company sign-in redirect is only gatecontrol signin and stays out of recents`() {
        val activity = components("activity").firstOrNull { it.androidAttr("name").endsWith("SigninRedirectActivity") }
        assertNotNull(activity, "SigninRedirectActivity must be declared")
        assertEquals("true", activity!!.androidAttr("excludeFromRecents"))
        val data = activity.getElementsByTagName("data")
        assertEquals(1, data.length)
        val d = data.item(0) as Element
        assertEquals("gatecontrol", d.androidAttr("scheme"))
        assertEquals("signin", d.androidAttr("host"))
        val source = moduleFile("src/main/java/com/gatecontrol/android/SigninRedirectActivity.kt").readText()
        assertFalse(source.contains("getStringExtra"), "the redirect must not act on intent extras")
    }

    @Test
    fun `install permission only in the GitHub build, never in the main manifest (Play)`() {
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertFalse("android.permission.REQUEST_INSTALL_PACKAGES" in permissions)
        // the GitHub build's own manifest holds exactly this one permission and nothing else
        val github = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(moduleFile("src/github/AndroidManifest.xml")).documentElement
        val all = github.getElementsByTagName("*")
        val tags = (0 until all.length).map { (all.item(it) as Element).tagName }
        assertEquals(listOf("uses-permission"), tags)
        assertEquals("android.permission.REQUEST_INSTALL_PACKAGES", (all.item(0) as Element).androidAttr("name"))
        // and it is merged for gc.distribution=github only
        val gradle = moduleFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("if (gcDistribution == \"github\") variant.sources.manifests.addStaticManifestFile(\"src/github/AndroidManifest.xml\")"))
    }

    @Test
    fun `all files access only in its own manifest, merged for GitHub or on request for Play`() {
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertFalse("android.permission.MANAGE_EXTERNAL_STORAGE" in permissions, "never in the main manifest (Play refuses it without a declaration)")
        val own = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(moduleFile("src/allfiles/AndroidManifest.xml")).documentElement
        val all = own.getElementsByTagName("*")
        val tags = (0 until all.length).map { (all.item(it) as Element).tagName }
        assertEquals(listOf("uses-permission"), tags)
        assertEquals("android.permission.MANAGE_EXTERNAL_STORAGE", (all.item(0) as Element).androidAttr("name"))
        val gradle = moduleFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("val gcAllFiles = gcDistribution == \"github\" || providers.gradleProperty(\"gc.playAllFiles\").getOrElse(\"false\") == \"true\""))
        assertTrue(gradle.contains("if (gcAllFiles) variant.sources.manifests.addStaticManifestFile(\"src/allfiles/AndroidManifest.xml\")"))
    }

    @Test
    fun `screen sharing only in its own manifest, merged for GitHub or on request for Play`() {
        // never in the main manifest: Play refuses an upload with a mediaProjection service until its declaration is in
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertFalse("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" in permissions)
        assertTrue(components("service").none { it.androidAttr("name").endsWith("ScreenShareService") })
        val own = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(moduleFile("src/screenshare/AndroidManifest.xml")).documentElement
        val perms = own.getElementsByTagName("uses-permission")
        assertEquals(1, perms.length)
        assertEquals("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION", (perms.item(0) as Element).androidAttr("name"))
        val services = own.getElementsByTagName("service")
        assertEquals(1, services.length)
        val service = services.item(0) as Element
        assertEquals("com.gatecontrol.android.remote.ScreenShareService", service.androidAttr("name"))
        assertEquals("mediaProjection", service.androidAttr("foregroundServiceType"))
        assertEquals("false", service.androidAttr("exported"))
        val gradle = moduleFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("val gcScreenShare = gcDistribution == \"github\" || providers.gradleProperty(\"gc.playScreenShare\").getOrElse(\"false\") == \"true\""))
        assertTrue(gradle.contains("if (gcScreenShare) variant.sources.manifests.addStaticManifestFile(\"src/screenshare/AndroidManifest.xml\")"))
        // the card follows the same switch
        assertTrue(gradle.contains("buildConfigField(\"boolean\", \"SCREEN_SHARE\", screenShare.toString())"))
        // the release workflow passes the repo variable PLAY_SCREEN_SHARE (default off)
        val release = moduleFile("../.github/workflows/release.yml").readText()
        assertTrue(release.contains("PLAY_SCREEN_SHARE: ${'$'}{{ vars.PLAY_SCREEN_SHARE == 'true' }}"))
        assertTrue(release.contains("-Pgc.playScreenShare=\"${'$'}PLAY_SCREEN_SHARE\""))
    }

    @Test
    fun `screen control only in the GitHub build, bindable by Android only, no accessibility tool`() {
        // decision 4: the Play build only shows the screen — nothing of the accessibility service in the main manifest,
        // the main sources or the main resources
        assertTrue(components("service").none { it.androidAttr("permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE" })
        assertTrue(components("service").none { it.androidAttr("name").endsWith("GcScreenControlService") })
        val mainSrc = moduleFile("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(mainSrc.none { it.readText().contains(": AccessibilityService()") }, "no AccessibilityService in main")
        assertTrue(mainSrc.none { it.readText().contains("import android.accessibilityservice.") }, "no accessibility API in main")
        assertFalse(moduleFile("src/main/res/xml").listFiles().orEmpty().any { it.readText().contains("<accessibility-service") })

        val own = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(moduleFile("src/screencontrol/AndroidManifest.xml")).documentElement
        assertEquals(0, own.getElementsByTagName("uses-permission").length, "no permission of its own")
        val services = own.getElementsByTagName("service")
        assertEquals(1, services.length)
        val service = services.item(0) as Element
        assertEquals("com.gatecontrol.android.remote.control.GcScreenControlService", service.androidAttr("name"))
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", service.androidAttr("permission"))
        assertEquals("true", service.androidAttr("exported"), "Android binds it from outside; the permission keeps others out")
        val actions = service.getElementsByTagName("action")
        assertEquals(1, actions.length)
        assertEquals("android.accessibilityservice.AccessibilityService", (actions.item(0) as Element).androidAttr("name"))
        val meta = service.getElementsByTagName("meta-data").item(0) as Element
        assertEquals("@xml/gc_screen_control", meta.androidAttr("resource"))

        // the configuration: gestures and the focused field only — never an accessibility tool, no key events
        val cfg = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(moduleFile("src/screencontrol/res/xml/gc_screen_control.xml")).documentElement
        assertEquals("accessibility-service", cfg.tagName)
        assertEquals("true", cfg.androidAttr("canPerformGestures"))
        assertEquals("", cfg.androidAttr("isAccessibilityTool"), "Play allows isAccessibilityTool only for aids for disabilities")
        assertEquals("", cfg.androidAttr("canRequestFilterKeyEvents"))
        assertFalse(cfg.androidAttr("accessibilityFlags").contains("flagRequestFilterKeyEvents"))
        assertEquals("@string/screen_control_service_description", cfg.androidAttr("description"))
        // the service class lives next to its manifest, never in main
        assertTrue(moduleFile("src/screencontrol/java/com/gatecontrol/android/remote/control/GcScreenControlService.kt").exists())

        // Gradle merges manifest, code and resources for the GitHub build only; BuildConfig follows the same rule
        val gradle = moduleFile("build.gradle.kts").readText()
        assertTrue(gradle.contains("val gcScreenControl = gcDistribution == \"github\"\n"))
        assertTrue(gradle.contains("if (gcScreenControl) {"))
        assertTrue(gradle.contains("variant.sources.manifests.addStaticManifestFile(\"src/screencontrol/AndroidManifest.xml\")"))
        assertTrue(gradle.contains("variant.sources.kotlin?.addStaticSourceDirectory(\"src/screencontrol/java\")"))
        assertTrue(gradle.contains("variant.sources.res?.addStaticSourceDirectory(\"src/screencontrol/res\")"))
        assertTrue(gradle.contains("buildConfigField(\"boolean\", \"SCREEN_CONTROL\", (distribution == \"github\").toString())"))
        assertFalse(gradle.contains("playScreenControl"), "no switch for Play (decision 4)")
    }

    @Test
    fun `the files of the phone are handed out per intent only, never the app's own`() {
        val provider = components("provider").firstOrNull { it.androidAttr("name").endsWith("DeviceFileProvider") }
        assertNotNull(provider, "DeviceFileProvider must be declared")
        assertEquals("false", provider!!.androidAttr("exported"))
        assertEquals("true", provider.androidAttr("grantUriPermissions"))
        val paths = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(moduleFile("src/main/res/xml/device_file_paths.xml")).documentElement
        val all = paths.getElementsByTagName("*")
        assertEquals(1, all.length, "exactly one path")
        val p = all.item(0) as Element
        assertEquals("root-path", p.tagName)
        assertEquals("storage/", p.getAttribute("path"), "only the shared storage below /storage")
    }

    @Test
    fun `trusted WLANs declare the location permissions Android needs for the SSID`() {
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        // Fine needs coarse alongside on Android 12+; background for SSIDs while the app is not in use.
        assertTrue("android.permission.ACCESS_FINE_LOCATION" in permissions)
        assertTrue("android.permission.ACCESS_COARSE_LOCATION" in permissions)
        assertTrue("android.permission.ACCESS_BACKGROUND_LOCATION" in permissions)
    }

    @Test
    fun `every specialUse foreground service declares its subtype`() {
        val specialUse = components("service")
            .filter { it.androidAttr("foregroundServiceType").contains("specialUse") }
        assertTrue(specialUse.isNotEmpty())
        for (service in specialUse) {
            val props = service.getElementsByTagName("property")
            val subtype = (0 until props.length).map { props.item(it) as Element }
                .firstOrNull { it.androidAttr("name") == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" }
            assertNotNull(subtype, "${service.androidAttr("name")} lacks PROPERTY_SPECIAL_USE_FGS_SUBTYPE")
            assertTrue(subtype!!.androidAttr("value").isNotBlank())
        }
    }

    @Test
    fun `the media playback service is private, of type mediaPlayback, its player has picture-in-picture`() {
        // Medien (stage 4c, question 29 a): lock screen and headphones through the session in the notification
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertTrue("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" in permissions)
        val service = components("service").firstOrNull { it.androidAttr("name").endsWith("media.MediaPlaybackService") }
        assertNotNull(service, "MediaPlaybackService must be declared")
        assertEquals("false", service!!.androidAttr("exported"))
        assertEquals("mediaPlayback", service.androidAttr("foregroundServiceType"))
        val player = components("activity").first { it.androidAttr("name").endsWith("ui.media.MediaPlayerActivity") }
        assertEquals("false", player.androidAttr("exported"))
        assertEquals("true", player.androidAttr("supportsPictureInPicture"))
        assertTrue(player.androidAttr("configChanges").contains("orientation"), "a turn does not make the player anew")
    }

    @Test
    fun `push service is a non-exported specialUse service with its subtype`() {
        val push = components("service").firstOrNull { it.androidAttr("name").endsWith("push.PushService") }
        assertNotNull(push, "PushService must be declared")
        assertEquals("false", push!!.androidAttr("exported"))
        assertEquals("specialUse", push.androidAttr("foregroundServiceType"))
        val props = push.getElementsByTagName("property")
        val subtype = (0 until props.length).map { props.item(it) as Element }
            .first { it.androidAttr("name") == "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" }
        assertTrue(subtype.androidAttr("value").contains("without Google services"))
    }

    @Test
    fun `vault files are never shared as files - the share provider is private and serves memory only`() {
        // Drive plugin 1.22: "Mit anderer App öffnen" hands out a memory file through this provider, never a cache file
        val p = components("provider").first { it.androidAttr("name").endsWith("DriveVaultShareProvider") }
        assertEquals("false", p.androidAttr("exported"))
        assertEquals("true", p.androidAttr("grantUriPermissions"))
        assertEquals(0, p.getElementsByTagName("intent-filter").length)
        val xml = moduleFile("src/main/res/xml/file_paths.xml").readText()
        assertFalse(xml.contains("drive-vault"), "no vault folder of the cache is shareable")
        val viewer = moduleFile("src/main/java/com/gatecontrol/android/ui/drive/DriveVaultViewer.kt").readText()
        assertTrue(viewer.contains("SecureScreenEffect()"), "the viewer keeps screenshots out")
        assertTrue(viewer.contains("SecureFlagPolicy.SecureOn"), "the viewer's own window (a dialog) is secure by itself")
        // the video plays in Drive's player (DriveVideoSurface), asked for a secure surface
        assertTrue(viewer.contains("secure = true"), "the video surface too")
        val player = moduleFile("src/main/java/com/gatecontrol/android/ui/drive/DriveMediaViewer.kt").readText()
        assertTrue(player.contains("if (secure) (videoSurfaceView as? SurfaceView)?.setSecure(true)"), "the player makes its surface secure when asked")
        val screen = moduleFile("src/main/java/com/gatecontrol/android/ui/drive/DriveVaultScreen.kt").readText()
        assertFalse(screen.contains("openFile("), "a vault file is never handed to openFile (a cache file for another app)")
    }

    @Test
    fun `push receiver and open activity are not exported`() {
        val receiver = components("receiver").first { it.androidAttr("name").endsWith("PushActionReceiver") }
        assertEquals("false", receiver.androidAttr("exported"))
        assertEquals(0, receiver.getElementsByTagName("intent-filter").length)
        val activity = components("activity").first { it.androidAttr("name").endsWith("PushOpenActivity") }
        assertEquals("false", activity.androidAttr("exported"))
        assertEquals(0, activity.getElementsByTagName("intent-filter").length)
    }

    @Test
    fun `the reminder alarm of Notizen und Aufgaben - its receiver is private, exact alarms only by the user's own switch`() {
        val receiver = components("receiver").first { it.androidAttr("name").endsWith("NotizenReminderReceiver") }
        assertEquals("false", receiver.androidAttr("exported"))
        assertEquals(0, receiver.getElementsByTagName("intent-filter").length)
        // the system's broadcasts after which Android has dropped or shifted the alarms
        val system = components("receiver").first { it.androidAttr("name").endsWith("NotizenReminderSystemReceiver") }
        val actions = system.getElementsByTagName("action").let { l -> (0 until l.length).map { (l.item(it) as org.w3c.dom.Element).androidAttr("name") } }.toSet()
        assertEquals(
            setOf(
                "android.intent.action.BOOT_COMPLETED",
                "android.intent.action.MY_PACKAGE_REPLACED",
                "android.intent.action.TIMEZONE_CHANGED",
                "android.intent.action.TIME_SET",
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            ),
            actions,
        )
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertTrue("android.permission.SCHEDULE_EXACT_ALARM" in permissions)
        // USE_EXACT_ALARM is for alarm clocks and calendars only (Google Play): never
        assertFalse("android.permission.USE_EXACT_ALARM" in permissions)
    }

    @Test
    fun `push permissions are declared`() {
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertTrue("android.permission.POST_NOTIFICATIONS" in permissions)
        assertTrue("android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in permissions)
        assertTrue("android.permission.FOREGROUND_SERVICE_SPECIAL_USE" in permissions)
        // Hausalarm: the channel's break-through of „Nicht stören“ needs the access; never a full-screen intent
        // (Android 14+ / Google Play: alarm clocks and calls only)
        assertTrue("android.permission.ACCESS_NOTIFICATION_POLICY" in permissions)
        assertFalse("android.permission.USE_FULL_SCREEN_INTENT" in permissions)
    }

    @Test
    fun `familie receivers and activities are not exported`() {
        listOf("FamilieActionReceiver", "GeofenceReceiver").forEach { name ->
            val receiver = components("receiver").first { it.androidAttr("name").endsWith(name) }
            assertEquals("false", receiver.androidAttr("exported"), name)
            assertEquals(0, receiver.getElementsByTagName("intent-filter").length, name)
        }
        listOf("FamilieOpenActivity", "FamilieLocateActivity").forEach { name ->
            val activity = components("activity").first { it.androidAttr("name").endsWith(name) }
            assertEquals("false", activity.androidAttr("exported"), name)
            assertEquals(0, activity.getElementsByTagName("intent-filter").length, name)
        }
    }

    @Test
    fun `file provider only exposes the export directory and opened chat files`() {
        val xml = moduleFile("src/main/res/xml/file_paths.xml").readText()
        assertFalse(xml.contains("path=\".\""), "whole cache dir must not be shared")
        assertTrue(xml.contains("path=\"export/\""))
        assertTrue(xml.contains("path=\"chat-open/\""))
        assertTrue(xml.contains("path=\"camera/\""), "camera captures only in their own directory")
        assertFalse(xml.contains("chat-media"), "the chat media cache stays private")
        assertFalse(xml.contains("files-path"), "nothing of the private files dir")
        // the update APK of the GitHub build in its own directory only
        assertTrue(xml.contains("<cache-path name=\"update\" path=\"update/\" />"))
    }

    @Test
    fun `chat notification receiver is not exported, the share target is off until the server offers chats`() {
        val receiver = components("receiver").first { it.androidAttr("name").endsWith("ChatActionReceiver") }
        assertEquals("false", receiver.androidAttr("exported"))
        assertEquals(0, receiver.getElementsByTagName("intent-filter").length)
        val share = components("activity").first { it.androidAttr("name").endsWith("ChatShareActivity") }
        assertEquals("false", share.androidAttr("exported"), "only its aliases are share sheet entries")
        assertEquals(0, share.getElementsByTagName("intent-filter").length, "no third entry beside the aliases")
        val aliases = components("activity-alias").filter { it.androidAttr("targetActivity") == ".chat.ChatShareActivity" }
        assertEquals(
            com.gatecontrol.android.chat.ChatShareTarget.entries.map { it.alias }.toSet(),
            aliases.map { "com.gatecontrol.android" + it.androidAttr("name") }.toSet(),
        )
        aliases.forEach { alias ->
            val name = alias.androidAttr("name")
            assertEquals("true", alias.androidAttr("exported"), name)
            assertEquals("false", alias.androidAttr("enabled"), "$name: switched on at runtime only with GateDrop or the chats")
            assertTrue(alias.androidAttr("label").startsWith("@string/share_target_label_"), name)
            val actions = alias.getElementsByTagName("action").let { n -> (0 until n.length).map { (n.item(it) as Element).androidAttr("name") } }.toSet()
            assertEquals(setOf("android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"), actions, name)
        }
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertTrue("android.permission.RECORD_AUDIO" in permissions)
    }

    @Test
    fun `favourites may call straight away, telephony stays optional for tablets`() {
        val permissions = components("uses-permission").map { it.androidAttr("name") }
        assertTrue("android.permission.CALL_PHONE" in permissions)
        val telephony = components("uses-feature").firstOrNull { it.androidAttr("name") == "android.hardware.telephony" }
        assertNotNull(telephony, "CALL_PHONE implies telephony: declare it optional")
        assertEquals("false", telephony!!.androidAttr("required"))
    }

    @Test
    fun `chat bubble activity is not exported and can be embedded as a bubble`() {
        val bubble = components("activity").first { it.androidAttr("name").endsWith("ChatBubbleActivity") }
        assertEquals("false", bubble.androidAttr("exported"))
        assertEquals(0, bubble.getElementsByTagName("intent-filter").length)
        assertEquals("true", bubble.androidAttr("allowEmbedded"))
        assertEquals("true", bubble.androidAttr("resizeableActivity"))
        assertEquals("always", bubble.androidAttr("documentLaunchMode"))
    }

    @Test
    fun `sharing shortcuts target the share activity with the chat category`() {
        val main = components("activity").first { it.androidAttr("name").endsWith(".MainActivity") }
        val meta = main.getElementsByTagName("meta-data").let { n -> (0 until n.length).map { n.item(it) as Element } }
        assertTrue(meta.any { it.androidAttr("name") == "android.app.shortcuts" && it.androidAttr("resource") == "@xml/shortcuts" })
        val xml = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(moduleFile("src/main/res/xml/shortcuts.xml")).documentElement
        assertEquals(0, xml.getElementsByTagName("shortcut").length, "no static shortcuts")
        val targets = xml.getElementsByTagName("share-target").let { n -> (0 until n.length).map { n.item(it) as Element } }
        // A sharing shortcut shows up only under the entry it is paired with: one share-target per alias,
        // each with exactly its own category (the system takes the first share-target whose categories match).
        val byClass = targets.associate { target ->
            val categories = target.getElementsByTagName("category").let { n -> (0 until n.length).map { (n.item(it) as Element).androidAttr("name") } }
            target.androidAttr("targetClass") to categories
        }
        assertEquals(targets.size, byClass.size)
        assertEquals(
            com.gatecontrol.android.chat.ChatShareTarget.entries.associate { it.alias to listOf(it.category) },
            byClass,
        )
        assertEquals(com.gatecontrol.android.chat.ChatShortcutLogic.SHARE_CATEGORY, com.gatecontrol.android.chat.ChatShareTarget.CHAT.category)
    }

    @Test
    fun `mail sign-in redirect is msauth of the app only, off until the server offers Mail`() {
        val activity = components("activity").firstOrNull { it.androidAttr("name").endsWith("MailSigninActivity") }
        assertNotNull(activity, "MailSigninActivity must be declared")
        assertEquals("true", activity!!.androidAttr("exported"))
        assertEquals("false", activity.androidAttr("enabled"), "enabled by MailStartup only while the plugin is there")
        assertEquals("true", activity.androidAttr("excludeFromRecents"))
        val data = activity.getElementsByTagName("data")
        assertEquals(1, data.length)
        val d = data.item(0) as org.w3c.dom.Element
        assertEquals("msauth", d.androidAttr("scheme"))
        assertEquals("com.gatecontrol.client", d.androidAttr("host"))
        val xml = moduleFile("src/main/res/xml/file_paths.xml").readText()
        assertTrue(xml.contains("path=\"mail-open/\""), "opened attachments only")
        assertFalse(xml.contains("path=\"mail-up"), "uploads stay private")
    }

    @Test
    fun `the share target of Vault backup codes is off until the server offers Vault, text and PDF only`() {
        val activity = components("activity").first { it.androidAttr("name").endsWith("VaultBackupShareActivity") }
        assertEquals("true", activity.androidAttr("exported"), "for the system's share sheet")
        assertEquals("false", activity.androidAttr("enabled"), "switched on at runtime only while the plugin is there")
        assertEquals("true", activity.androidAttr("excludeFromRecents"))
        val types = (0 until activity.getElementsByTagName("data").length).map { (activity.getElementsByTagName("data").item(it) as Element).androidAttr("mimeType") }
        assertEquals(setOf("text/plain", "application/pdf"), types.toSet())
        val actions = (0 until activity.getElementsByTagName("action").length).map { (activity.getElementsByTagName("action").item(it) as Element).androidAttr("name") }
        assertEquals(setOf("android.intent.action.SEND"), actions.toSet())
    }

    @Test
    fun `the share target of Notizen und Aufgaben is off until the server offers the plugin, its opened files have their own folder`() {
        val activity = components("activity").first { it.androidAttr("name").endsWith("NotizenShareActivity") }
        assertEquals("true", activity.androidAttr("exported"), "for the system's share sheet")
        assertEquals("false", activity.androidAttr("enabled"), "switched on at runtime only while the plugin is there")
        assertEquals("true", activity.androidAttr("excludeFromRecents"))
        val xml = moduleFile("src/main/res/xml/file_paths.xml").readText()
        assertTrue(xml.contains("path=\"notizen-open/\""), "opened attachments only")
        assertFalse(xml.contains("notizen-cache") || xml.contains("notizen-vault"), "the offline copy and the device key stay private")
    }

    @Test
    fun `files of SSH devices - page and service are private, the share target is off until a device takes files`() {
        val page = components("activity").first { it.androidAttr("name").endsWith(".FilesActivity") }
        assertEquals("false", page.androidAttr("exported"))
        assertEquals(0, page.getElementsByTagName("intent-filter").length)
        val service = components("service").first { it.androidAttr("name").endsWith(".FilesService") }
        assertEquals("false", service.androidAttr("exported"))
        assertEquals("dataSync", service.androidAttr("foregroundServiceType"))
        val share = components("activity").first { it.androidAttr("name").endsWith(".FilesShareActivity") }
        assertEquals("false", share.androidAttr("enabled"))
        val source = moduleFile("src/main/java/com/gatecontrol/android/ui/remotefiles/FilesShareActivity.kt").readText()
        assertTrue(source.contains("ChatShareRules.acceptable("), "never file:// or a file of this app")
        // nothing of the area goes into a saved state, a preference or a log
        listOf("src/main/java/com/gatecontrol/android/remotefiles", "src/main/java/com/gatecontrol/android/ui/remotefiles").forEach { dir ->
            moduleFile(dir).walkTopDown().filter { it.extension == "kt" }.forEach { f ->
                val text = f.readText()
                listOf("rememberSaveable", "rememberTextFieldState(", "SharedPreferences", "SavedStateHandle", "ACTION_VIEW)", "ACTION_VIEW,").forEach { assertFalse(text.contains(it), "${f.name}: $it") }
                Regex("Timber\\.\\w\\([^\n]*").findAll(text).forEach { assertTrue(it.value.contains("simpleName"), "${f.name}: ${it.value}") }
            }
        }
    }
}
