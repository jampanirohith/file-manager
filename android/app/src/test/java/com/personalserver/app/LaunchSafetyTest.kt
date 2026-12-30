package com.personalserver.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Checks for the kind of mistake that compiles, passes every logic test and still closes the app the moment it opens on a phone.
 * They read the sources, because the JVM tests cannot start an Activity (no Android framework is available to them).
 *
 * Found by a real crash report: PersonalServerActivity built its bottom bar after the Browse screen, and the Browse screen's
 * constructor already asked for that bar ("lateinit property nav has not been initialized"). The second test is the same family: an
 * AppCompatActivity started with a platform (non AppCompat) theme throws on start.
 */
class LaunchSafetyTest {

    private fun module(path: String): File =
        listOf("src/main/$path", "app/src/main/$path").map(::File).first { it.exists() }

    private val pkgDir get() = module("java/com/personalserver/app")

    private fun source(relative: String) = File(pkgDir, relative).readText()

    // ---- Start-up order -----------------------------------------------------------------------------------

    @Test
    fun theBottomBarExistsBeforeTheScreensThatShowAndHideIt() {
        val s = source("fm/PersonalServerActivity.kt")
        val nav = s.indexOf("nav = LinearLayout(this)")
        val home = s.indexOf("home = HomeScreen(")
        val browse = s.indexOf("browse = BrowseScreen(")
        assertTrue("nav is assigned", nav > 0)
        assertTrue("the bar is built before Home ($nav < $home)", nav < home)
        assertTrue("the bar is built before Browse ($nav < $browse)", nav < browse)
        assertTrue("applyNav tolerates being called too early", s.contains("if (!::nav.isInitialized || !::rail.isInitialized) return"))
    }

    @Test
    fun aScreenWithAnInitBlockDeclaresEverythingItUsesBeforeIt() {
        // A property declared after an init block does not exist yet while that block runs (a non-null one is read as null).
        for (name in listOf("fm/BrowseScreen.kt", "fm/HomeScreen.kt")) {
            val lines = source(name).lines()
            val initAt = lines.indexOfFirst { it.trimStart().startsWith("init {") || it.trimStart().startsWith("init{") }
            assertTrue("$name has an init block", initAt > 0)
            val later = lines.drop(initAt + 1).withIndex().filter { (_, l) ->
                Regex("""^    (private |internal )?(val|var) \w+""").containsMatchIn(l)
            }
            // Only the lines at class level (4 spaces) after the init block, before the first function that follows it.
            val firstFun = lines.drop(initAt + 1).indexOfFirst { Regex("""^    (private |internal )?fun """).containsMatchIn(it) }
            val declaredAfterInit = later.filter { it.index < (if (firstFun < 0) Int.MAX_VALUE else firstFun) }
            assertTrue("$name declares properties after its init block: ${declaredAfterInit.map { it.value }}", declaredAfterInit.isEmpty())
        }
    }

    // ---- Screen type against theme --------------------------------------------------------------------------

    private val themes: Map<String, String?> by lazy {
        val xml = module("res/values/themes.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        Regex("""<style\s+name="([^"]+)"(?:\s+parent="([^"]*)")?""").findAll(xml).associate { it.groupValues[1] to it.groupValues[2].ifEmpty { null } }
    }

    /** True when the theme descends from AppCompat / Material 3, which AppCompatActivity insists on. */
    private fun isAppCompatTheme(name: String): Boolean {
        var current: String? = name.removePrefix("@style/")
        var guard = 0
        while (current != null && guard++ < 20) {
            if (current.startsWith("Theme.AppCompat") || current.startsWith("Theme.Material3") || current.startsWith("Theme.MaterialComponents")) return true
            if (current.startsWith("@android:") || current.startsWith("android:")) return false
            val explicit = themes[current]
            current = explicit ?: current.substringBeforeLast('.', "").ifEmpty { null }
        }
        return false
    }

    @Test
    fun everyAppCompatActivityGetsAnAppCompatTheme() {
        val manifest = module("AndroidManifest.xml").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        val appTheme = Regex("""<application[^>]*android:theme="([^"]+)"""").find(manifest)!!.groupValues[1]
        val activities = Regex("""<activity\s([^>]*?)/?>""", RegexOption.DOT_MATCHES_ALL).findAll(manifest).map { it.groupValues[1] }.toList()
        assertTrue("found the activities", activities.size > 10)
        var checked = 0
        for (attrs in activities) {
            val name = Regex("""android:name="([^"]+)"""").find(attrs)!!.groupValues[1]
            val theme = Regex("""android:theme="([^"]+)"""").find(attrs)?.groupValues?.get(1) ?: appTheme
            val file = File(pkgDir, name.removePrefix(".").replace('.', '/') + ".kt")
            if (!file.isFile) continue
            val decl = Regex("""class\s+\w+\s*(?:\([^)]*\))?\s*:\s*([^{]+)\{""").find(file.readText())?.groupValues?.get(1).orEmpty()
            if (!decl.contains("AppCompatActivity")) continue
            checked++
            assertTrue("$name is an AppCompatActivity but its theme $theme is not an AppCompat theme", isAppCompatTheme(theme))
        }
        assertTrue("checked several AppCompat activities ($checked)", checked >= 5)
    }

    @Test
    fun theThemeCheckKnowsAPlatformThemeWhenItSeesOne() {
        assertTrue(isAppCompatTheme("@style/Theme.PersonalServer"))
        assertTrue(isAppCompatTheme("@style/Theme.PersonalServer.Launch"))
        assertEquals(false, isAppCompatTheme("@style/Theme.PersonalServer.Transparent"))
    }

    // ---- Names the user sees --------------------------------------------------------------------------------

    @Test
    fun theAppIsCalledPersonalServer() {
        val strings = module("res/values/strings.xml").readText()
        assertTrue(Regex("""<string name="app_name">Personal Server</string>""").containsMatchIn(strings))
        val leftovers = pkgDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.filter { it.readText().contains("Universal Files") }.map { it.name }.toList()
        assertTrue("old name still shown in: $leftovers", leftovers.isEmpty())
    }
}
