package org.echolinux.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class I18nTest {
    private data class Entry(val value: String, val translatable: Boolean)

    private val resDir = File("src/main/res")
    private val placeholderRegex = Regex("""%(?:\d+\$)?[sd]""")
    private val cyrillicRegex = Regex("""[А-Яа-яЁё]""")

    private fun parseStrings(file: File): Map<String, Entry> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = linkedMapOf<String, Entry>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            assertTrue("Duplicate string key '$name' in ${file.path}", name !in map)
            val translatable = el.getAttribute("translatable") != "false"
            map[name] = Entry(el.textContent, translatable)
        }
        return map
    }

    private fun placeholders(text: String): List<String> =
        placeholderRegex.findAll(text).map { it.value }.sorted().toList()

    @Test
    fun baseStringsAreEnglishAndNonEmpty() {
        val base = parseStrings(File(resDir, "values/strings.xml"))
        assertTrue("Base strings.xml must not be empty", base.isNotEmpty())
        for ((name, entry) in base) {
            assertTrue("Empty base string '$name'", entry.value.isNotBlank())
            assertFalse(
                "Base string '$name' must be English, got '${entry.value}'",
                cyrillicRegex.containsMatchIn(entry.value),
            )
        }
    }

    @Test
    fun translationsMatchBaseKeysAndPlaceholders() {
        val base = parseStrings(File(resDir, "values/strings.xml"))
        val expectedKeys = base.filterValues { it.translatable }.keys
        val translationFiles =
            resDir
                .listFiles { f -> f.isDirectory && f.name.startsWith("values-") }
                .orEmpty()
                .map { File(it, "strings.xml") }
                .filter { it.isFile }
        assertTrue("Expected at least one translation catalog", translationFiles.isNotEmpty())

        for (file in translationFiles) {
            val translated = parseStrings(file)
            val missing = expectedKeys - translated.keys
            val extra = translated.keys - expectedKeys
            assertTrue("Missing keys in ${file.path}: $missing", missing.isEmpty())
            assertTrue("Extra keys in ${file.path}: $extra", extra.isEmpty())
            for ((name, entry) in translated) {
                assertTrue("Empty translation '$name' in ${file.path}", entry.value.isNotBlank())
                assertEquals(
                    "Placeholder mismatch for '$name' in ${file.path}",
                    placeholders(base.getValue(name).value),
                    placeholders(entry.value),
                )
            }
        }
    }

    @Test
    fun localesConfigListsBaseAndAllTranslations() {
        val doc =
            DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(File(resDir, "xml/locales_config.xml"))
        val nodes = doc.getElementsByTagName("locale")
        val configured =
            (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("android:name") }.toSet()
        val expectedLocales =
            resDir
                .listFiles { f ->
                    f.isDirectory &&
                        f.name.startsWith("values-") &&
                        File(f, "strings.xml").isFile
                }
                .orEmpty()
                .map { it.name.removePrefix("values-").replace("-r", "-") }
                .toSet() + "en"
        assertEquals(expectedLocales, configured)
    }
}
