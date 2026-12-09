package com.example.editor

import android.text.Editable

data class EditDelta(
    val offset: Int,
    val deletedText: String,
    val insertedText: String,
    val timestampMillis: Long = System.currentTimeMillis()
)

class UndoRedoManager(private val maxHistory: Int = 200) {

    private val undoStack = ArrayDeque<EditDelta>()
    private val redoStack = ArrayDeque<EditDelta>()

    var isApplyingHistory: Boolean = false
        private set

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }

    fun recordEdit(offset: Int, deletedText: String, insertedText: String) {
        if (isApplyingHistory) return
        if (deletedText.isEmpty() && insertedText.isEmpty()) return

        redoStack.clear()
        val now = System.currentTimeMillis()
        val last = undoStack.lastOrNull()

        // Coalesce consecutive single-char typing or backspacing within 800ms
        if (last != null && now - last.timestampMillis <= 800L) {
            // Consecutive typing
            if (deletedText.isEmpty() && insertedText.length == 1 &&
                last.deletedText.isEmpty() &&
                offset == last.offset + last.insertedText.length &&
                !insertedText[0].isWhitespace()
            ) {
                undoStack.removeLast()
                undoStack.addLast(
                    last.copy(
                        insertedText = last.insertedText + insertedText,
                        timestampMillis = now
                    )
                )
                return
            }

            // Consecutive backspace
            if (insertedText.isEmpty() && deletedText.length == 1 &&
                last.insertedText.isEmpty() &&
                offset + 1 == last.offset &&
                !deletedText[0].isWhitespace()
            ) {
                undoStack.removeLast()
                undoStack.addLast(
                    last.copy(
                        offset = offset,
                        deletedText = deletedText + last.deletedText,
                        timestampMillis = now
                    )
                )
                return
            }
        }

        if (undoStack.size >= maxHistory) {
            undoStack.removeFirst()
        }
        undoStack.addLast(EditDelta(offset, deletedText, insertedText, now))
    }

    fun undo(editable: Editable): Int? {
        val delta = undoStack.removeLastOrNull() ?: return null
        isApplyingHistory = true
        return try {
            val replaceEnd = (delta.offset + delta.insertedText.length).coerceAtMost(editable.length)
            val safeStart = delta.offset.coerceIn(0, replaceEnd)
            editable.replace(safeStart, replaceEnd, delta.deletedText)
            redoStack.addLast(delta)
            (safeStart + delta.deletedText.length).coerceIn(0, editable.length)
        } finally {
            isApplyingHistory = false
        }
    }

    fun redo(editable: Editable): Int? {
        val delta = redoStack.removeLastOrNull() ?: return null
        isApplyingHistory = true
        return try {
            val replaceEnd = (delta.offset + delta.deletedText.length).coerceAtMost(editable.length)
            val safeStart = delta.offset.coerceIn(0, replaceEnd)
            editable.replace(safeStart, replaceEnd, delta.insertedText)
            undoStack.addLast(delta)
            (safeStart + delta.insertedText.length).coerceIn(0, editable.length)
        } finally {
            isApplyingHistory = false
        }
    }
}
