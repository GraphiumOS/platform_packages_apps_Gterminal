package com.graphium.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Searchable, categorized reference of all GraphiumOS / Android / Toybox commands plus
 * executables discovered in the device PATH. Supports one-tap Insert into the active
 * terminal session and Copy to clipboard.
 */
class CommandsGuideActivity : Activity() {

    private lateinit var searchInput: EditText
    private lateinit var clearSearchBtn: Button
    private lateinit var chipRow: LinearLayout
    private lateinit var listContainer: LinearLayout
    private lateinit var countBadge: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var selectedTab: String = TAB_ALL
    private var query: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BAR
        window.navigationBarColor = BG
        CommandCatalog.warmPathScan()
        setContentView(buildUi())
        renderChips()
        renderList()
        // If PATH binary scan finishes shortly after opening, refresh count / PATH tab.
        handler.postDelayed({
            if (!isFinishing && selectedTab == TAB_PATH) renderList()
        }, 500)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0 && strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun ripple(bgColor: Int, radiusDp: Int) =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(bgColor, radiusDp), null)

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
            setPadding(dp(8), dp(8), dp(12), dp(8))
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
            setPadding(dp(12), 0, dp(8), 0)
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.commands_guide)
            setTextColor(TEXT)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.commands_guide_subtitle)
            setTextColor(SUBTEXT)
            textSize = 12f
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        countBadge = TextView(this).apply {
            textSize = 12f
            setTextColor(ACCENT)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(KEY, 12)
        }
        header.addView(countBadge)
        root.addView(header)

        // Search bar
        val searchWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(BAR)
            setPadding(dp(12), dp(2), dp(12), dp(10))
        }
        val searchBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(CARD, 12, STROKE, 1)
            setPadding(dp(12), dp(2), dp(6), dp(2))
        }
        searchInput = EditText(this).apply {
            hint = getString(R.string.search_commands_hint)
            setHintTextColor(SUBTEXT)
            setTextColor(TEXT)
            textSize = 14f
            background = null
            isSingleLine = true
            setPadding(0, dp(8), dp(6), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    query = s?.toString()?.trim().orEmpty()
                    clearSearchBtn.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                    renderList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        clearSearchBtn = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "×"
            textSize = 18f
            setTextColor(SUBTEXT)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(8), 0, dp(8), 0)
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }
        searchBox.addView(clearSearchBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        searchWrap.addView(searchBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(searchWrap)

        // Category chips bar
        chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(6), dp(12), dp(8))
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(BAR)
            addView(chipRow)
        }
        root.addView(chipScroll)

        // Scrollable cards container
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(24))
        }
        val scroll = ScrollView(this).apply {
            addView(listContainer)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun renderChips() {
        chipRow.removeAllViews()
        val tabs = buildList {
            add(TAB_ALL to "All (${CommandCatalog.COMMANDS.size})")
            for (cat in CommandCatalog.Category.values()) {
                val count = CommandCatalog.COMMANDS.count { it.category == cat }
                add(cat.name to "${cat.label} ($count)")
            }
            add(TAB_PATH to "Device PATH")
        }
        for ((id, label) in tabs) {
            val active = id == selectedTab
            val chip = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setTextColor(if (active) ON_ACCENT else TEXT)
                background = ripple(if (active) ACCENT else KEY, 16)
                setOnClickListener {
                    selectedTab = id
                    renderChips()
                    renderList()
                }
            }
            chipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginEnd = dp(8)
            })
        }
    }

    private fun renderList() {
        listContainer.removeAllViews()
        if (selectedTab == TAB_PATH) {
            renderPathBinaries()
            return
        }

        val q = query.lowercase()
        val docs = CommandCatalog.COMMANDS.filter { doc ->
            val catMatch = selectedTab == TAB_ALL || doc.category.name == selectedTab
            val qMatch = q.isEmpty() ||
                doc.name.lowercase().contains(q) ||
                doc.category.label.lowercase().contains(q) ||
                doc.syntax.lowercase().contains(q) ||
                doc.description.lowercase().contains(q) ||
                doc.example.lowercase().contains(q) ||
                doc.subcommands.any { it.lowercase().contains(q) }
            catMatch && qMatch
        }

        countBadge.text = "${docs.size} cmds"
        if (docs.isEmpty()) {
            listContainer.addView(emptyView(getString(R.string.no_commands_match)))
            return
        }

        if (selectedTab == TAB_ALL) {
            // Group neatly by category with section headers
            val grouped = docs.groupBy { it.category }
            for (cat in CommandCatalog.Category.values()) {
                val catDocs = grouped[cat] ?: continue
                listContainer.addView(buildCategoryHeader(cat, catDocs.size))
                for (doc in catDocs) {
                    listContainer.addView(buildCommandCard(doc))
                }
            }
        } else {
            val activeCat = CommandCatalog.Category.values().firstOrNull { it.name == selectedTab }
            if (activeCat != null) {
                listContainer.addView(buildCategoryHeader(activeCat, docs.size))
            }
            for (doc in docs) {
                listContainer.addView(buildCommandCard(doc))
            }
        }
    }

    private fun buildCategoryHeader(cat: CommandCatalog.Category, count: Int): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = cat.label.uppercase()
            setTextColor(ACCENT)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(TextView(this).apply {
            text = "$count"
            setTextColor(SUBTEXT)
            textSize = 11.5f
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = rounded(KEY, 8)
        })
        wrap.addView(titleRow)
        wrap.addView(TextView(this).apply {
            text = cat.subtitle
            setTextColor(SUBTEXT)
            textSize = 12f
            setPadding(0, dp(2), 0, 0)
        })
        return wrap
    }

    private fun buildCommandCard(doc: CommandCatalog.CommandDoc): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 14, STROKE, 1)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // Top row: command name + category tag
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = doc.name
            setTextColor(ACCENT)
            textSize = 16f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        top.addView(TextView(this).apply {
            text = doc.category.label
            setTextColor(SUBTEXT)
            textSize = 11f
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = ripple(KEY, 8)
            setOnClickListener {
                selectedTab = doc.category.name
                renderChips()
                renderList()
            }
        })
        card.addView(top)

        // Syntax
        card.addView(TextView(this).apply {
            text = doc.syntax
            setTextColor(SUBTEXT)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, dp(4))
        })

        // Description
        card.addView(TextView(this).apply {
            text = doc.description
            setTextColor(TEXT)
            textSize = 13.5f
            setLineSpacing(dp(2).toFloat(), 1f)
        })

        // Subcommand quick chips (if any)
        if (doc.subcommands.isNotEmpty()) {
            val subRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(2))
            }
            for (sub in doc.subcommands) {
                val chip = TextView(this).apply {
                    text = sub
                    setTextColor(TEXT)
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    background = ripple(KEY, 8)
                    setOnClickListener { insertCommand("${doc.name} $sub ") }
                }
                subRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                })
            }
            card.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(subRow)
            })
        }

        // Example + Insert / Copy actions
        val exampleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG, 10)
            setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        exampleBar.addView(TextView(this).apply {
            text = "$ ${doc.example}"
            setTextColor(EXAMPLE_TEXT)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        exampleBar.addView(actionButton(getString(R.string.copy), KEY, TEXT) {
            copyToClipboard(doc.example)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginStart = dp(6)
        })

        exampleBar.addView(actionButton(getString(R.string.insert), ACCENT, ON_ACCENT) {
            insertCommand(doc.example)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginStart = dp(6)
        })

        card.addView(exampleBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        return card.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
    }

    private fun renderPathBinaries() {
        val bins = CommandCatalog.getPathBinaries()
        val q = query.lowercase()
        val filtered = if (q.isEmpty()) bins else bins.filter { it.lowercase().contains(q) }
        countBadge.text = "${filtered.size} bins"

        if (bins.isEmpty()) {
            listContainer.addView(emptyView(getString(R.string.scanning_path_bins)))
            return
        }
        if (filtered.isEmpty()) {
            listContainer.addView(emptyView(getString(R.string.no_commands_match)))
            return
        }

        val info = TextView(this).apply {
            text = getString(R.string.path_bins_header, filtered.size)
            setTextColor(SUBTEXT)
            textSize = 12f
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        listContainer.addView(info)

        val maxShown = 200
        for (bin in filtered.take(maxShown)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(CARD, 10, STROKE, 1)
                setPadding(dp(12), dp(8), dp(8), dp(8))
            }
            row.addView(TextView(this).apply {
                text = bin
                setTextColor(TEXT)
                textSize = 14f
                typeface = Typeface.MONOSPACE
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            row.addView(actionButton("--help", KEY, SUBTEXT) {
                insertCommand("$bin --help")
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(6)
            })
            row.addView(actionButton(getString(R.string.copy), KEY, TEXT) {
                copyToClipboard(bin)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                marginEnd = dp(6)
            })
            row.addView(actionButton(getString(R.string.insert), ACCENT, ON_ACCENT) {
                insertCommand("$bin ")
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)))

            listContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            })
        }

        if (filtered.size > maxShown) {
            listContainer.addView(TextView(this).apply {
                text = getString(R.string.path_bins_truncated, maxShown, filtered.size)
                setTextColor(SUBTEXT)
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
            })
        }
    }

    private fun actionButton(label: String, bg: Int, fg: Int, onClick: () -> Unit) =
        Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(fg)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(10), 0, dp(10), 0)
            background = ripple(bg, 8)
            setOnClickListener { onClick() }
        }

    private fun emptyView(message: String) = TextView(this).apply {
        text = message
        setTextColor(SUBTEXT)
        textSize = 14f
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(36), dp(16), dp(36))
    }

    private fun insertCommand(cmd: String) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_COMMAND, cmd))
        finish()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("command", text))
        Toast.makeText(this, getString(R.string.copied_toast, text), Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_COMMAND = "command"
        private const val TAB_ALL = "ALL"
        private const val TAB_PATH = "PATH"

        private const val BAR = 0xFF0B1220.toInt()
        private const val BG = 0xFF060B14.toInt()
        private const val CARD = 0xFF101B2D.toInt()
        private const val STROKE = 0xFF1E2E45.toInt()
        private const val KEY = 0xFF1B2A3D.toInt()
        private const val TEXT = 0xFFE6EDF3.toInt()
        private const val SUBTEXT = 0xFF94A3B8.toInt()
        private const val EXAMPLE_TEXT = 0xFFBAE6FD.toInt()
        private const val ACCENT = 0xFF38BDF8.toInt()
        private const val ON_ACCENT = 0xFF06263A.toInt()
    }
}
