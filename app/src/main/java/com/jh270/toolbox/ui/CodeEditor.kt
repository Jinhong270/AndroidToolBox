package com.jh270.toolbox.ui

import android.graphics.Canvas
import android.text.Editable
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.TextKeyListener
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val FULL_HIGHLIGHT_LIMIT = 400_000

private class ToneSpan(color: Int) : ForegroundColorSpan(color)

private class HighlightPalette(
    val comment: Int,
    val string: Int,
    val number: Int,
    val keyword: Int,
    val type: Int,
    val function: Int,
    val property: Int,
) {
    fun color(kind: SourceKind): Int = when (kind) {
        SourceKind.COMMENT -> comment
        SourceKind.STRING -> string
        SourceKind.NUMBER -> number
        SourceKind.KEYWORD, SourceKind.OPERATOR, SourceKind.HEADING -> keyword
        SourceKind.TYPE -> type
        SourceKind.FUNCTION -> function
        SourceKind.PROPERTY -> property
    }
}

private class EditorHolder {
    var host: EditorHost? = null
    var onChange: (TextFieldValue) -> Unit = {}
    var onIndent: (Boolean) -> Unit = {}
    var onUndo: () -> Unit = {}
    var onRedo: () -> Unit = {}
    var onFind: () -> Unit = {}
    var onSave: () -> Unit = {}
    var readOnly = false
}

private class EditorEdit(context: android.content.Context) : EditText(context) {
    var suppress = false
    var onCursor: ((Int, Int) -> Unit)? = null

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (!suppress && selStart >= 0 && selEnd >= 0) onCursor?.invoke(selStart, selEnd)
    }
}

private class LineGutter(context: android.content.Context) : View(context) {
    var editor: EditorEdit? = null
    var active = android.graphics.Color.BLACK
    var idle = android.graphics.Color.GRAY

    override fun onDraw(canvas: Canvas) {
        val edit = editor ?: return
        val layout = edit.layout ?: return
        val text = edit.text ?: return
        if (layout.lineCount <= 0) return
        val paint = edit.paint
        val previous = paint.color
        val scroll = edit.scrollY
        val top = edit.extendedPaddingTop
        val visible = (edit.height - top - edit.extendedPaddingBottom).coerceAtLeast(0)
        val first = layout.getLineForVertical(scroll).coerceIn(0, layout.lineCount - 1)
        val last = layout.getLineForVertical(scroll + visible).coerceIn(first, layout.lineCount - 1)
        val firstStart = layout.getLineStart(first)
        var logical = 1
        for (index in 0 until firstStart) if (text[index] == '\n') logical++
        val firstFresh = firstStart == 0 || text[firstStart - 1] == '\n'
        if (!firstFresh) logical++
        var cursorLine = 1
        val cursor = edit.selectionStart.coerceIn(0, text.length)
        for (index in 0 until cursor) if (text[index] == '\n') cursorLine++
        for (visual in first..last) {
            val start = layout.getLineStart(visual)
            val fresh = start == 0 || text[start - 1] == '\n'
            if (!fresh) continue
            paint.color = if (logical == cursorLine) active else idle
            val label = logical.toString()
            val x = width - paint.measureText(label) - dp(6)
            canvas.drawText(label, x, (top + layout.getLineBaseline(visual) - scroll).toFloat(), paint)
            logical++
        }
        paint.color = previous
    }

    private fun dp(value: Int): Float = value * resources.displayMetrics.density
}

private class EditorHost(context: android.content.Context) : LinearLayout(context) {
    val editor = EditorEdit(context)
    val gutter = LineGutter(context)
    var language = SourceLanguage.PLAIN
    var palette = HighlightPalette(0, 0, 0, 0, 0, 0, 0)
    var readOnlyBound: Boolean? = null
    private val visibleHighlight = Runnable { highlightVisible() }

