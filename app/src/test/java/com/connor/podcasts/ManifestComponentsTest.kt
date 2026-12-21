package com.connor.podcasts

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ManifestComponentsTest {
    @Test fun manifestComponentsExist() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val names = Regex("""android:name="(\.[A-Za-z0-9_.]+)"""").findAll(manifest).map { it.groupValues[1] }.toList()
        assertTrue(names.isNotEmpty())
        for (n in names) {
            val path = "src/main/java/com/connor/podcasts" + n.replace('.', '/') + ".kt"
            assertTrue("missing $n at $path", File(path).exists())
        }
    }
}
