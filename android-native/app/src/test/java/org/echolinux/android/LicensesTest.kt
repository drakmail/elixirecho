package org.echolinux.android

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LicensesTest {
    private val files =
        listOf("../licenses", "../../shared-native/licenses").flatMap {
            File(it).listFiles().orEmpty().toList()
        }

    @Test
    fun theAppCanShowEveryFile() {
        assertTrue(files.size > 5)
        // They share one directory in the APK, and the list of the app has only these.
        assertEquals(files.size, files.map { it.name }.toSet().size)
        assertEquals(emptyList<File>(), files.filter { it.extension != "txt" })
    }

    @Test
    fun everyLibraryOfTheAppIsNamed() {
        val texts = files.joinToString("\n") { it.readText() }
        val libraries =
            Regex("""\n    implementation\((?:platform\()?"([^:"]+):([^:"]+)""")
                .findAll(File("build.gradle.kts").readText())
                .map { it.destructured }
                .toList()
        assertTrue(libraries.size > 10)
        for ((group, name) in libraries) {
            val expected = if (group.startsWith("androidx.")) "androidx.*" else "$group:$name"
            assertTrue("$group:$name is missing in licenses/", expected in texts)
        }
    }
}
