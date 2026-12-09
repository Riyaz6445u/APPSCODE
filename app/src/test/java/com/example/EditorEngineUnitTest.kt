package com.example

import android.text.Editable
import android.text.InputFilter
import com.example.data.LargeFileLineIndex
import com.example.editor.FindReplaceEngine
import com.example.editor.UndoRedoManager
import com.example.model.EditorLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EditorEngineUnitTest {

    @Test
    fun `language detection covers common extensions`() {
        assertEquals(EditorLanguage.JSON, EditorLanguage.fromFileName("package.json"))
        assertEquals(EditorLanguage.XML, EditorLanguage.fromFileName("AndroidManifest.xml"))
        assertEquals(EditorLanguage.HTML, EditorLanguage.fromFileName("index.html"))
        assertEquals(EditorLanguage.CSS, EditorLanguage.fromFileName("styles.css"))
        assertEquals(EditorLanguage.JAVASCRIPT, EditorLanguage.fromFileName("app.js"))
        assertEquals(EditorLanguage.PYTHON, EditorLanguage.fromFileName("script.py"))
        assertEquals(EditorLanguage.KOTLIN, EditorLanguage.fromFileName("MainActivity.kt"))
        assertEquals(EditorLanguage.JAVA, EditorLanguage.fromFileName("Main.java"))
        assertEquals(EditorLanguage.PLAIN_TEXT, EditorLanguage.fromFileName("readme.txt"))
    }

    @Test
    fun `undo and redo restore edits accurately`() {
        val manager = UndoRedoManager()
        val editable = FakeEditable("Hello")

        manager.recordEdit(5, "", " World")
        editable.append(" World")
        assertEquals("Hello World", editable.toString())
        assertTrue(manager.canUndo)

        val undoPos = manager.undo(editable)
        assertNotNull(undoPos)
        assertEquals("Hello", editable.toString())
        assertFalse(manager.canUndo)
        assertTrue(manager.canRedo)

        val redoPos = manager.redo(editable)
        assertNotNull(redoPos)
        assertEquals("Hello World", editable.toString())
    }

    @Test
    fun `find engine locates matches and cycles cleanly`() {
        val engine = FindReplaceEngine()
        val matches = engine.findAll("val a = 1\nval b = 2\nval c = 3", "val", caseSensitive = true)
        assertEquals(3, matches.size)
        assertEquals(0..2, matches[0])

        val second = engine.nextMatch()
        assertEquals(10..12, second)

        val third = engine.nextMatch()
        assertEquals(20..22, third)

        val wrapped = engine.nextMatch()
        assertEquals(0..2, wrapped)

        val wholeWord = engine.findAll(
            "print println print(x)",
            "print",
            com.example.editor.FindOptions(caseSensitive = true, wholeWord = true)
        )
        assertEquals(2, wholeWord.size)

        val regex = engine.findAll(
            "count=12, total=450",
            "\\d+",
            com.example.editor.FindOptions(useRegex = true)
        )
        assertEquals(2, regex.size)
        assertEquals(6..7, regex[0])
        assertEquals(16..18, regex[1])
    }

    @Test
    fun `large file line index reads and searches multi-line file`() {
        val temp = File.createTempFile("large_test", ".log")
        try {
            val content = (1..200).joinToString("\n") { idx ->
                if (idx == 150) "line $idx ERROR: disk full" else "line $idx ok"
            }
            temp.writeText(content)

            LargeFileLineIndex.build(temp, deleteBackingOnClose = false).use { index ->
                assertEquals(200, index.lineCount)
                assertEquals("line 1 ok", index.getLine(0))
                assertEquals("line 150 ERROR: disk full", index.getLine(149))
                val found = index.searchLines("ERROR", ignoreCase = false)
                assertEquals(listOf(149), found)
            }
        } finally {
            temp.delete()
        }
    }

    private class FakeEditable(initial: String) : Editable {
        private val sb = StringBuilder(initial)
        override val length: Int get() = sb.length
        override fun get(index: Int): Char = sb[index]
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            sb.subSequence(startIndex, endIndex)
        override fun toString(): String = sb.toString()

        override fun replace(st: Int, en: Int, source: CharSequence, start: Int, end: Int): Editable {
            sb.replace(st, en, source.subSequence(start, end).toString())
            return this
        }

        override fun replace(st: Int, en: Int, text: CharSequence): Editable {
            sb.replace(st, en, text.toString())
            return this
        }

        override fun insert(where: Int, text: CharSequence, start: Int, end: Int): Editable {
            sb.insert(where, text.subSequence(start, end).toString())
            return this
        }

        override fun insert(where: Int, text: CharSequence): Editable {
            sb.insert(where, text.toString())
            return this
        }

        override fun delete(st: Int, en: Int): Editable {
            sb.delete(st, en)
            return this
        }

        override fun append(text: CharSequence): Editable {
            sb.append(text)
            return this
        }

        override fun append(text: CharSequence, start: Int, end: Int): Editable {
            sb.append(text, start, end)
            return this
        }

        override fun append(text: Char): Editable {
            sb.append(text)
            return this
        }

        override fun clear() { sb.clear() }
        override fun clearSpans() = Unit
        override fun setFilters(filters: Array<out InputFilter>?) = Unit
        override fun getFilters(): Array<InputFilter> = emptyArray()
        override fun getChars(start: Int, end: Int, dest: CharArray, destoff: Int) =
            sb.getChars(start, end, dest, destoff)
        override fun setSpan(what: Any?, start: Int, end: Int, flags: Int) = Unit
        override fun removeSpan(what: Any?) = Unit
        override fun <T : Any?> getSpans(start: Int, end: Int, type: Class<T>?): Array<T> {
            @Suppress("UNCHECKED_CAST")
            return java.lang.reflect.Array.newInstance(type ?: Any::class.java, 0) as Array<T>
        }
        override fun getSpanStart(tag: Any?): Int = -1
        override fun getSpanEnd(tag: Any?): Int = -1
        override fun getSpanFlags(tag: Any?): Int = 0
        override fun nextSpanTransition(start: Int, limit: Int, type: Class<*>?): Int = limit
    }
}
