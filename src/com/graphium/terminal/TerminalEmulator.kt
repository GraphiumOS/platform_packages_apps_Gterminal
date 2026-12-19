package com.graphium.terminal

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * A compact VT100/xterm-style terminal emulator: screen buffer, scrollback, SGR colours,
 * cursor movement, erase/insert/delete, scroll regions and the alternate screen.
 * All methods must be called on the same thread (the UI thread).
 */
class TerminalEmulator(
    var rows: Int,
    var cols: Int,
    private val reply: (String) -> Unit,
    private val onChange: () -> Unit,
) {
    class Row(cols: Int) {
        var chars = IntArray(cols) { ' '.code }
        var styles = IntArray(cols) { DEFAULT_STYLE }
    }

    companion object {
        const val DEFAULT = 256
        const val BOLD = 1 shl 18
        const val UNDERLINE = 1 shl 19
        const val INVERSE = 1 shl 20
        // style = fg (9 bits) | bg << 9 (9 bits) | attrs
        val DEFAULT_STYLE = DEFAULT or (DEFAULT shl 9)
        const val MAX_SCROLLBACK = 3000
    }

    var screen = Array(rows) { Row(cols) }
    private var mainScreen = screen
    private var altScreen: Array<Row>? = null
    val scrollback = ArrayDeque<Row>()

    var cx = 0
    var cy = 0
    private var wrapPending = false
    private var style = DEFAULT_STYLE
    private var top = 0
    private var bottom = rows - 1
    private var savedX = 0
    private var savedY = 0
    private var savedStyle = DEFAULT_STYLE

    var cursorVisible = true
    var appCursorKeys = false
    var bracketedPaste = false
    val inAltScreen get() = altScreen != null

    /**
     * Returns the visible text on the cursor row up to [cx], with the shell prompt stripped
     * (everything up to the last "$ ", "# ", or "> "). Used for live auto-complete and restriction
     * checks. Returns empty when inside an alternate-screen app (e.g. vi, top).
     */
    fun currentCommandInput(): String {
        if (inAltScreen || cy !in screen.indices) return ""
        val row = screen[cy]
        val end = cx.coerceIn(0, row.chars.size)
        val sb = StringBuilder(end)
        for (i in 0 until end) sb.appendCodePoint(row.chars[i])
        val raw = sb.toString()
        val promptIdx = maxOf(raw.lastIndexOf("$ "), raw.lastIndexOf("# "), raw.lastIndexOf("> "))
        return if (promptIdx >= 0) raw.substring(promptIdx + 2) else ""
    }

    private enum class State { GROUND, ESC, CSI, OSC, CHARSET }
    private var state = State.GROUND
    private val csi = StringBuilder()
    private var oscEsc = false

    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteBuffer.allocate(8).also { it.flip() }

    fun feed(data: ByteArray, len: Int) {
        val merged = ByteBuffer.allocate(pending.remaining() + len)
        merged.put(pending)
        merged.put(data, 0, len)
        merged.flip()
        val out = CharBuffer.allocate(len + 8)
        decoder.decode(merged, out, false)
        out.flip()
        pending = ByteBuffer.allocate(merged.remaining()).also { it.put(merged); it.flip() }
        while (out.hasRemaining()) {
            val hi = out.get()
            if (Character.isHighSurrogate(hi) && out.hasRemaining()) {
                process(Character.toCodePoint(hi, out.get()))
            } else {
                process(hi.code)
            }
        }
        onChange()
    }

    private fun process(c: Int) {
        when (state) {
            State.GROUND -> ground(c)
            State.ESC -> escape(c)
            State.CSI -> csiChar(c)
            State.CHARSET -> state = State.GROUND
            State.OSC -> {
                if (c == 7 || (oscEsc && c == '\\'.code)) {
                    state = State.GROUND
                    oscEsc = false
                } else {
                    oscEsc = c == 27
                }
            }
        }
    }

    private fun ground(c: Int) {
        when (c) {
            27 -> state = State.ESC
            '\r'.code -> { cx = 0; wrapPending = false }
            '\n'.code, 11, 12 -> { lineFeed(); wrapPending = false }
            8 -> { if (cx > 0) cx--; wrapPending = false }
            9 -> { cx = minOf(cols - 1, (cx / 8 + 1) * 8); wrapPending = false }
            7, 0 -> {}
            else -> if (c >= 32 && c != 127) put(c)
        }
    }

    private fun put(c: Int) {
        if (wrapPending) {
            cx = 0
            lineFeed()
            wrapPending = false
        }
        val row = screen[cy]
        row.chars[cx] = c
        row.styles[cx] = style
        if (cx == cols - 1) wrapPending = true else cx++
    }

    private fun lineFeed() {
        if (cy == bottom) scrollUp(1) else if (cy < rows - 1) cy++
    }

    private fun reverseIndex() {
        if (cy == top) scrollDown(1) else if (cy > 0) cy--
    }

    private fun scrollUp(n: Int) {
        repeat(n) {
            val removed = screen[top]
            if (top == 0 && altScreen == null) {
                scrollback.addLast(removed)
                if (scrollback.size > MAX_SCROLLBACK) scrollback.removeFirst()
            }
            for (i in top until bottom) screen[i] = screen[i + 1]
            screen[bottom] = Row(cols).also { fillBlank(it) }
        }
    }

    private fun scrollDown(n: Int) {
        repeat(n) {
            for (i in bottom downTo top + 1) screen[i] = screen[i - 1]
            screen[top] = Row(cols).also { fillBlank(it) }
        }
    }

    private fun fillBlank(r: Row) {
        val s = (style and (0x1FF shl 9)) or DEFAULT
        r.styles.fill(s)
    }

    private fun escape(c: Int) {
        state = State.GROUND
        when (c.toChar()) {
            '[' -> { csi.setLength(0); state = State.CSI }
            ']' -> { state = State.OSC; oscEsc = false }
            '(', ')', '*', '+' -> state = State.CHARSET
            'c' -> fullReset()
            'M' -> reverseIndex()
            'D' -> lineFeed()
            'E' -> { cx = 0; lineFeed() }
            '7' -> { savedX = cx; savedY = cy; savedStyle = style }
            '8' -> { cx = savedX; cy = savedY; style = savedStyle; wrapPending = false }
            else -> {}
        }
    }

    private fun fullReset() {
        style = DEFAULT_STYLE
        top = 0; bottom = rows - 1
        eraseScreen(2)
        cx = 0; cy = 0
        wrapPending = false
        appCursorKeys = false
        bracketedPaste = false
        cursorVisible = true
    }

    private fun csiChar(c: Int) {
        if (c in 0x30..0x3F || c == ' '.code) {
            csi.append(c.toChar())
            return
        }
        if (c < 0x40 || c > 0x7E) {
            if (c == 27) state = State.ESC
            return
        }
        state = State.GROUND
        val raw = csi.toString()
        val priv = raw.startsWith("?")
        val nums = raw.trimStart('?', '>', '=').split(';').map { it.toIntOrNull() }
        fun p(i: Int, def: Int) = nums.getOrNull(i)?.takeIf { it != 0 } ?: def
        wrapPending = false
        when (c.toChar()) {
            'A' -> cy = maxOf(top.takeIf { cy >= top } ?: 0, cy - p(0, 1))
            'B' -> cy = minOf(bottom.takeIf { cy <= bottom } ?: (rows - 1), cy + p(0, 1))
            'C' -> cx = minOf(cols - 1, cx + p(0, 1))
            'D' -> cx = maxOf(0, cx - p(0, 1))
            'E' -> { cx = 0; cy = minOf(rows - 1, cy + p(0, 1)) }
            'F' -> { cx = 0; cy = maxOf(0, cy - p(0, 1)) }
            'G', '`' -> cx = (p(0, 1) - 1).coerceIn(0, cols - 1)
            'd' -> cy = (p(0, 1) - 1).coerceIn(0, rows - 1)
            'H', 'f' -> { cy = (p(0, 1) - 1).coerceIn(0, rows - 1); cx = (p(1, 1) - 1).coerceIn(0, cols - 1) }
            'J' -> eraseScreen(nums.getOrNull(0) ?: 0)
            'K' -> eraseLine(nums.getOrNull(0) ?: 0)
            'L' -> if (cy in top..bottom) { val s = top; top = cy; scrollDown(p(0, 1)); top = s }
            'M' -> if (cy in top..bottom) { val s = top; top = cy; scrollUp(p(0, 1)); top = s }
            'P' -> shiftLine(p(0, 1), delete = true)
            '@' -> shiftLine(p(0, 1), delete = false)
            'X' -> { val n = p(0, 1); for (i in cx until minOf(cols, cx + n)) clearCell(cy, i) }
            'S' -> scrollUp(p(0, 1))
            'T' -> scrollDown(p(0, 1))
            'm' -> sgr(nums)
            'r' -> {
                val t = p(0, 1) - 1
                val b = (nums.getOrNull(1)?.takeIf { it != 0 } ?: rows) - 1
                if (t < b && b < rows) { top = t; bottom = b }
                cx = 0; cy = 0
            }
            's' -> { savedX = cx; savedY = cy }
            'u' -> { cx = savedX; cy = savedY }
            'h', 'l' -> if (priv) for (n in nums) mode(n ?: 0, c == 'h'.code)
            'n' -> if (!priv) {
                when (nums.getOrNull(0)) {
                    5 -> reply("\u001b[0n")
                    6 -> reply("\u001b[${cy + 1};${cx + 1}R")
                }
            }
            'c' -> if (!raw.startsWith(">")) reply("\u001b[?62;c") else reply("\u001b[>0;0;0c")
        }
    }

    private fun mode(n: Int, on: Boolean) {
        when (n) {
            1 -> appCursorKeys = on
            25 -> cursorVisible = on
            2004 -> bracketedPaste = on
            47, 1047, 1049 -> if (on) enterAlt(n == 1049) else leaveAlt(n == 1049)
        }
    }

    private fun enterAlt(save: Boolean) {
        if (altScreen != null) return
        if (save) { savedX = cx; savedY = cy }
        mainScreen = screen
        screen = Array(rows) { Row(cols) }
        altScreen = screen
        top = 0; bottom = rows - 1
    }

    private fun leaveAlt(restore: Boolean) {
        if (altScreen == null) return
        screen = mainScreen
        altScreen = null
        top = 0; bottom = rows - 1
        if (restore) { cx = savedX; cy = savedY }
    }

    private fun clearCell(y: Int, x: Int) {
        screen[y].chars[x] = ' '.code
        screen[y].styles[x] = (style and (0x1FF shl 9)) or DEFAULT
    }

    private fun eraseLine(mode: Int) {
        val range = when (mode) { 1 -> 0..cx; 2 -> 0 until cols; else -> cx until cols }
        for (x in range) if (x in 0 until cols) clearCell(cy, x)
    }

    private fun eraseScreen(mode: Int) {
        when (mode) {
            0 -> { eraseLine(0); for (y in cy + 1 until rows) for (x in 0 until cols) clearCell(y, x) }
            1 -> { eraseLine(1); for (y in 0 until cy) for (x in 0 until cols) clearCell(y, x) }
            else -> for (y in 0 until rows) for (x in 0 until cols) clearCell(y, x)
        }
    }

    private fun shiftLine(n: Int, delete: Boolean) {
        val row = screen[cy]
        val k = minOf(n, cols - cx)
        if (delete) {
            System.arraycopy(row.chars, cx + k, row.chars, cx, cols - cx - k)
            System.arraycopy(row.styles, cx + k, row.styles, cx, cols - cx - k)
            for (x in cols - k until cols) clearCell(cy, x)
        } else {
            System.arraycopy(row.chars, cx, row.chars, cx + k, cols - cx - k)
            System.arraycopy(row.styles, cx, row.styles, cx + k, cols - cx - k)
            for (x in cx until cx + k) clearCell(cy, x)
        }
    }

    private fun sgr(nums: List<Int?>) {
        var i = 0
        val list = if (nums.isEmpty()) listOf(0) else nums
        while (i < list.size) {
            val n = list[i] ?: 0
            when {
                n == 0 -> style = DEFAULT_STYLE
                n == 1 -> style = style or BOLD
                n == 4 -> style = style or UNDERLINE
                n == 7 -> style = style or INVERSE
                n == 22 -> style = style and BOLD.inv()
                n == 24 -> style = style and UNDERLINE.inv()
                n == 27 -> style = style and INVERSE.inv()
                n in 30..37 -> setFg(n - 30)
                n == 39 -> setFg(DEFAULT)
                n in 40..47 -> setBg(n - 40)
                n == 49 -> setBg(DEFAULT)
                n in 90..97 -> setFg(n - 90 + 8)
                n in 100..107 -> setBg(n - 100 + 8)
                n == 38 || n == 48 -> {
                    val kind = list.getOrNull(i + 1)
                    val color: Int?
                    if (kind == 5) {
                        color = list.getOrNull(i + 2)
                        i += 2
                    } else if (kind == 2) {
                        val r = list.getOrNull(i + 2) ?: 0
                        val g = list.getOrNull(i + 3) ?: 0
                        val b = list.getOrNull(i + 4) ?: 0
                        color = rgbTo256(r, g, b)
                        i += 4
                    } else color = null
                    if (color != null && color in 0..255) if (n == 38) setFg(color) else setBg(color)
                }
            }
            i++
        }
    }

    private fun rgbTo256(r: Int, g: Int, b: Int): Int {
        fun lvl(v: Int) = if (v < 48) 0 else if (v < 115) 1 else (v - 35) / 40
        return 16 + 36 * lvl(r).coerceAtMost(5) + 6 * lvl(g).coerceAtMost(5) + lvl(b).coerceAtMost(5)
    }

    private fun setFg(c: Int) { style = (style and 0x1FF.inv()) or c }
    private fun setBg(c: Int) { style = (style and (0x1FF shl 9).inv()) or (c shl 9) }

    fun resize(newRows: Int, newCols: Int) {
        if (newRows == rows && newCols == cols) return
        fun remake(old: Array<Row>, pushScroll: Boolean): Array<Row> {
            var oldRows = old.toMutableList()
            if (newRows < oldRows.size) {
                // keep the cursor line visible: drop from the top into scrollback
                var drop = oldRows.size - newRows
                val maxDrop = if (pushScroll) cy else 0
                drop = minOf(drop, maxDrop).coerceAtLeast(0)
                repeat(drop) {
                    val r = oldRows.removeAt(0)
                    if (pushScroll) scrollback.addLast(r)
                    cy--
                }
                while (oldRows.size > newRows) oldRows.removeAt(oldRows.size - 1)
            }
            return Array(newRows) { y ->
                val src = oldRows.getOrNull(y)
                Row(newCols).also { dst ->
                    if (src != null) {
                        val n = minOf(newCols, src.chars.size)
                        System.arraycopy(src.chars, 0, dst.chars, 0, n)
                        System.arraycopy(src.styles, 0, dst.styles, 0, n)
                    }
                }
            }
        }
        val wasAlt = altScreen != null
        if (wasAlt) {
            mainScreen = remake(mainScreen, false)
            screen = remake(screen, false)
            altScreen = screen
        } else {
            screen = remake(screen, true)
            mainScreen = screen
        }
        rows = newRows
        cols = newCols
        top = 0; bottom = rows - 1
        cx = cx.coerceIn(0, cols - 1)
        cy = cy.coerceIn(0, rows - 1)
        wrapPending = false
        onChange()
    }
}
