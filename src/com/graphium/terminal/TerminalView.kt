package com.graphium.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/** Draws a [Session]'s emulator and turns key and touch events into terminal input. */
class TerminalView(context: Context) : View(context) {
    var session: Session? = null
        set(value) { field = value; scrollOffset = 0; requestLayout(); post { applySize() }; invalidate() }
    var ctrlSticky = false
        set(value) { field = value; onModifierChange?.invoke(value) }
    var onModifierChange: ((Boolean) -> Unit)? = null

    /** A sticky Alt: the next character is sent with an ESC before it. */
    var altSticky = false
        set(value) { field = value; onAltChange?.invoke(value) }
    var onAltChange: ((Boolean) -> Unit)? = null

    /**
     * Called right before sending Enter (`\r`) when not in alt-screen. Return `true` to consume
     * and block the command (e.g. blocked by directory restrictions).
     */
    var onCommandSubmit: ((String) -> Boolean)? = null
    /** Called whenever input is sent so the host activity can refresh suggestions. */
    var onInputSent: (() -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val bgPaint = Paint()
    private var charW = 1f
    private var lineH = 1f
    private var baseline = 0f
    private var scrollOffset = 0 // lines scrolled back into history
    private var scrollRemainder = 0f
    // The size chosen with Font + / Font -, kept between sessions; 17sp by default.
    private val prefs = context.getSharedPreferences("terminal", Context.MODE_PRIVATE)
    private var textSizePx = prefs.getFloat(PREF_TEXT_SIZE_SP, DEFAULT_TEXT_SIZE_SP) *
        resources.displayMetrics.scaledDensity

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.BLACK)
        applyTextSize()
    }

    fun changeTextSize(deltaSp: Float) {
        textSizePx = (textSizePx + deltaSp * resources.displayMetrics.scaledDensity)
            .coerceIn(8f * resources.displayMetrics.scaledDensity, 32f * resources.displayMetrics.scaledDensity)
        applyTextSize()
        applySize()
        invalidate()
        prefs.edit().putFloat(PREF_TEXT_SIZE_SP,
            textSizePx / resources.displayMetrics.scaledDensity).apply()
    }

    private fun applyTextSize() {
        paint.textSize = textSizePx
        charW = paint.measureText("M")
        val fm = paint.fontMetrics
        lineH = fm.descent - fm.ascent
        baseline = -fm.ascent
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = applySize()

    private fun applySize() {
        val s = session ?: return
        if (width <= 0 || height <= 0) return
        val cols = maxOf(2, (width / charW).toInt())
        val rows = maxOf(2, (height / lineH).toInt())
        s.resize(rows, cols)
    }

    fun showKeyboard() {
        requestFocus()
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        val s = session ?: return
        val em = s.emulator
        val hist = em.scrollback
        scrollOffset = scrollOffset.coerceIn(0, hist.size)
        val rows = em.rows
        val cols = em.cols
        canvas.drawColor(Color.BLACK)
        for (screenRow in 0 until rows) {
            // line index counted from the top of history+screen
            val idx = hist.size - scrollOffset + screenRow
            val row = if (idx < hist.size) hist[idx] else em.screen.getOrNull(idx - hist.size) ?: continue
            drawRow(canvas, row, screenRow * lineH, cols)
        }
        if (scrollOffset == 0 && em.cursorVisible && hasFocus()) {
            paint.color = Color.argb(160, 255, 255, 255)
            val x = em.cx * charW
            val y = em.cy * lineH
            canvas.drawRect(x, y, x + charW, y + lineH, paint)
        }
    }

    private fun drawRow(canvas: Canvas, row: TerminalEmulator.Row, y: Float, cols: Int) {
        val n = minOf(cols, row.chars.size)
        var x = 0
        while (x < n) {
            val st = row.styles[x]
            var end = x + 1
            while (end < n && row.styles[end] == st) end++
            var fg = st and 0x1FF
            var bg = (st shr 9) and 0x1FF
            if (st and TerminalEmulator.INVERSE != 0) {
                val tf = if (fg == TerminalEmulator.DEFAULT) 7 else fg
                val tb = if (bg == TerminalEmulator.DEFAULT) 0 else bg
                fg = tb; bg = tf
            }
            if (bg != TerminalEmulator.DEFAULT) {
                bgPaint.color = color(bg, false)
                canvas.drawRect(x * charW, y, end * charW, y + lineH, bgPaint)
            }
            val sb = StringBuilder(end - x)
            for (i in x until end) sb.appendCodePoint(row.chars[i])
            if (sb.isNotBlank()) {
                val bold = st and TerminalEmulator.BOLD != 0
                paint.color = color(fg, bold)
                paint.isFakeBoldText = bold
                paint.isUnderlineText = st and TerminalEmulator.UNDERLINE != 0
                canvas.drawText(sb.toString(), x * charW, y + baseline, paint)
            }
            x = end
        }
        paint.isFakeBoldText = false
        paint.isUnderlineText = false
    }

    private fun color(i: Int, bold: Boolean): Int {
        if (i == TerminalEmulator.DEFAULT) return if (bold) Color.WHITE else Color.rgb(0xDD, 0xDD, 0xDD)
        return PALETTE[if (bold && i < 8) i + 8 else i]
    }

    // ---- touch ----

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean { showKeyboard(); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val em = session?.emulator ?: return false
            if (em.inAltScreen) {
                // full-screen apps: turn scrolling into arrow keys
                scrollRemainder += dy / lineH
                while (scrollRemainder >= 1) { sendKey(if (em.appCursorKeys) "\u001bOB" else "\u001b[B"); scrollRemainder-- }
                while (scrollRemainder <= -1) { sendKey(if (em.appCursorKeys) "\u001bOA" else "\u001b[A"); scrollRemainder++ }
                return true
            }
            scrollRemainder -= dy / lineH
            val lines = scrollRemainder.toInt()
            if (lines != 0) {
                scrollRemainder -= lines
                scrollOffset = (scrollOffset + lines).coerceIn(0, em.scrollback.size)
                invalidate()
            }
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event)

    fun scrollToBottom() { scrollOffset = 0 }

    // ---- input ----

    fun sendKey(s: String) {
        scrollToBottom()
        if ((s.contains('\r') || s.contains('\n')) && session?.emulator?.inAltScreen == false) {
            val prefix = session?.emulator?.currentCommandInput().orEmpty()
            val clean = s.removePrefix("\u001b[200~").removeSuffix("\u001b[201~")
            val lines = clean.split('\r', '\n')
            for (i in 0 until lines.size - 1) {
                val cmd = (if (i == 0) prefix + lines[i] else lines[i]).trim()
                if (cmd.isNotEmpty() && onCommandSubmit?.invoke(cmd) == true) {
                    onInputSent?.invoke()
                    return
                }
            }
        }
        session?.send(s.toByteArray())
        onInputSent?.invoke()
    }

    private fun sendText(text: CharSequence) {
        var t = text.toString()
        if (ctrlSticky && t.length == 1) {
            val c = t[0].uppercaseChar()
            if (c in '@'..'_') t = (c.code and 0x1f).toChar().toString()
            ctrlSticky = false
        }
        if (altSticky) {
            t = "\u001b" + t
            altSticky = false
        }
        sendKey(t)
    }

    fun paste(text: CharSequence) {
        val em = session?.emulator ?: return
        if (em.bracketedPaste) sendKey("\u001b[200~$text\u001b[201~") else sendKey(text.toString())
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                sendText(text); return true
            }
            override fun deleteSurroundingText(before: Int, after: Int): Boolean {
                repeat(maxOf(before, 1)) { sendKey("\u007f") }; return true
            }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                sendText(text); return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val app = session?.emulator?.appCursorKeys == true
        val seq: String? = when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
            KeyEvent.KEYCODE_DEL -> "\u007f"
            KeyEvent.KEYCODE_FORWARD_DEL -> "\u001b[3~"
            KeyEvent.KEYCODE_TAB -> "\t"
            KeyEvent.KEYCODE_ESCAPE -> "\u001b"
            KeyEvent.KEYCODE_DPAD_UP -> if (app) "\u001bOA" else "\u001b[A"
            KeyEvent.KEYCODE_DPAD_DOWN -> if (app) "\u001bOB" else "\u001b[B"
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (app) "\u001bOC" else "\u001b[C"
            KeyEvent.KEYCODE_DPAD_LEFT -> if (app) "\u001bOD" else "\u001b[D"
            KeyEvent.KEYCODE_MOVE_HOME -> "\u001b[H"
            KeyEvent.KEYCODE_MOVE_END -> "\u001b[F"
            KeyEvent.KEYCODE_PAGE_UP -> "\u001b[5~"
            KeyEvent.KEYCODE_PAGE_DOWN -> "\u001b[6~"
            else -> null
        }
        if (seq != null) { sendKey(seq); return true }
        val u = event.unicodeChar
        if (u != 0 && !event.isAltPressed) {
            if (event.isCtrlPressed || ctrlSticky) {
                val c = u.toChar().uppercaseChar()
                if (c in '@'..'_') { sendKey((c.code and 0x1f).toChar().toString()); ctrlSticky = false; return true }
            }
            sendText(String(Character.toChars(u)))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        private const val PREF_TEXT_SIZE_SP = "text_size_sp"
        private const val DEFAULT_TEXT_SIZE_SP = 17f

        private val PALETTE = IntArray(256).also { p ->
            val base = intArrayOf(
                0x000000, 0xCD3131, 0x0DBC79, 0xE5E510, 0x2472C8, 0xBC3FBC, 0x11A8CD, 0xE5E5E5,
                0x666666, 0xF14C4C, 0x23D18B, 0xF5F543, 0x3B8EEA, 0xD670D6, 0x29B8DB, 0xFFFFFF,
            )
            for (i in 0 until 16) p[i] = 0xFF000000.toInt() or base[i]
            val steps = intArrayOf(0, 95, 135, 175, 215, 255)
            for (i in 0 until 216) {
                p[16 + i] = Color.rgb(steps[i / 36], steps[(i / 6) % 6], steps[i % 6])
            }
            for (i in 0 until 24) { val v = 8 + i * 10; p[232 + i] = Color.rgb(v, v, v) }
        }
    }
}
