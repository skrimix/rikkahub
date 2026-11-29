package me.rerere.rikkahub.ui.components.message.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeToolUITest {
    @Test
    fun `parseCodeModeArgsPreview returns empty for null blank or empty object`() {
        assertTrue(parseCodeModeArgsPreview(null).isEmpty())
        assertTrue(parseCodeModeArgsPreview("").isEmpty())
        assertTrue(parseCodeModeArgsPreview("   ").isEmpty())
        assertTrue(parseCodeModeArgsPreview("{}").isEmpty())
    }

    @Test
    fun `parseCodeModeArgsPreview formats valid json object cleanly`() {
        val entries = parseCodeModeArgsPreview(
            """{"fields":["system","entities"],"command":"ls -la\nhead -n 5","limit":10,"empty":""}"""
        )
        assertEquals(
            listOf(
                CodeModeArgEntry("fields", """["system", "entities"]"""),
                CodeModeArgEntry(
                    key = "command",
                    value = "ls -la head -n 5",
                    expandedValue = "ls -la\nhead -n 5",
                ),
                CodeModeArgEntry("limit", "10"),
                CodeModeArgEntry("empty", "\"\""),
            ),
            entries,
        )
    }

    @Test
    fun `parseCodeModeArgsPreview pretty prints large nested structures when expanded`() {
        val entries = parseCodeModeArgsPreview(
            """{"filter":{"domains":["light","switch","sensor"],"area":"living_room","include_disabled":false}}"""
        )
        assertEquals(1, entries.size)
        assertEquals("filter", entries[0].key)
        assertTrue(!entries[0].value.contains('\n'))
        assertTrue(entries[0].expandedValue.contains('\n'))
    }

    @Test
    fun `parseCodeModeArgsPreview handles truncated legacy json previews`() {
        val truncatedString =
            """{"command":"ls -la '/storage/emulated/0/Download/Nagram/Сегодня___19_01_10.csv' && he…"""
        assertEquals(
            listOf(
                CodeModeArgEntry(
                    "command",
                    "ls -la '/storage/emulated/0/Download/Nagram/Сегодня___19_01_10.csv' && he…",
                ),
            ),
            parseCodeModeArgsPreview(truncatedString),
        )

        val truncatedArray = """{"fields":["syste…"""
        assertEquals(
            listOf(CodeModeArgEntry("fields", """["syste…""")),
            parseCodeModeArgsPreview(truncatedArray),
        )

        val truncatedSecondArg = """{"path":"/foo/bar.kt","content":"hello \"world\"\nline 2…"""
        assertEquals(
            listOf(
                CodeModeArgEntry("path", "/foo/bar.kt"),
                CodeModeArgEntry(
                    key = "content",
                    value = "hello \"world\" line 2…",
                    expandedValue = "hello \"world\"\nline 2…",
                ),
            ),
            parseCodeModeArgsPreview(truncatedSecondArg),
        )
    }
}
