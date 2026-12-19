package com.graphium.terminal

import android.content.Context
import android.os.storage.StorageManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Per-volume and per-directory Read / Write / Execute access control & live shell permission
 * inspector for GraphiumOS Terminal.
 *
 * Combines:
 *  1) Real OS/SELinux/mount status probed via `termd` as uid=2000 (shell), showing what Android
 *     itself allows (R/W/X, ro/rw, noexec, octal mode, SELinux context).
 *  2) User-customizable Gterminal restriction rules (R/W/X per volume or directory) enforced
 *     before commands run in the terminal and during path auto-complete.
 */
object RestrictionPolicy {

    enum class Op(val label: String) {
        READ("Read"),
        WRITE("Write"),
        EXECUTE("Execute"),
    }

    data class PathRule(
        val path: String,
        val label: String,
        val isVolume: Boolean,
        val isCustom: Boolean,
        val allowRead: Boolean,
        val allowWrite: Boolean,
        val allowExec: Boolean,
    )

    data class LiveProbe(
        val path: String,
        val exists: Boolean,
        val osRead: Boolean,
        val osWrite: Boolean,
        val osExec: Boolean,
        val mountFlags: String,
        val modeAndOwner: String,
        val selinuxContext: String,
    )

    data class BlockResult(
        val path: String,
        val op: Op,
        val rule: PathRule,
    )

    enum class Preset {
        STANDARD,
        SAFE_READ_ONLY,
        STRICT,
    }

    private const val PREFS = "gterminal_restrictions"
    private const val KEY_ENFORCE = "enforce_enabled"
    private const val KEY_RULES = "rules_json"

    private val DEFAULT_ENTRIES: List<PathRule> = listOf(
        // Storage & Volumes
        PathRule("/sdcard", "Internal Shared Storage (/sdcard)", true, false, true, true, false),
        PathRule("/storage/emulated/0", "User 0 Storage", true, false, true, true, false),
        PathRule("/storage", "All Mounted Volumes (/storage)", true, false, true, true, false),
        PathRule("/mnt", "Mount Points (/mnt)", true, false, true, false, false),
        // Data Partition
        PathRule("/data/local/tmp", "Shell Workspace (/data/local/tmp)", false, false, true, true, true),
        PathRule("/data", "Userdata Root (/data)", false, false, true, false, false),
        PathRule("/data/data", "App Private Data (/data/data)", false, false, false, false, false),
        PathRule("/data/app", "Installed Apps (/data/app)", false, false, true, false, false),
        PathRule("/data/system", "System State (/data/system)", false, false, false, false, false),
        PathRule("/data/misc", "System Misc (/data/misc)", false, false, false, false, false),
        // System & Vendor Partitions
        PathRule("/system/bin", "System Binaries (/system/bin)", false, false, true, false, true),
        PathRule("/system", "System Partition (/system)", true, false, true, false, true),
        PathRule("/system_ext", "System Ext (/system_ext)", true, false, true, false, true),
        PathRule("/product", "Product Partition (/product)", true, false, true, false, true),
        PathRule("/vendor", "Vendor Partition (/vendor)", true, false, true, false, true),
        PathRule("/apex", "APEX Modules (/apex)", true, false, true, false, true),
        // Kernel & Virtual Filesystems
        PathRule("/proc", "Kernel Processes (/proc)", false, false, true, false, false),
        PathRule("/sys", "Kernel Sysfs (/sys)", false, false, true, false, false),
        PathRule("/dev", "Device Nodes (/dev)", false, false, true, false, false),
        PathRule("/cache", "Cache Partition (/cache)", true, false, true, false, false),
        PathRule("/", "Root Filesystem (/)", true, false, true, false, false),
    )

    private val WRITE_COMMANDS = setOf(
        "rm", "rmdir", "mkdir", "touch", "mv", "cp", "chmod", "chown", "ln", "tee",
        "dd", "vi", "nano", "truncate", "install", "unzip", "gzip", "gunzip",
    )

    private val READ_COMMANDS = setOf(
        "ls", "cat", "head", "tail", "less", "more", "grep", "find", "stat", "du",
        "wc", "sort", "uniq", "cut", "awk", "sed", "strings", "xxd", "od", "diff",
        "cmp", "sha256sum", "md5sum", "file", "realpath", "cd",
    )

