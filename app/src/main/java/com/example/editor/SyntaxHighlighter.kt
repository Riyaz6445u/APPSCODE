package com.example.editor

import android.content.Context
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import androidx.core.content.ContextCompat
import com.example.R
import com.example.model.EditorLanguage
import java.util.regex.Pattern

data class SyntaxPalette(
    val keyword: Int,
    val string: Int,
    val comment: Int,
    val number: Int,
    val type: Int,
    val tag: Int,
    val attribute: Int,
    val operator: Int,
    val findHighlight: Int,
    val findCurrent: Int
) {
    companion object {
        fun fromContext(context: Context): SyntaxPalette = SyntaxPalette(
            keyword = ContextCompat.getColor(context, R.color.syntax_keyword),
            string = ContextCompat.getColor(context, R.color.syntax_string),
            comment = ContextCompat.getColor(context, R.color.syntax_comment),
            number = ContextCompat.getColor(context, R.color.syntax_number),
            type = ContextCompat.getColor(context, R.color.syntax_type),
            tag = ContextCompat.getColor(context, R.color.syntax_tag),
            attribute = ContextCompat.getColor(context, R.color.syntax_attr),
            operator = ContextCompat.getColor(context, R.color.syntax_operator),
            findHighlight = ContextCompat.getColor(context, R.color.editor_find_highlight),
            findCurrent = ContextCompat.getColor(context, R.color.editor_find_current)
        )
    }
}

private enum class TokenStyle {
    KEYWORD,
    STRING,
    COMMENT,
    NUMBER,
    TYPE,
    TAG,
    ATTRIBUTE,
    OPERATOR
}

private data class SyntaxRule(
    val pattern: Pattern,
    val style: TokenStyle,
    val group: Int = 0
)

class SyntaxHighlighter(private val palette: SyntaxPalette) {