    init {
        orientation = HORIZONTAL
        gutter.editor = editor
        addView(gutter, LayoutParams(dp(36), LayoutParams.MATCH_PARENT))
        editor.layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
        addView(editor)
        editor.background = null
        editor.gravity = Gravity.TOP or Gravity.START
        editor.includeFontPadding = false
        editor.setPadding(dp(10), dp(8), dp(10), dp(8))
        editor.isSingleLine = false
        editor.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        editor.isSaveEnabled = false
        editor.importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        editor.setOnScrollChangeListener { _, _, _, _, _ ->
            gutter.invalidate()
            if ((editor.text?.length ?: 0) > FULL_HIGHLIGHT_LIMIT) scheduleVisible()
        }
    }

    fun syncGutter() {
        val text = editor.text?.toString().orEmpty()
        val lines = text.count { it == '\n' } + 1
        val digits = lines.toString().length.coerceAtLeast(2)
        val width = (digits * editor.textSize * 0.62f + dp(14)).toInt().coerceAtLeast(dp(28))
        val params = gutter.layoutParams
        if (params.width != width) {
            params.width = width
            gutter.layoutParams = params
        }
        gutter.invalidate()
    }

    fun applySpans(spans: List<SourceSpan>) {
        val text = editor.text ?: return
        clearSpans(text)
        for (span in spans) {
            if (span.start < span.end && span.end <= text.length) {
                text.setSpan(ToneSpan(palette.color(span.kind)), span.start, span.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        gutter.invalidate()
    }

    fun clearSpans() {
        editor.text?.let { clearSpans(it) }
    }

    fun scheduleVisible() {
        removeCallbacks(visibleHighlight)
        postDelayed(visibleHighlight, 40)
    }

    fun highlightVisible() {
        val text = editor.text ?: return
        val layout = editor.layout ?: return
        if (layout.lineCount <= 0 || text.isEmpty()) return
        val top = editor.extendedPaddingTop
        val visible = (editor.height - top - editor.extendedPaddingBottom).coerceAtLeast(0)
        val first = layout.getLineForVertical(editor.scrollY).coerceIn(0, layout.lineCount - 1)
        val last = layout.getLineForVertical(editor.scrollY + visible).coerceIn(first, layout.lineCount - 1)
        val start = layout.getLineStart(first)
        val end = layout.getLineEnd(last).coerceAtMost(text.length)
        if (start >= end) return
        text.getSpans(start, end, ToneSpan::class.java).forEach { text.removeSpan(it) }
        if (language == SourceLanguage.PLAIN) return
        val spans = sourceSpans(text.subSequence(start, end).toString(), language)
        for (span in spans) {
            val from = start + span.start
            val to = start + span.end
            if (from < to && to <= text.length) text.setSpan(ToneSpan(palette.color(span.kind)), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun clearSpans(text: Editable) {
        text.getSpans(0, text.length, ToneSpan::class.java).forEach { text.removeSpan(it) }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

@Composable
internal fun CodeEditor(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    readOnly: Boolean,
    language: SourceLanguage,
    wrap: Boolean,
    fontSize: Int,
    focusRequester: androidx.compose.ui.focus.FocusRequester,
    onIndent: (Boolean) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onFind: () -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val holder = remember { EditorHolder() }
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val palette = remember(dark) {
        HighlightPalette(
            comment = (if (dark) Color(0xFF98A6B7) else Color(0xFF617365)).toArgb(),
            string = (if (dark) Color(0xFFA8D991) else Color(0xFF25713C)).toArgb(),
            number = (if (dark) Color(0xFFFFBC85) else Color(0xFF995000)).toArgb(),
            keyword = (if (dark) Color(0xFFC5A5FF) else Color(0xFF7543AD)).toArgb(),
            type = (if (dark) Color(0xFF66D9CC) else Color(0xFF006D77)).toArgb(),
            function = (if (dark) Color(0xFFFFD580) else Color(0xFF805A00)).toArgb(),
            property = (if (dark) Color(0xFF9CDCFE) else Color(0xFF175F9C)).toArgb(),
        )
    }
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val activeLine = MaterialTheme.colorScheme.primary.toArgb()
    val idleLine = MaterialTheme.colorScheme.outline.toArgb()
    val background = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
    holder.onChange = onValueChange
    holder.onIndent = onIndent
    holder.onUndo = onUndo
    holder.onRedo = onRedo
    holder.onFind = onFind
    holder.onSave = onSave
    holder.readOnly = readOnly

    AndroidView(
        modifier = modifier.focusRequester(focusRequester),
        factory = { context ->
            EditorHost(context).also { host ->
                holder.host = host
                host.editor.onCursor = { start, end ->
                    val text = host.editor.text?.toString().orEmpty()
                    holder.onChange(TextFieldValue(text, TextRange(start.coerceIn(0, text.length), end.coerceIn(0, text.length))))
                }
                host.editor.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        if (host.editor.suppress) return
                        val text = s?.toString().orEmpty()
                        val start = host.editor.selectionStart.coerceIn(0, text.length)
                        val end = host.editor.selectionEnd.coerceIn(0, text.length)
                        host.syncGutter()
                        holder.onChange(TextFieldValue(text, TextRange(start, end)))
                    }
                })
                host.editor.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    val ctrl = event.isCtrlPressed || event.isMetaPressed
                    when {
                        ctrl && keyCode == KeyEvent.KEYCODE_S -> { holder.onSave(); true }
                        ctrl && keyCode == KeyEvent.KEYCODE_F -> { holder.onFind(); true }
                        ctrl && keyCode == KeyEvent.KEYCODE_Z && !holder.readOnly -> { if (event.isShiftPressed) holder.onRedo() else holder.onUndo(); true }
                        ctrl && keyCode == KeyEvent.KEYCODE_Y && !holder.readOnly -> { holder.onRedo(); true }
                        keyCode == KeyEvent.KEYCODE_TAB && !holder.readOnly -> { holder.onIndent(event.isShiftPressed); true }
                        else -> false
                    }
                }
            }
        },
        update = { host ->
            holder.host = host
            host.language = language
            host.palette = palette
            host.gutter.active = activeLine
            host.gutter.idle = idleLine
            host.setBackgroundColor(background)
            val edit = host.editor
            edit.suppress = true
            try {
                edit.setTextColor(textColor)
                val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSize.toFloat(), edit.resources.displayMetrics)
                if (edit.textSize != px) edit.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
                edit.setHorizontallyScrolling(!wrap)
                if (host.readOnlyBound != readOnly) {
                    host.readOnlyBound = readOnly
                    edit.keyListener = if (readOnly) null else TextKeyListener.getInstance()
                }
                val shown = edit.text?.toString().orEmpty()
                if (shown != value.text) {
                    edit.setText(value.text)
                    val start = value.selection.start.coerceIn(0, value.text.length)
                    val end = value.selection.end.coerceIn(0, value.text.length)
                    edit.setSelection(start, end)
                    host.syncGutter()
                } else if (shown.isNotEmpty() || value.selection != TextRange.Zero) {
                    val start = value.selection.start.coerceIn(0, shown.length)
                    val end = value.selection.end.coerceIn(0, shown.length)
                    if (edit.selectionStart != start || edit.selectionEnd != end) {
                        edit.setSelection(start, end)
                    }
                }
                host.gutter.invalidate()
            } finally {
                edit.suppress = false
            }
        },
    )

    LaunchedEffect(value.text, language, palette) {
        val host = holder.host ?: return@LaunchedEffect
        val text = value.text
        if (text.length > FULL_HIGHLIGHT_LIMIT || language == SourceLanguage.PLAIN) {
            host.clearSpans()
            host.scheduleVisible()
            return@LaunchedEffect
        }
        if (text.length > 40_000) delay(80)
        val spans = withContext(Dispatchers.Default) { sourceSpans(text, language) }
        val current = holder.host ?: return@LaunchedEffect
        if (current.editor.text.toString() != text) return@LaunchedEffect
        current.applySpans(spans)
    }
}