    private val EXEC_COMMANDS = setOf("sh", "bash", "mksh", "exec", "source", ".")

    fun isEnforceEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENFORCE, true)

    fun setEnforceEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENFORCE, enabled).apply()
    }

    /** Returns all configured rules, merged with any dynamically mounted external/USB storage volumes. */
    fun getRules(context: Context): List<PathRule> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedJson = prefs.getString(KEY_RULES, null)
        val savedMap = LinkedHashMap<String, PathRule>()
        if (!savedJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(savedJson)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val path = normalizePath(o.getString("path"))
                    savedMap[path] = PathRule(
                        path = path,
                        label = o.optString("label", path),
                        isVolume = o.optBoolean("isVolume", false),
                        isCustom = o.optBoolean("isCustom", false),
                        allowRead = o.optBoolean("r", true),
                        allowWrite = o.optBoolean("w", false),
                        allowExec = o.optBoolean("x", false),
                    )
                }
            } catch (_: Exception) {
                savedMap.clear()
            }
        }

        val merged = LinkedHashMap<String, PathRule>()
        // 1. Dynamically discovered Android storage volumes (internal, SD card, USB OTG)
        val sm = context.getSystemService(StorageManager::class.java)
        sm?.storageVolumes?.forEach { vol ->
            val dir = vol.directory ?: return@forEach
            val path = normalizePath(dir.absolutePath)
            val desc = vol.getDescription(context)?.takeIf { it.isNotBlank() } ?: path
            merged[path] = savedMap[path] ?: PathRule(
                path = path,
                label = "$desc ($path)",
                isVolume = true,
                isCustom = false,
                allowRead = true,
                allowWrite = !vol.isRemovable,
                allowExec = false,
            )
        }
        // 2. Built-in default volumes and directories
        for (def in DEFAULT_ENTRIES) {
            if (def.path !in merged) {
                merged[def.path] = savedMap[def.path] ?: def
            }
        }
        // 3. Any custom user-added paths
        for ((p, rule) in savedMap) {
            if (p !in merged) merged[p] = rule
        }
        return merged.values.toList()
    }

    fun saveRules(context: Context, rules: List<PathRule>) {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(
                JSONObject()
                    .put("path", normalizePath(r.path))
                    .put("label", r.label)
                    .put("isVolume", r.isVolume)
                    .put("isCustom", r.isCustom)
                    .put("r", r.allowRead)
                    .put("w", r.allowWrite)
                    .put("x", r.allowExec)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RULES, arr.toString()).apply()
    }

    fun updateRule(context: Context, updated: PathRule) {
        val list = getRules(context).map { if (it.path == updated.path) updated else it }
        saveRules(context, list)
    }

    fun addCustomPath(context: Context, rawPath: String, r: Boolean, w: Boolean, x: Boolean): Boolean {
        val path = normalizePath(rawPath)
        if (!path.startsWith("/")) return false
        val list = getRules(context).toMutableList()
        val idx = list.indexOfFirst { it.path == path }
        val rule = PathRule(path, "Custom ($path)", isVolume = false, isCustom = true, r, w, x)
        if (idx >= 0) list[idx] = rule else list.add(0, rule)
        saveRules(context, list)
        return true
    }

    fun removeCustomPath(context: Context, path: String) {
        val norm = normalizePath(path)
        val list = getRules(context).filterNot { it.path == norm && it.isCustom }
        saveRules(context, list)
    }

    fun applyPreset(context: Context, preset: Preset) {
        val current = getRules(context)
        val updated = current.map { r ->
            when (preset) {
                Preset.STANDARD -> DEFAULT_ENTRIES.firstOrNull { it.path == r.path } ?: r.copy(
                    allowRead = true,
                    allowWrite = r.path.startsWith("/data/local/tmp") || r.path.startsWith("/sdcard") || r.path.startsWith("/storage"),
                    allowExec = r.path.startsWith("/data/local/tmp") || r.path.startsWith("/system") || r.path.startsWith("/vendor") || r.path.startsWith("/product") || r.path.startsWith("/apex"),
                )
                Preset.SAFE_READ_ONLY -> r.copy(
                    allowRead = r.path !in setOf("/data/data", "/data/system", "/data/misc"),
                    allowWrite = r.path == "/data/local/tmp",
                    allowExec = r.path in setOf("/system/bin", "/system", "/system_ext", "/product", "/vendor", "/apex", "/data/local/tmp"),
                )
                Preset.STRICT -> r.copy(
                    allowRead = r.path in setOf("/data/local/tmp", "/system/bin", "/system", "/proc", "/"),
                    allowWrite = r.path == "/data/local/tmp",
                    allowExec = r.path in setOf("/system/bin", "/system", "/system_ext", "/product", "/vendor", "/apex"),
                )
            }
        }
        saveRules(context, updated)
    }

    /** Longest-prefix rule matching [targetPath]. */
    fun matchRule(rules: List<PathRule>, targetPath: String): PathRule? {
        val norm = normalizePath(targetPath)
        var best: PathRule? = null
        for (rule in rules) {
            val matches =
                if (rule.path == "/") true
                else norm == rule.path || norm.startsWith(rule.path + "/")
            if (matches && (best == null || rule.path.length > best.path.length)) {
                best = rule
            }
        }
        return best
    }

    fun isReadAllowedForAutocomplete(context: Context, path: String): Boolean {
        if (!isEnforceEnabled(context)) return true
        val rule = matchRule(getRules(context), path) ?: return true
        return rule.allowRead
    }

    /**
     * Checks a command line against active Gterminal Read/Write/Execute path restrictions.
     * Returns a [BlockResult] if any segment violates a disabled permission, or null if allowed.
     */
    fun checkCommand(context: Context, rawLine: String): BlockResult? {
        if (!isEnforceEnabled(context)) return null
        val rules = getRules(context)
        val segments = rawLine.split(Regex("\\s*(?:&&|\\|\\||;|\\|)\\s*"))
        for (seg in segments) {
            val trimmed = seg.trim()
            if (trimmed.isEmpty()) continue
            val tokens = tokenize(trimmed)
            if (tokens.isEmpty()) continue

            // Check shell output redirections (> /path, >> /path) -> WRITE
            for (i in tokens.indices) {
                val tok = tokens[i]
                if ((tok == ">" || tok == ">>" || tok == "1>" || tok == "2>") && i + 1 < tokens.size) {
                    val target = tokens[i + 1]
                    if (target.startsWith("/")) {
                        checkOp(rules, target, Op.WRITE)?.let { return it }
                    }
                } else if (tok.startsWith(">/") || tok.startsWith(">>/")) {
                    val target = tok.trimStart('>')
                    checkOp(rules, target, Op.WRITE)?.let { return it }
                }
            }

            val cmd = tokens.first()
            val args = tokens.drop(1)

            // Direct binary execution by absolute path (e.g. /sdcard/foo or /data/local/tmp/run)
            if (cmd.startsWith("/")) {
                checkOp(rules, cmd, Op.EXECUTE)?.let { return it }
            }

            // Script interpreter execution (sh /path/script.sh)
            if (cmd in EXEC_COMMANDS) {
                val scriptArg = args.firstOrNull { !it.startsWith("-") && it.startsWith("/") }
                if (scriptArg != null) {
                    checkOp(rules, scriptArg, Op.EXECUTE)?.let { return it }
                }
            }

            val pathArgs = args.filter { it.startsWith("/") }
            if (pathArgs.isEmpty()) continue

            when {
                cmd == "cp" || cmd == "mv" -> {
                    // Last path argument is destination (WRITE); earlier ones are sources (READ/WRITE)
                    val dest = pathArgs.last()
                    checkOp(rules, dest, Op.WRITE)?.let { return it }
                    for (src in pathArgs.dropLast(1)) {
                        checkOp(rules, src, if (cmd == "mv") Op.WRITE else Op.READ)?.let { return it }
                    }
                }
                cmd == "dd" -> {
                    for (arg in args) {
                        if (arg.startsWith("of=/")) {
                            checkOp(rules, arg.removePrefix("of="), Op.WRITE)?.let { return it }
                        } else if (arg.startsWith("if=/")) {
                            checkOp(rules, arg.removePrefix("if="), Op.READ)?.let { return it }
                        }
                    }
                }
                cmd == "sed" && args.any { it.startsWith("-i") } -> {
                    for (p in pathArgs) checkOp(rules, p, Op.WRITE)?.let { return it }
                }
                cmd == "tar" && args.any { it.contains('x') || it.contains('c') } -> {
                    for (p in pathArgs) checkOp(rules, p, Op.WRITE)?.let { return it }
                }
                cmd in WRITE_COMMANDS -> {
                    for (p in pathArgs) checkOp(rules, p, Op.WRITE)?.let { return it }
                }
                cmd in READ_COMMANDS -> {
                    for (p in pathArgs) checkOp(rules, p, Op.READ)?.let { return it }
                }
                else -> {
                    // Any other command passed an absolute path -> check at least READ
                    for (p in pathArgs) checkOp(rules, p, Op.READ)?.let { return it }
                }
            }
        }
        return null
    }

    private fun checkOp(rules: List<PathRule>, path: String, op: Op): BlockResult? {
        val rule = matchRule(rules, path) ?: return null
        val allowed =
            when (op) {
                Op.READ -> rule.allowRead
                Op.WRITE -> rule.allowWrite
                Op.EXECUTE -> rule.allowExec
            }
        return if (allowed) null else BlockResult(path, op, rule)
    }

    /**
     * Probes real OS/SELinux R/W/X permissions and mount options for all [paths] through `termd`
     * running as `uid=2000 (shell)`.
     */
    fun probeLivePermissions(paths: List<String>, onResult: (Map<String, LiveProbe>) -> Unit) {
        if (paths.isEmpty()) {
            onResult(emptyMap())
            return
        }
        val quoted = paths.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
        val script = buildString {
            append("for p in $quoted; do ")
            append("if [ -e \"\$p\" ]; then ")
            append("r=0; w=0; x=0; ")
            append("[ -r \"\$p\" ] && r=1; ")
            append("[ -w \"\$p\" ] && w=1; ")
            append("[ -x \"\$p\" ] && x=1; ")
            append("m=\$(stat -c '%a %U:%G' \"\$p\" 2>/dev/null || echo '?'); ")
            append("z=\$(ls -ldZ \"\$p\" 2>/dev/null | awk '{print \$5}' || echo '?'); ")
            append("mf=\$(awk -v t=\"\$p\" 'BEGIN{best=\"\";opts=\"\"} {if(t==\$2 || index(t,(\$2==\"/\"?\"/\":\$2\"/\"))==1){if(length(\$2)>length(best)){best=\$2;opts=\$4}}} END{print opts}' /proc/mounts 2>/dev/null); ")
            append("echo \"PROBE|\$p|1|\$r|\$w|\$x|\$m|\$z|\$mf\"; ")
            append("else echo \"PROBE|\$p|0|0|0|0|-|-|-\"; fi; ")
            append("done")
        }
        TermdClient.runOneShot(script) { output ->
            val map = LinkedHashMap<String, LiveProbe>()
            if (output != null) {
                for (line in output.lineSequence()) {
                    val clean = line.trim().removeSuffix("\r")
                    if (!clean.startsWith("PROBE|")) continue
                    val cols = clean.split('|')
                    if (cols.size < 9) continue
                    val p = normalizePath(cols[1])
                    val rawFlags = cols[8]
                    val conciseFlags =
                        rawFlags.split(',')
                            .filter { it == "ro" || it == "rw" || it == "noexec" || it == "nosuid" }
                            .joinToString(",")
                    map[p] = LiveProbe(
                        path = p,
                        exists = cols[2] == "1",
                        osRead = cols[3] == "1",
                        osWrite = cols[4] == "1",
                        osExec = cols[5] == "1",
                        modeAndOwner = cols[6],
                        selinuxContext = cols[7],
                        mountFlags = conciseFlags,
                    )
                }
            }
            onResult(map)
        }
    }

    private fun tokenize(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (ch in line) {
            when {
                quote != null -> if (ch == quote) quote = null else cur.append(ch)
                ch == '\'' || ch == '"' -> quote = ch
                ch.isWhitespace() -> if (cur.isNotEmpty()) { tokens += cur.toString(); cur.clear() }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) tokens += cur.toString()
        return tokens
    }

    fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed == "/" || trimmed.isEmpty()) return "/"
        return trimmed.trimEnd('/')
    }
}
