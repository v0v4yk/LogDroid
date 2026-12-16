package org.logdroid.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

class LogMarkupTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun nestedStylesAndActiveSearchOffsets() {
        val source = """На столе <B>контроли <em>ПКО</em></B><br/>DWP <font color="#ff0000" face="Arial">A1</font>"""
        val result = renderLogMarkup(source)
        assertEquals("На столе контроли ПКО\nDWP A1", result.text)
        val query = source.indexOf("ПКО")
        val visible = result.text.indexOf("ПКО")
        assertEquals(visible until visible + 3, result.map(query until query + 3))
        assertNull(result.map(source.indexOf("<B>") until source.indexOf("<B>") + 3))
        assertEquals(listOf("b", "em", "font").toSet(), result.styles.map { it.name }.toSet())
        val font = result.styles.single { it.name == "font" }
        assertEquals("#ff0000", font.fontAttribute("color"))
        assertEquals("Arial", font.fontAttribute("face"))
    }

    @Test fun unknownAndBrokenTagsRemainLiteral() {
        val source = "<a href='https://example.invalid/'>URL</a> <b><i>x</b></i> <font color=red>"
        assertEquals(source, renderLogMarkup(source).text)
    }

    @Test fun clipboardCopiesFormattedTextWithoutTags() = runBlocking {
        val file = folder.newFile()
        file.writeText("header\n <b>event</b><br>stack")
        val event = Event(1, 0, file.length(), 8, "time", "INFO", "log")
        RandomAccessFile(file, "r").use { input ->
            assertEquals("time: event\nstack", clipboardText(input, listOf(event)))
        }
    }
}
