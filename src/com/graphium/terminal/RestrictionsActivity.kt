package com.graphium.terminal

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.SystemProperties
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Volume & Directory Read/Write/Execute Restrictions manager for GraphiumOS Terminal.
 *
 * Displays all mounted Android storage volumes (internal, SD card, USB OTG) and core system/data
 * directories (`/sdcard`, `/data`, `/data/local/tmp`, `/data/data`, `/system`, `/vendor`,
 * `/product`, `/apex`, `/proc`, `/sys`, `/dev`, `/cache`, `/mnt`, `/`, plus custom paths).
 *
 * Shows live OS/SELinux/mount status probed via `termd` as `uid=2000 (shell)` alongside
 * user-configurable Read (R), Write (W), and Execute (X) enforcement switches.
 */
class RestrictionsActivity : Activity() {

    private lateinit var enforceSwitch: Switch
    private lateinit var probeStatusText: TextView
    private lateinit var filterInput: EditText
    private lateinit var listContainer: LinearLayout

    private var rules: List<RestrictionPolicy.PathRule> = emptyList()
    private var probes: Map<String, RestrictionPolicy.LiveProbe> = emptyMap()
    private var probing: Boolean = false
    private var filterQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BAR
        window.navigationBarColor = BG
        setContentView(buildUi())
        reloadRulesAndProbe()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0 && strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun ripple(bgColor: Int, radiusDp: Int, strokeColor: Int = 0) =
        RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            rounded(bgColor, radiusDp, strokeColor, if (strokeColor != 0) 1 else 0),
            null,
        )

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            fitsSystemWindows = true
        }

        // Top app bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR)
            setPadding(dp(8), dp(8), dp(10), dp(8))
        }
        header.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "←"
            textSize = 22f
            setTextColor(TEXT)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(10), 0, dp(10), 0)
            background = ripple(KEY, 20)
            contentDescription = getString(R.string.back)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(42), dp(42)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.directory_restrictions)
            setTextColor(TEXT)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.restrictions_subtitle)
            setTextColor(SUBTEXT)
            textSize = 12f
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Refresh probe button
        header.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "↻"
            textSize = 20f
            setTextColor(TEXT)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            background = ripple(KEY, 20)
            contentDescription = getString(R.string.refresh_probe)
            setOnClickListener { reloadRulesAndProbe() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(6) })

        // Add custom path button
        header.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "+"
            textSize = 24f
            setTextColor(ON_ACCENT)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(0, 0, 0, dp(2))
            background = ripple(ACCENT, 20)
            contentDescription = getString(R.string.add_custom_path)
            setOnClickListener { showAddPathDialog() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))

        root.addView(header)

        // Scrollable body
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(24))
        }

        // Controls card: master toggle + explanation + presets + live probe status
        val controlCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 14, STROKE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toggleRow.addView(TextView(this).apply {
            text = getString(R.string.enforce_restrictions)
            setTextColor(TEXT)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        enforceSwitch = Switch(this).apply {
            isChecked = RestrictionPolicy.isEnforceEnabled(this@RestrictionsActivity)
            setOnCheckedChangeListener { _, checked ->
                RestrictionPolicy.setEnforceEnabled(this@RestrictionsActivity, checked)
                renderList()
            }
        }
        toggleRow.addView(enforceSwitch)
        controlCard.addView(toggleRow)

        controlCard.addView(TextView(this).apply {
            text = getString(R.string.restrictions_note)
            setTextColor(SUBTEXT)
            textSize = 12f
            setPadding(0, dp(6), 0, dp(8))
            setLineSpacing(dp(2).toFloat(), 1f)
        })

        probeStatusText = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(ACCENT)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(BG, 8)
        }
        controlCard.addView(probeStatusText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Quick preset buttons
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        fun presetBtn(label: String, preset: RestrictionPolicy.Preset) =
            Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                textSize = 12f
                isAllCaps = false
                setTextColor(TEXT)
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                background = ripple(KEY, 10, STROKE)
                setOnClickListener {
                    RestrictionPolicy.applyPreset(this@RestrictionsActivity, preset)
                    rules = RestrictionPolicy.getRules(this@RestrictionsActivity)
                    renderList()
                    Toast.makeText(this@RestrictionsActivity, getString(R.string.preset_applied, label), Toast.LENGTH_SHORT).show()
                }
            }
        presetRow.addView(presetBtn(getString(R.string.preset_standard), RestrictionPolicy.Preset.STANDARD),
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) })
        presetRow.addView(presetBtn(getString(R.string.preset_read_only), RestrictionPolicy.Preset.SAFE_READ_ONLY),
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) })
        presetRow.addView(presetBtn(getString(R.string.preset_strict), RestrictionPolicy.Preset.STRICT),
            LinearLayout.LayoutParams(0, dp(34), 1f))
        controlCard.addView(presetRow)

        body.addView(controlCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // Filter box
        filterInput = EditText(this).apply {
            hint = getString(R.string.filter_paths_hint)
            setHintTextColor(SUBTEXT)
            setTextColor(TEXT)
            textSize = 14f
            isSingleLine = true
            background = rounded(CARD, 12, STROKE, 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    filterQuery = s?.toString()?.trim().orEmpty()
                    renderList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        body.addView(filterInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listContainer)

        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun reloadRulesAndProbe() {
        rules = RestrictionPolicy.getRules(this)
        renderList()

        val daemonOn = SystemProperties.getBoolean(MainActivity.PROP, false)
        if (!daemonOn) {
            probing = false
            probes = emptyMap()
            probeStatusText.text = getString(R.string.probe_daemon_off)
            probeStatusText.setTextColor(WARN_FG)
            renderList()
            return
        }

        probing = true
        probeStatusText.text = getString(R.string.probe_running)
        probeStatusText.setTextColor(ACCENT)
        RestrictionPolicy.probeLivePermissions(rules.map { it.path }) { result ->
            if (isFinishing || isDestroyed) return@probeLivePermissions
            probing = false
            probes = result
            if (result.isEmpty()) {
                probeStatusText.text = getString(R.string.probe_failed)
                probeStatusText.setTextColor(WARN_FG)
            } else {
                probeStatusText.text = getString(R.string.probe_ready, result.size)
                probeStatusText.setTextColor(ALLOW_FG)
            }
            renderList()
        }
    }

    private fun renderList() {
        listContainer.removeAllViews()
        val q = filterQuery.lowercase()
        val filtered = if (q.isEmpty()) {
            rules
        } else {
            rules.filter { it.path.lowercase().contains(q) || it.label.lowercase().contains(q) }
        }

        val volumes = filtered.filter { it.isVolume }
        val dirs = filtered.filter { !it.isVolume }

        if (volumes.isNotEmpty()) {
            listContainer.addView(sectionHeader(getString(R.string.section_volumes, volumes.size)))
            for (rule in volumes) listContainer.addView(buildRuleCard(rule))
        }
        if (dirs.isNotEmpty()) {
            listContainer.addView(sectionHeader(getString(R.string.section_directories, dirs.size)))
            for (rule in dirs) listContainer.addView(buildRuleCard(rule))
        }
        if (volumes.isEmpty() && dirs.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = getString(R.string.no_paths_match)
                setTextColor(SUBTEXT)
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(28), dp(16), dp(28))
            })
        }
    }

    private fun sectionHeader(title: String) = TextView(this).apply {
        text = title.uppercase()
        setTextColor(ACCENT)
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.06f
        setPadding(dp(4), dp(6), dp(4), dp(8))
    }

    private fun buildRuleCard(rule: RestrictionPolicy.PathRule): View {
        val enforceOn = RestrictionPolicy.isEnforceEnabled(this)
        val probe = probes[rule.path]

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 14, STROKE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // Title row
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = rule.label
            setTextColor(TEXT)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (rule.isCustom) {
            titleRow.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = "×"
                textSize = 18f
                setTextColor(DENY_FG)
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(8), 0, dp(8), 0)
                background = ripple(DENY_BG, 14)
                contentDescription = getString(R.string.remove_custom_path)
                setOnClickListener {
                    RestrictionPolicy.removeCustomPath(this@RestrictionsActivity, rule.path)
                    rules = RestrictionPolicy.getRules(this@RestrictionsActivity)
                    renderList()
                }
            }, LinearLayout.LayoutParams(dp(30), dp(30)))
        }
        card.addView(titleRow)

        // Monospace path
        card.addView(TextView(this).apply {
            text = rule.path
            setTextColor(ACCENT)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, dp(6))
        })

        // Live OS / SELinux probe info
        val probeText = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = rounded(BG, 8)
            when {
                probe != null && probe.exists -> {
                    val rChar = if (probe.osRead) "R" else "-"
                    val wChar = if (probe.osWrite) "W" else "-"
                    val xChar = if (probe.osExec) "X" else "-"
                    val parts = mutableListOf("OS (uid 2000): $rChar$wChar$xChar")
                    if (probe.mountFlags.isNotBlank()) parts += probe.mountFlags
                    if (probe.modeAndOwner.isNotBlank() && probe.modeAndOwner != "?") parts += probe.modeAndOwner
                    var line = parts.joinToString("  ·  ")
                    if (probe.selinuxContext.isNotBlank() && probe.selinuxContext != "?" && probe.selinuxContext != "-") {
                        line += "\nSELinux: ${probe.selinuxContext}"
                    }
                    text = line
                    setTextColor(SUBTEXT)
                }
                probe != null && !probe.exists -> {
                    text = getString(R.string.probe_not_present)
                    setTextColor(WARN_FG)
                }
                probing -> {
                    text = getString(R.string.probe_checking)
                    setTextColor(SUBTEXT)
                }
                else -> {
                    text = getString(R.string.probe_unavailable)
                    setTextColor(SUBTEXT)
                }
            }
        }
        card.addView(probeText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // R / W / X interactive pills
        val pillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            alpha = if (enforceOn) 1f else 0.55f
        }
        pillsRow.addView(
            rwxPill("R  Read", rule.allowRead) {
                toggleBit(rule, RestrictionPolicy.Op.READ, probe)
            },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) },
        )
        pillsRow.addView(
            rwxPill("W  Write", rule.allowWrite) {
                toggleBit(rule, RestrictionPolicy.Op.WRITE, probe)
            },
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) },
        )
        pillsRow.addView(
            rwxPill("X  Exec", rule.allowExec) {
                toggleBit(rule, RestrictionPolicy.Op.EXECUTE, probe)
            },
            LinearLayout.LayoutParams(0, dp(38), 1f),
        )
        card.addView(pillsRow)

        return card.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
    }

    private fun rwxPill(label: String, allowed: Boolean, onClick: () -> Unit): Button {
        val bg = if (allowed) ALLOW_BG else DENY_BG
        val fg = if (allowed) ALLOW_FG else DENY_FG
        val border = if (allowed) ALLOW_BORDER else DENY_BORDER
        return Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = if (allowed) "✓ $label" else "✕ $label"
            textSize = 12.5f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(6), 0, dp(6), 0)
            background = ripple(bg, 10, border)
            setOnClickListener { onClick() }
        }
    }

    private fun toggleBit(
        rule: RestrictionPolicy.PathRule,
        op: RestrictionPolicy.Op,
        probe: RestrictionPolicy.LiveProbe?,
    ) {
        val updated = when (op) {
            RestrictionPolicy.Op.READ -> rule.copy(allowRead = !rule.allowRead)
            RestrictionPolicy.Op.WRITE -> rule.copy(allowWrite = !rule.allowWrite)
            RestrictionPolicy.Op.EXECUTE -> rule.copy(allowExec = !rule.allowExec)
        }
        RestrictionPolicy.updateRule(this, updated)
        rules = RestrictionPolicy.getRules(this)
        renderList()

        // Inform user if they allowed something that Android/SELinux itself denies for uid=2000
        val nowAllowed = when (op) {
            RestrictionPolicy.Op.READ -> updated.allowRead
            RestrictionPolicy.Op.WRITE -> updated.allowWrite
            RestrictionPolicy.Op.EXECUTE -> updated.allowExec
        }
        val osAllowed = when (op) {
            RestrictionPolicy.Op.READ -> probe?.osRead
            RestrictionPolicy.Op.WRITE -> probe?.osWrite
            RestrictionPolicy.Op.EXECUTE -> probe?.osExec
        }
        if (nowAllowed && probe != null && probe.exists && osAllowed == false) {
            Toast.makeText(
                this,
                getString(R.string.os_restricts_warning, op.label, rule.path),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun showAddPathDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val pathInput = EditText(this).apply {
            hint = "/data/local/tmp/myfolder"
            isSingleLine = true
            typeface = Typeface.MONOSPACE
        }
        container.addView(pathInput)

        val cbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val cbR = CheckBox(this).apply { text = "Read"; isChecked = true }
        val cbW = CheckBox(this).apply { text = "Write"; isChecked = false }
        val cbX = CheckBox(this).apply { text = "Exec"; isChecked = false }
        cbRow.addView(cbR, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cbRow.addView(cbW, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cbRow.addView(cbX, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(cbRow)

        AlertDialog.Builder(this)
            .setTitle(R.string.add_custom_path)
            .setMessage(R.string.add_custom_path_message)
            .setView(container)
            .setPositiveButton(R.string.add) { _, _ ->
                val raw = pathInput.text.toString().trim()
                if (!RestrictionPolicy.addCustomPath(this, raw, cbR.isChecked, cbW.isChecked, cbX.isChecked)) {
                    Toast.makeText(this, R.string.invalid_path_error, Toast.LENGTH_SHORT).show()
                } else {
                    reloadRulesAndProbe()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        private const val BAR = 0xFF0B1220.toInt()
        private const val BG = 0xFF060B14.toInt()
        private const val CARD = 0xFF101B2D.toInt()
        private const val STROKE = 0xFF1E2E45.toInt()
        private const val KEY = 0xFF1B2A3D.toInt()
        private const val TEXT = 0xFFE6EDF3.toInt()
        private const val SUBTEXT = 0xFF94A3B8.toInt()
        private const val ACCENT = 0xFF38BDF8.toInt()
        private const val ON_ACCENT = 0xFF06263A.toInt()

        private const val ALLOW_BG = 0xFF123325.toInt()
        private const val ALLOW_BORDER = 0xFF22C55E.toInt()
        private const val ALLOW_FG = 0xFF4ADE80.toInt()
        private const val DENY_BG = 0xFF3A161C.toInt()
        private const val DENY_BORDER = 0xFFEF4444.toInt()
        private const val DENY_FG = 0xFFF87171.toInt()
        private const val WARN_FG = 0xFFFBBF24.toInt()
    }
}
