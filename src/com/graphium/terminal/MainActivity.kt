package com.graphium.terminal

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemProperties
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var terminal: TerminalView
    private lateinit var tabs: LinearLayout
    private lateinit var overlay: LinearLayout
    private lateinit var suggestionScroll: HorizontalScrollView
    private lateinit var suggestionRow: LinearLayout
    private lateinit var ctrlButton: Button
    private lateinit var altButton: Button
    private val sessions = mutableListOf<Session>()
    private var current: Session? = null
    private var nextId = 1
    private val handler = Handler(Looper.getMainLooper())
    private var lastSuggestionInput: String? = null
    private var suggestionRefreshPosted = false
    private val refreshSuggestionsRunnable = Runnable {
        suggestionRefreshPosted = false
        refreshSuggestions(force = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BAR
        window.navigationBarColor = BAR
        CommandCatalog.warmPathScan()
        setContentView(buildUi())
        if (isEnabled()) newSession() else showOverlay(true)
    }

    override fun onResume() {
        super.onResume()
        refreshSuggestions(force = true)
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshSuggestionsRunnable)
        sessions.forEach { it.close() }
        super.onDestroy()
    }

    // ---- UI ----

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        // top bar: tabs, new, menu
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR)
            setPadding(dp(8), dp(6), dp(4), dp(6))
        }
        tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabs) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // A new session: a round accent button; the menu: a large ⋮.
        bar.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "+"; textSize = 26f; setTextColor(ON_ACCENT); setPadding(0, 0, 0, dp(2))
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            background = rounded(ACCENT, dp(22).toFloat())
            contentDescription = getString(R.string.new_session)
            setOnClickListener { if (requireEnabled()) newSession() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
        bar.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "⋮"; textSize = 28f; setTextColor(TEXT); setPadding(0, 0, 0, 0)
            minWidth = 0; minimumWidth = 0
            contentDescription = getString(R.string.menu)
            setOnClickListener { v -> showMenu(v) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
        root.addView(bar)

        val frame = android.widget.FrameLayout(this)
        terminal = TerminalView(this)
        frame.addView(terminal, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(TextView(context).apply {
                text = getString(R.string.disabled_hint); setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            })
            addView(Button(context).apply {
                text = getString(R.string.enable); setOnClickListener { askEnable() }
            })
            visibility = View.GONE
        }
        frame.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Live command auto-complete & suggestion bar
        suggestionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        suggestionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(SUGGEST_BAR)
            addView(suggestionRow)
            visibility = if (isAutocompleteEnabled()) View.VISIBLE else View.GONE
        }
        root.addView(suggestionScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))

        terminal.onInputSent = { scheduleSuggestionsRefresh() }
        terminal.onCommandSubmit = { cmd -> handleCommandSubmit(cmd) }

        // Extra keys: two full rows like Termux; Ctrl and Alt stay on for the next key.
        val keys = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BAR)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3)) }) }
        }
        fun key(label: String, seq: String) = keyButton(label) { terminal.sendKey(seq) }
        ctrlButton = keyButton("CTRL") { terminal.ctrlSticky = !terminal.ctrlSticky }
        altButton = keyButton("ALT") { terminal.altSticky = !terminal.altSticky }
        terminal.onModifierChange = { on -> setActive(ctrlButton, on) }
        terminal.onAltChange = { on -> setActive(altButton, on) }
        keys.addView(row(key("ESC", "\u001b"), key("/", "/"), key("-", "-"),
            key("HOME", "\u001b[H"), keyButton("↑") { terminal.sendKey(arrow('A')) },
            key("END", "\u001b[F"), key("PGUP", "\u001b[5~")))
        keys.addView(row(key("TAB", "\t"), ctrlButton, altButton,
            keyButton("←") { terminal.sendKey(arrow('D')) },
            keyButton("↓") { terminal.sendKey(arrow('B')) },
            keyButton("→") { terminal.sendKey(arrow('C')) }, key("PGDN", "\u001b[6~")))
        root.addView(keys)
        return root
    }

    private fun arrow(c: Char) = if (current?.emulator?.appCursorKeys == true) "\u001bO$c" else "\u001b[$c"

    private fun rounded(color: Int, radius: Float) =
        android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = radius }

    /** A key of the extra keys bar: a rounded tile, like the keys of the keyboard. */
    private fun keyButton(label: String, onClick: (View) -> Unit) = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
        text = label; setTextColor(TEXT); textSize = if (label.length > 2) 12f else 17f
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setPadding(0, 0, 0, 0); isAllCaps = false
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33FFFFFF), rounded(KEY, dp(10).toFloat()), null)
        setOnClickListener(onClick)
    }

    /** Ctrl and Alt light up in the accent while they wait for a key. */
    private fun setActive(button: Button, on: Boolean) {
        button.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33FFFFFF),
            rounded(if (on) ACCENT else KEY, dp(10).toFloat()), null)
        button.setTextColor(if (on) ON_ACCENT else TEXT)
    }

    private fun showMenu(anchor: View) {
        val acLabel = getString(
            if (isAutocompleteEnabled()) R.string.autocomplete_on else R.string.autocomplete_off
        )
        PopupMenu(this, anchor).apply {
            menu.add(0, MENU_GUIDE, 0, R.string.commands_guide)
            menu.add(0, MENU_RESTRICTIONS, 1, R.string.directory_restrictions)
            menu.add(0, MENU_AUTOCOMPLETE, 2, acLabel)
            menu.add(0, MENU_RUN_SCRIPT, 3, R.string.run_script)
            menu.add(0, MENU_PASTE, 4, "Paste")
            menu.add(0, MENU_FONT_UP, 5, "Font +")
            menu.add(0, MENU_FONT_DOWN, 6, "Font −")
            menu.add(0, MENU_CLOSE_SESSION, 7, "Close session")
            menu.add(0, MENU_DISABLE, 8, R.string.disable)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    MENU_GUIDE -> openCommandsGuide()
                    MENU_RESTRICTIONS -> startActivity(Intent(this@MainActivity, RestrictionsActivity::class.java))
                    MENU_AUTOCOMPLETE -> toggleAutocomplete()
                    MENU_RUN_SCRIPT -> pickScript()
                    MENU_PASTE -> paste()
                    MENU_FONT_UP -> terminal.changeTextSize(1f)
                    MENU_FONT_DOWN -> terminal.changeTextSize(-1f)
                    MENU_CLOSE_SESSION -> current?.let { s -> closeSession(s) }
                    MENU_DISABLE -> disable()
                }
                true
            }
            show()
        }
    }

    private fun openCommandsGuide() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, CommandsGuideActivity::class.java), REQ_GUIDE)
    }

    private fun isAutocompleteEnabled(): Boolean =
        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).getBoolean(PREF_AUTOCOMPLETE, true)

    private fun toggleAutocomplete() {
        val next = !isAutocompleteEnabled()
        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_AUTOCOMPLETE, next).apply()
        refreshSuggestions(force = true)
    }

    private fun scheduleSuggestionsRefresh() {
        if (suggestionRefreshPosted) return
        suggestionRefreshPosted = true
        handler.postDelayed(refreshSuggestionsRunnable, 50)
    }

    private fun refreshSuggestions(force: Boolean) {
        val s = current
        val show = isAutocompleteEnabled() &&
            overlay.visibility != View.VISIBLE &&
            s != null &&
            !s.emulator.inAltScreen
        if (!show) {
            suggestionScroll.visibility = View.GONE
            lastSuggestionInput = null
            return
        }
        val input = s!!.emulator.currentCommandInput()
        if (!force && input == lastSuggestionInput && suggestionScroll.visibility == View.VISIBLE) {
            return
        }
        lastSuggestionInput = input
        val suggestions = CommandCatalog.suggest(this, input)
        if (suggestions.isEmpty()) {
            suggestionScroll.visibility = View.GONE
            return
        }
        suggestionScroll.visibility = View.VISIBLE
        suggestionRow.removeAllViews()
        for (item in suggestions) {
            val chipBg = when {
                item.isHistory -> CHIP_HISTORY
                item.isPath -> CHIP_PATH
                else -> KEY
            }
            val chipFg = when {
                item.isHistory -> ACCENT
                item.isPath -> CHIP_PATH_TEXT
                else -> TEXT
            }
            val labelText = when {
                item.isHistory -> "↺ ${item.label}"
                else -> item.label
            }
            val chip = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = labelText
                textSize = 12f
                isAllCaps = false
                typeface = Typeface.MONOSPACE
                setTextColor(chipFg)
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(10), 0, dp(10), 0)
                background = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x33FFFFFF),
                    rounded(chipBg, dp(8).toFloat()), null)
                setOnClickListener {
                    terminal.sendKey(item.insertText)
                    scheduleSuggestionsRefresh()
                }
                setOnLongClickListener {
                    Toast.makeText(this@MainActivity, item.description, Toast.LENGTH_SHORT).show()
                    true
                }
            }
            suggestionRow.addView(
                chip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    marginEnd = dp(6)
                },
            )
        }
        suggestionScroll.scrollTo(0, 0)
    }

    private fun handleCommandSubmit(cmd: String): Boolean {
        val trimmed = cmd.trim()
        if (trimmed.isEmpty()) return false
        val blocked = RestrictionPolicy.checkCommand(this, trimmed)
        if (blocked != null) {
            val s = current
            // Cancel current shell line cleanly and print a clear restriction notice.
            s?.send(byteArrayOf(3)) // Ctrl+C
            val notice = "\r\n\u001b[31m[Blocked: ${blocked.op.label} restricted on ${blocked.rule.path} " +
                "(${blocked.path}) — edit in ⋮ → ${getString(R.string.directory_restrictions)}]\u001b[0m\r\n"
            val bytes = notice.toByteArray()
            s?.emulator?.feed(bytes, bytes.size)
            scheduleSuggestionsRefresh()
            return true
        }
        CommandCatalog.recordHistory(this, trimmed)
        scheduleSuggestionsRefresh()
        return false
    }

    private fun paste() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)
        if (!text.isNullOrEmpty()) terminal.paste(text)
    }

    private fun refreshTabs() {
        tabs.removeAllViews()
        // Each session is a pill; the current one in the accent.
        for (s in sessions) {
            val active = s === current
            val b = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.session_tab, s.id); textSize = 14f; isAllCaps = false
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(16), 0, dp(16), 0)
                setTextColor(if (active) ON_ACCENT else TEXT)
                background = rounded(if (active) ACCENT else KEY, dp(18).toFloat())
                setOnClickListener { select(s) }
                setOnLongClickListener { closeSession(s); true }
            }
            tabs.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                marginEnd = dp(6) })
        }
    }

    // ---- sessions ----

    private fun newSession(): Session {
        val s = Session(nextId++) { updated ->
            if (updated === current) {
                terminal.invalidate()
                scheduleSuggestionsRefresh()
            }
        }
        sessions += s
        select(s)
        s.start()
        return s
    }

    private fun select(s: Session) {
        current = s
        terminal.session = s
        refreshTabs()
        refreshSuggestions(force = true)
        terminal.showKeyboard()
    }

    private fun closeSession(s: Session) {
        s.close()
        sessions.remove(s)
        if (sessions.isEmpty()) {
            if (isEnabled()) newSession() else { current = null; terminal.session = null; refreshTabs(); showOverlay(true) }
        } else select(sessions.last())
    }

    // ---- enable / disable the daemon ----

    private fun isEnabled() = SystemProperties.getBoolean(PROP, false)

    private fun requireEnabled(): Boolean {
        if (isEnabled()) return true
        showOverlay(true)
        return false
    }

    private fun showOverlay(show: Boolean) {
        overlay.visibility = if (show) View.VISIBLE else View.GONE
        refreshSuggestions(force = true)
    }

    private fun askEnable() {
        AlertDialog.Builder(this)
            .setTitle(R.string.enable_title)
            .setMessage(R.string.enable_message)
            .setPositiveButton(R.string.enable) { _, _ -> authenticateThenEnable() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun authenticateThenEnable() {
        val km = getSystemService(KeyguardManager::class.java)
        if (km.isDeviceSecure) {
            @Suppress("DEPRECATION")
            val i = km.createConfirmDeviceCredentialIntent(getString(R.string.enable_title), getString(R.string.authenticate))
            if (i != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_AUTH)
                return
            }
        }
        enable()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_AUTH -> if (resultCode == RESULT_OK) enable()
            REQ_SCRIPT -> if (resultCode == RESULT_OK) data?.data?.let { runScript(it) }
            REQ_GUIDE -> if (resultCode == RESULT_OK) {
                val cmd = data?.getStringExtra(CommandsGuideActivity.EXTRA_COMMAND)
                if (!cmd.isNullOrEmpty() && current != null) {
                    terminal.sendKey(cmd)
                    terminal.showKeyboard()
                    scheduleSuggestionsRefresh()
                }
            }
        }
    }

    private fun enable() {
        try {
            SystemProperties.set(PROP, "1")
        } catch (e: RuntimeException) {
            Toast.makeText(this, "Could not enable: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        showOverlay(false)
        // init starts termd asynchronously; give it a moment to create its listener
        handler.postDelayed({ newSession() }, 600)
    }

    private fun disable() {
        sessions.toList().forEach { it.close() }
        sessions.clear()
        current = null
        terminal.session = null
        refreshTabs()
        try { SystemProperties.set(PROP, "0") } catch (_: RuntimeException) {}
        showOverlay(true)
    }

    // ---- scripts ----

    private fun pickScript() {
        if (!requireEnabled()) return
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_SCRIPT)
    }

    private fun runScript(uri: android.net.Uri) {
        val text = try {
            contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot read script: ${e.message}", Toast.LENGTH_LONG).show(); return
        }
        if (text.size > MAX_SCRIPT) { Toast.makeText(this, "Script too large", Toast.LENGTH_LONG).show(); return }
        val s = newSession()
        // feed it to `sh -s` through a quoted heredoc once the shell is up
        handler.postDelayed({
            s.send("sh -s <<'__GTERM_EOF__'\n".toByteArray())
            s.send(text)
            s.send("\n__GTERM_EOF__\n".toByteArray())
        }, 400)
    }

    companion object {
        // Graphium colors: a dark navy bar with tiles, sky-blue accent.
        private const val BAR = 0xFF0B1220.toInt()
        private const val SUGGEST_BAR = 0xFF08101C.toInt()
        private const val KEY = 0xFF1B2A3D.toInt()
        private const val CHIP_HISTORY = 0xFF12273D.toInt()
        private const val CHIP_PATH = 0xFF15292E.toInt()
        private const val CHIP_PATH_TEXT = 0xFF7DD3FC.toInt()
        private const val TEXT = 0xFFE6EDF3.toInt()
        private const val ACCENT = 0xFF38BDF8.toInt()
        private const val ON_ACCENT = 0xFF06263A.toInt()
        const val PROP = "persist.graphium.termd.enabled"
        private const val PREFS_UI = "gterminal_ui"
        private const val PREF_AUTOCOMPLETE = "autocomplete_enabled"
        private const val MENU_GUIDE = 1
        private const val MENU_RESTRICTIONS = 2
        private const val MENU_AUTOCOMPLETE = 3
        private const val MENU_RUN_SCRIPT = 4
        private const val MENU_PASTE = 5
        private const val MENU_FONT_UP = 6
        private const val MENU_FONT_DOWN = 7
        private const val MENU_CLOSE_SESSION = 8
        private const val MENU_DISABLE = 9
        private const val REQ_AUTH = 1
        private const val REQ_SCRIPT = 2
        private const val REQ_GUIDE = 3
        private const val MAX_SCRIPT = 256 * 1024
    }
}
