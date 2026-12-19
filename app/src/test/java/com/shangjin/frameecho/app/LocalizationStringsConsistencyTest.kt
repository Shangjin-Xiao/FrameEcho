package com.shangjin.frameecho.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationStringsConsistencyTest {
    private val localeDirs = listOf("values", "values-zh-rCN", "values-ja", "values-es")

    private fun resolveResDir(): File {
        val candidates =
            listOf(
                File("src/main/res"),
                File("app/src/main/res"),
            )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from working directory ${File("").absolutePath}")
    }

    private fun parseStringsXml(file: File): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        val doc = factory.newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val map = linkedMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val name = node.attributes?.getNamedItem("name")?.nodeValue
            if (name != null) {
                map[name] = node.textContent.orEmpty()
            }
        }
        return map
    }

    @Test
    fun `all four locales define the exact same non-empty string resource keys`() {
        val resDir = resolveResDir()
        val parsed =
            localeDirs.associateWith { dir ->
                val file = File(resDir, "$dir/strings.xml")
                assertTrue("Missing strings.xml at ${file.absolutePath}", file.isFile)
                parseStringsXml(file)
            }

        val defaultKeys = parsed.getValue("values").keys
        assertTrue("Default strings.xml should not be empty", defaultKeys.isNotEmpty())

        for ((locale, entries) in parsed) {
            assertEquals(
                "String key mismatch in $locale/strings.xml compared to values/strings.xml",
                defaultKeys,
                entries.keys,
            )
            for ((key, value) in entries) {
                assertTrue(
                    "Empty string value for '$key' in $locale/strings.xml",
                    value.isNotBlank(),
                )
            }
        }
    }

    @Test
    fun `motion_duration includes formatted numeric placeholder in all locales`() {
        val resDir = resolveResDir()
        for (dir in localeDirs) {
            val entries = parseStringsXml(File(resDir, "$dir/strings.xml"))
            val motionDuration = entries["motion_duration"].orEmpty()
            assertTrue(
                "Expected %1\$.1f placeholder in $dir/strings.xml motion_duration, got: $motionDuration",
                motionDuration.contains("%1\$.1f"),
            )
        }
    }
}