    fun highlightEditableRange(
        editable: Editable,
        language: EditorLanguage,
        startOffset: Int,
        endOffset: Int,
        findMatches: List<IntRange> = emptyList(),
        currentMatchIndex: Int = -1
    ) {
        val safeStart = startOffset.coerceIn(0, editable.length)
        val safeEnd = endOffset.coerceIn(safeStart, editable.length)

        // Remove only our own syntax & find spans in the visible slice
        val existingFg = editable.getSpans(safeStart, safeEnd, SyntaxForegroundSpan::class.java)
        for (span in existingFg) {
            editable.removeSpan(span)
        }
        val existingBg = editable.getSpans(safeStart, safeEnd, FindMatchSpan::class.java)
        for (span in existingBg) {
            editable.removeSpan(span)
        }

        if (safeEnd > safeStart && language != EditorLanguage.PLAIN_TEXT) {
            val slice = TextUtils.substring(editable, safeStart, safeEnd)
            val rules = rulesFor(language)
            for (rule in rules) {
                val matcher = rule.pattern.matcher(slice)
                while (matcher.find()) {
                    val mStart = matcher.start(rule.group)
                    val mEnd = matcher.end(rule.group)
                    if (mStart >= 0 && mEnd > mStart) {
                        editable.setSpan(
                            SyntaxForegroundSpan(colorFor(rule.style)),
                            safeStart + mStart,
                            safeStart + mEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
            }
        }

        if (findMatches.isNotEmpty()) {
            for ((index, range) in findMatches.withIndex()) {
                val rStart = range.first
                val rEnd = range.last + 1
                if (rEnd <= safeStart || rStart >= safeEnd) continue
                val clippedStart = rStart.coerceIn(safeStart, safeEnd)
                val clippedEnd = rEnd.coerceIn(safeStart, safeEnd)
                if (clippedEnd > clippedStart) {
                    val bgColor = if (index == currentMatchIndex) palette.findCurrent else palette.findHighlight
                    editable.setSpan(
                        FindMatchSpan(bgColor),
                        clippedStart,
                        clippedEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
        }
    }

    fun highlightSingleLine(
        line: String,
        language: EditorLanguage,
        searchQuery: String = "",
        ignoreCase: Boolean = true
    ): CharSequence {
        if (line.isEmpty()) return line
        val hasSyntax = language != EditorLanguage.PLAIN_TEXT
        val hasQuery = searchQuery.isNotEmpty()
        if (!hasSyntax && !hasQuery) return line

        val builder = SpannableStringBuilder(line)
        if (hasSyntax) {
            val rules = rulesFor(language)
            for (rule in rules) {
                val matcher = rule.pattern.matcher(line)
                while (matcher.find()) {
                    val mStart = matcher.start(rule.group)
                    val mEnd = matcher.end(rule.group)
                    if (mStart >= 0 && mEnd > mStart) {
                        builder.setSpan(
                            SyntaxForegroundSpan(colorFor(rule.style)),
                            mStart,
                            mEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
            }
        }

        if (hasQuery) {
            var idx = line.indexOf(searchQuery, 0, ignoreCase = ignoreCase)
            while (idx >= 0) {
                builder.setSpan(
                    FindMatchSpan(palette.findHighlight),
                    idx,
                    (idx + searchQuery.length).coerceAtMost(line.length),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                idx = line.indexOf(searchQuery, idx + searchQuery.length.coerceAtLeast(1), ignoreCase = ignoreCase)
            }
        }

        return builder
    }

    private fun colorFor(style: TokenStyle): Int = when (style) {
        TokenStyle.KEYWORD -> palette.keyword
        TokenStyle.STRING -> palette.string
        TokenStyle.COMMENT -> palette.comment
        TokenStyle.NUMBER -> palette.number
        TokenStyle.TYPE -> palette.type
        TokenStyle.TAG -> palette.tag
        TokenStyle.ATTRIBUTE -> palette.attribute
        TokenStyle.OPERATOR -> palette.operator
    }

    private class SyntaxForegroundSpan(color: Int) : ForegroundColorSpan(color)
    private class FindMatchSpan(color: Int) : BackgroundColorSpan(color)

    companion object {
        private val NUMBER_PATTERN = Pattern.compile("\\b(?:0x[0-9a-fA-F_]+|\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?[fFdDlL]?)\\b")
        private val DOUBLE_STRING_PATTERN = Pattern.compile("\"(?:\\\\.|[^\"\\\\\\n])*\"")
        private val SINGLE_STRING_PATTERN = Pattern.compile("'(?:\\\\.|[^'\\\\\\n])*'")
        private val BACKTICK_STRING_PATTERN = Pattern.compile("`(?:\\\\.|[^`\\\\])*`")
        private val C_LINE_COMMENT = Pattern.compile("//[^\\n]*")
        private val C_BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL)
        private val HASH_COMMENT = Pattern.compile("#[^\\n]*")

        private val JSON_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(Pattern.compile("\\b(?:true|false|null)\\b"), TokenStyle.KEYWORD),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(Pattern.compile("(\"[^\"]*\")\\s*:"), TokenStyle.ATTRIBUTE, group = 1)
        )

        private val XML_HTML_RULES = listOf(
            SyntaxRule(Pattern.compile("</?[a-zA-Z0-9_:-]+"), TokenStyle.TAG),
            SyntaxRule(Pattern.compile("/?>"), TokenStyle.TAG),
            SyntaxRule(Pattern.compile("\\b([a-zA-Z_:-]+)\\s*="), TokenStyle.ATTRIBUTE, group = 1),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(Pattern.compile("<!--.*?-->", Pattern.DOTALL), TokenStyle.COMMENT)
        )

        private val CSS_RULES = listOf(
            SyntaxRule(Pattern.compile("[.#][a-zA-Z_-][a-zA-Z0-9_-]*"), TokenStyle.TAG),
            SyntaxRule(Pattern.compile("\\b([a-z-]+)\\s*:"), TokenStyle.ATTRIBUTE, group = 1),
            SyntaxRule(Pattern.compile("#[0-9a-fA-F]{3,8}\\b|\\b\\d+(?:\\.\\d+)?(?:px|dp|sp|em|rem|%|vh|vw)?\\b"), TokenStyle.NUMBER),
            SyntaxRule(Pattern.compile("@[a-zA-Z-]+\\b"), TokenStyle.KEYWORD),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(C_BLOCK_COMMENT, TokenStyle.COMMENT)
        )

        private val JS_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(
                Pattern.compile("\\b(?:async|await|break|case|catch|class|const|continue|debugger|default|delete|do|else|export|extends|false|finally|for|from|function|if|import|in|instanceof|let|new|null|of|return|static|super|switch|this|throw|true|try|typeof|undefined|var|void|while|with|yield)\\b"),
                TokenStyle.KEYWORD
            ),
            SyntaxRule(Pattern.compile("\\b(?:Array|Boolean|Date|Error|JSON|Map|Math|Number|Object|Promise|RegExp|Set|String|console|document|window)\\b"), TokenStyle.TYPE),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(BACKTICK_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(C_LINE_COMMENT, TokenStyle.COMMENT),
            SyntaxRule(C_BLOCK_COMMENT, TokenStyle.COMMENT)
        )

        private val PYTHON_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(
                Pattern.compile("\\b(?:False|None|True|and|as|assert|async|await|break|class|continue|def|del|elif|else|except|finally|for|from|global|if|import|in|is|lambda|nonlocal|not|or|pass|raise|return|try|while|with|yield)\\b"),
                TokenStyle.KEYWORD
            ),
            SyntaxRule(Pattern.compile("@[a-zA-Z_][a-zA-Z0-9_.]*"), TokenStyle.TYPE),
            SyntaxRule(Pattern.compile("\\b(?:int|float|str|bool|list|dict|set|tuple|len|range|print|open|self)\\b"), TokenStyle.TYPE),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(HASH_COMMENT, TokenStyle.COMMENT)
        )

        private val KOTLIN_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(
                Pattern.compile("\\b(?:abstract|actual|annotation|as|break|by|catch|class|companion|const|constructor|continue|crossinline|data|do|else|enum|expect|external|false|final|finally|for|fun|get|if|import|in|infix|init|inline|inner|interface|internal|is|lateinit|noinline|null|object|open|operator|out|override|package|private|protected|public|reified|return|sealed|set|super|suspend|tailrec|this|throw|true|try|typealias|val|var|vararg|when|where|while)\\b"),
                TokenStyle.KEYWORD
            ),
            SyntaxRule(Pattern.compile("@[a-zA-Z_][a-zA-Z0-9_]*"), TokenStyle.ATTRIBUTE),
            SyntaxRule(Pattern.compile("\\b[A-Z][a-zA-Z0-9_]*\\b"), TokenStyle.TYPE),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(C_LINE_COMMENT, TokenStyle.COMMENT),
            SyntaxRule(C_BLOCK_COMMENT, TokenStyle.COMMENT)
        )

        private val JAVA_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(
                Pattern.compile("\\b(?:abstract|assert|boolean|break|byte|case|catch|char|class|const|continue|default|do|double|else|enum|extends|false|final|finally|float|for|goto|if|implements|import|instanceof|int|interface|long|native|new|null|package|private|protected|public|record|return|short|static|strictfp|super|switch|synchronized|this|throw|throws|transient|true|try|var|void|volatile|while)\\b"),
                TokenStyle.KEYWORD
            ),
            SyntaxRule(Pattern.compile("@[a-zA-Z_][a-zA-Z0-9_]*"), TokenStyle.ATTRIBUTE),
            SyntaxRule(Pattern.compile("\\b[A-Z][a-zA-Z0-9_]*\\b"), TokenStyle.TYPE),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(C_LINE_COMMENT, TokenStyle.COMMENT),
            SyntaxRule(C_BLOCK_COMMENT, TokenStyle.COMMENT)
        )

        private val MARKDOWN_RULES = listOf(
            SyntaxRule(Pattern.compile("^#{1,6}\\s+.*$", Pattern.MULTILINE), TokenStyle.KEYWORD),
            SyntaxRule(Pattern.compile("`[^`\\n]+`"), TokenStyle.STRING),
            SyntaxRule(Pattern.compile("\\*\\*[^*\\n]+\\*\\*|__[^_\\n]+__"), TokenStyle.TYPE),
            SyntaxRule(Pattern.compile("\\[[^\\]]+\\]\\([^)]+\\)"), TokenStyle.ATTRIBUTE)
        )

        private val SHELL_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(Pattern.compile("\\b(?:if|then|else|elif|fi|for|in|do|done|while|until|case|esac|function|return|export|local|readonly|echo|exit|cd|ls|grep|awk|sed)\\b"), TokenStyle.KEYWORD),
            SyntaxRule(Pattern.compile("\\$[a-zA-Z_][a-zA-Z0-9_]*|\\$\\{[^}]+\\}"), TokenStyle.ATTRIBUTE),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(HASH_COMMENT, TokenStyle.COMMENT)
        )

        private val SQL_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(
                Pattern.compile("\\b(?:SELECT|FROM|WHERE|INSERT|INTO|VALUES|UPDATE|SET|DELETE|CREATE|TABLE|DROP|ALTER|JOIN|INNER|LEFT|RIGHT|ON|GROUP|BY|ORDER|ASC|DESC|LIMIT|AS|AND|OR|NOT|NULL|PRIMARY|KEY|DEFAULT|select|from|where|insert|into|values|update|set|delete|create|table|drop|alter|join|inner|left|right|on|group|by|order|asc|desc|limit|as|and|or|not|null|primary|key|default)\\b"),
                TokenStyle.KEYWORD
            ),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(Pattern.compile("--[^\\n]*"), TokenStyle.COMMENT)
        )

        private val YAML_RULES = listOf(
            SyntaxRule(NUMBER_PATTERN, TokenStyle.NUMBER),
            SyntaxRule(Pattern.compile("^\\s*([a-zA-Z0-9_.-]+)\\s*:", Pattern.MULTILINE), TokenStyle.ATTRIBUTE, group = 1),
            SyntaxRule(Pattern.compile("\\b(?:true|false|null|yes|no)\\b"), TokenStyle.KEYWORD),
            SyntaxRule(DOUBLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(SINGLE_STRING_PATTERN, TokenStyle.STRING),
            SyntaxRule(HASH_COMMENT, TokenStyle.COMMENT)
        )

        private fun rulesFor(language: EditorLanguage): List<SyntaxRule> = when (language) {
            EditorLanguage.JSON -> JSON_RULES
            EditorLanguage.XML, EditorLanguage.HTML -> XML_HTML_RULES
            EditorLanguage.CSS -> CSS_RULES
            EditorLanguage.JAVASCRIPT -> JS_RULES
            EditorLanguage.PYTHON -> PYTHON_RULES
            EditorLanguage.KOTLIN -> KOTLIN_RULES
            EditorLanguage.JAVA -> JAVA_RULES
            EditorLanguage.MARKDOWN -> MARKDOWN_RULES
            EditorLanguage.SHELL -> SHELL_RULES
            EditorLanguage.SQL -> SQL_RULES
            EditorLanguage.YAML -> YAML_RULES
            EditorLanguage.PLAIN_TEXT -> emptyList()
        }
    }
}
