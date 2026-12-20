package dev.schrammel.protego_parentis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the resource invariants in AGENTS.md:
 * - every colour in values/colors.xml also exists in values-night/colors.xml;
 * - res/xml/locales_config.xml, the values-* locales and app-child's
 *   localeFilters list all agree, or Android silently strips a language.
 */
class ResourceInvariantsTest {

    private fun resDir(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (true) {
            val candidate = File(dir, "app-child/src/main/res")
            if (candidate.isDirectory) return candidate
            dir = requireNotNull(dir.parentFile) { "could not locate app-child/src/main/res" }
        }
    }

    private fun repoRoot(): File {
        var dir = resDir()
        repeat(4) { dir = requireNotNull(dir.parentFile) { "could not locate repository root" } }
        return dir
    }

    private fun colourNames(file: File): Set<String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.getElementsByTagName("color")
        return (0 until nodes.length)
            .map { index -> (nodes.item(index) as org.w3c.dom.Element).getAttribute("name") }
            .toSet()
    }

    @Test
    fun `every colour has a values-night counterpart and vice versa`() {
        val light = colourNames(File(resDir(), "values/colors.xml"))
        val night = colourNames(File(resDir(), "values-night/colors.xml"))

        assertTrue("light palette must not be empty", light.isNotEmpty())
        assertEquals("missing in values-night: ${light - night}", emptySet<String>(), light - night)
        assertEquals("extra in values-night: ${night - light}", emptySet<String>(), night - light)
    }

    @Test
    fun `locales config values directories and localeFilters agree`() {
        val res = resDir()
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(res, "xml/locales_config.xml"))
        val localeNodes = document.getElementsByTagName("locale")
        val configured = (0 until localeNodes.length)
            .map { index ->
                (localeNodes.item(index) as org.w3c.dom.Element)
                    .getAttributeNS("http://schemas.android.com/apk/res/android", "name")
            }
            .toSet()

        val directories = res.listFiles().orEmpty()
            .filter { it.isDirectory }
            .mapNotNull { Regex("^values-([a-z]{2}(?:-r[A-Z]{2})?)$").find(it.name)?.groupValues?.get(1) }
            .map { it.replace("-r", "-") }
            .toSet()

        val buildText = File(repoRoot(), "app-child/build.gradle.kts").readText()
        val match = Regex("""localeFilters\s*\+=\s*setOf\(([^)]*)\)""").find(buildText)
        assertNotNull("localeFilters += setOf(...) must stay discoverable in app-child/build.gradle.kts", match)
        val filtered = Regex("\"([^\"]+)\"").findAll(match!!.groupValues[1])
            .map { it.groupValues[1] }
            .toSet()

        // `values/` is the default (English) locale; only the non-default
        // locales have a values-xx directory of their own.
        assertEquals("locales_config.xml vs values/* directories", configured, directories + "en")
        assertEquals("locales_config.xml vs localeFilters", configured, filtered)
    }
}
