package com.graphium.terminal

import android.content.Context
import java.io.File

/**
 * Command catalog, PATH binary discovery, command history, and live auto-complete engine
 * for GraphiumOS Terminal.
 */
object CommandCatalog {

    enum class Category(val label: String, val subtitle: String) {
        SYSTEM("System", "Core Android & Linux system controls, packages, properties & processes"),
        EVENTS("Events", "Input injection, hardware events, broadcasts, status bar & service events"),
        DEBUG("Debug", "Logs, dumpsys, systrace/perfetto, memory, crash & Binder diagnostics"),
        TESTING("Testing", "Instrumentation, Monkey fuzzing, UI dumps, state simulation & benchmarks"),
        FILES("Files", "Files, directories, search, archives & text processing"),
        NETWORK("Network", "Interfaces, routing, sockets, connectivity & port probing"),
        PERMISSIONS("Permissions", "File R/W/X modes, AppOps, runtime permissions & SELinux labels"),
        SHELL("Shell", "Shell scripting, environment & general terminal utilities"),
    }

    data class CommandDoc(
        val name: String,
        val category: Category,
        val syntax: String,
        val description: String,
        val example: String,
        val subcommands: List<String> = emptyList(),
    )

    data class Suggestion(
        val label: String,
        val insertText: String,
        val description: String,
        val isHistory: Boolean = false,
        val isPath: Boolean = false,
    )

    private const val PREFS = "gterminal_history"
    private const val KEY_HISTORY = "commands"
    private const val MAX_HISTORY = 80

    private val PATH_DIRS = listOf(
        "/product/bin",
        "/apex/com.android.runtime/bin",
        "/apex/com.android.art/bin",
        "/system_ext/bin",
        "/system/bin",
        "/system/xbin",
        "/odm/bin",
        "/vendor/bin",
        "/vendor/xbin",
    )

    private val COMMON_PATHS = listOf(
        "/sdcard/",
        "/storage/emulated/0/",
        "/data/local/tmp/",
        "/data/",
        "/data/data/",
        "/data/app/",
        "/system/bin/",
        "/system_ext/",
        "/product/",
        "/vendor/",
        "/apex/",
        "/proc/",
        "/sys/",
        "/dev/",
        "/mnt/",
        "/cache/",
    )

    private val PATH_TAKING_COMMANDS = setOf(
        "cd", "ls", "cat", "head", "tail", "rm", "cp", "mv", "mkdir", "rmdir",
        "touch", "stat", "chmod", "chown", "find", "du", "df", "grep", "vi",
        "strings", "xxd", "sha256sum", "md5sum", "tar", "gzip", "realpath", "sh",
        "sqlite3",
    )

    @Volatile
    private var discoveredPathBins: List<String> = emptyList()
    @Volatile
    private var scanStarted = false

    val COMMANDS: List<CommandDoc> = listOf(
        // ==================== SYSTEM ====================
        CommandDoc("pm", Category.SYSTEM, "pm <subcommand> [args]",
            "Package Manager: list, inspect, install, uninstall, enable/disable apps and users.",
            "pm list packages -3",
            listOf("list packages", "list packages -3", "list packages -s", "list users",
                "path", "dump", "clear", "grant", "revoke", "disable-user", "enable", "install", "uninstall")),
        CommandDoc("am", Category.SYSTEM, "am <subcommand> [args]",
            "Activity Manager: launch activities, force-stop apps, switch users, inspect processes.",
            "am get-current-user",
            listOf("start -n", "force-stop", "broadcast -a", "get-current-user", "switch-user",
                "kill-all", "monitor", "meminfo", "instrument")),
        CommandDoc("cmd", Category.SYSTEM, "cmd <service> [args]",
            "Invoke shell commands directly on Android Binder system services.",
            "cmd -l",
            listOf("-l", "package", "activity", "battery", "power", "wifi", "connectivity",
                "notification", "statusbar", "media_session", "bluetooth_manager", "usb",
                "user", "lock_settings", "deviceidle", "jobscheduler", "appops", "overlay")),
        CommandDoc("settings", Category.SYSTEM, "settings <get|put|list|delete> <system|secure|global> [key]",
            "Read or modify Android system, secure, and global settings tables.",
            "settings list global | grep graphium",
            listOf("list global", "list secure", "list system", "get global", "get secure",
                "get system", "put global", "put secure", "put system", "delete")),
        CommandDoc("getprop", Category.SYSTEM, "getprop [property]",
            "Read Android system properties (build, device, security, persist.*, debug.*).",
            "getprop ro.product.device",
            listOf("ro.product.device", "ro.build.version.release", "persist.security.usb_mode",
                "persist.graphium.termd.enabled")),
        CommandDoc("setprop", Category.SYSTEM, "setprop <key> <value>",
            "Set a writable Android runtime or debug system property.",
            "setprop debug.layout false",
            listOf("debug.layout true", "debug.layout false", "debug.hwui.profile visual_bars")),
        CommandDoc("service", Category.SYSTEM, "service list | check <name>",
            "List or check registered Binder system services.",
            "service list", listOf("list", "check")),
        CommandDoc("wm", Category.SYSTEM, "wm <size|density|user-rotation|fold-area>",
            "Window Manager: inspect or override display resolution, DPI density, and rotation.",
            "wm size", listOf("size", "density", "size reset", "density reset", "user-rotation")),
        CommandDoc("sm", Category.SYSTEM, "sm <list-disks|list-volumes|has-adoptable>",
            "Storage Manager: list physical disks, mounted storage volumes, and volume IDs.",
            "sm list-volumes all", listOf("list-volumes all", "list-disks", "has-adoptable")),
        CommandDoc("content", Category.SYSTEM, "content <query|insert|update|delete> --uri <uri>",
            "Query or modify Android ContentProviders directly.",
            "content query --uri content://settings/global", listOf("query --uri")),
        CommandDoc("ps", Category.SYSTEM, "ps [-A|-ef|-AT]",
            "List running processes with PID, UID, CPU, and command name.",
            "ps -A | grep systemui", listOf("-A", "-ef", "-AT")),
        CommandDoc("top", Category.SYSTEM, "top [-n 1] [-m 15] [-H]",
            "Monitor live CPU and memory usage by process or thread (-H).",
            "top -n 1 -m 15", listOf("-n 1 -m 15", "-H")),
        CommandDoc("kill", Category.SYSTEM, "kill [-9|-15] <pid>",
            "Send a signal to terminate or interrupt a process owned by shell.",
            "kill -9 1234", listOf("-9", "-15")),
        CommandDoc("pkill", Category.SYSTEM, "pkill [-f] <pattern>",
            "Kill matching shell-owned processes by name or command line.",
            "pkill -f myscript", listOf("-f")),
        CommandDoc("free", Category.SYSTEM, "free [-h|-m]",
            "Display total, used, cached, and available RAM and swap.",
            "free -h", listOf("-h", "-m")),
        CommandDoc("uptime", Category.SYSTEM, "uptime",
            "Show system uptime and 1/5/15-minute CPU load averages.", "uptime"),
        CommandDoc("uname", Category.SYSTEM, "uname [-a|-r|-m]",
            "Print Linux kernel version, build info, and CPU architecture.",
            "uname -a", listOf("-a", "-r", "-m")),
        CommandDoc("df", Category.SYSTEM, "df [-h]",
            "Show available and used space on all mounted partitions and volumes.",
            "df -h", listOf("-h")),
        CommandDoc("mount", Category.SYSTEM, "mount",
            "List all mounted filesystems with their mount flags (ro/rw, noexec, nosuid).",
            "mount | grep -E 'data|sdcard|system'"),
        CommandDoc("id", Category.SYSTEM, "id",
            "Show current UID, GID, groups, and SELinux security context.", "id"),
        CommandDoc("whoami", Category.SYSTEM, "whoami",
            "Print the effective username (shell).", "whoami"),
        CommandDoc("env", Category.SYSTEM, "env",
            "Print all active environment variables (PATH, HOME, TERM).", "env"),
        CommandDoc("date", Category.SYSTEM, "date",
            "Show current system date, time, and timezone.", "date"),
        CommandDoc("which", Category.SYSTEM, "which <cmd>",
            "Locate the full executable path of a command in PATH.",
            "which toybox"),
        CommandDoc("toybox", Category.SYSTEM, "toybox [--help | <applet>]",
            "List or invoke all built-in Toybox command-line utilities.",
            "toybox", listOf("--help")),

        // ==================== EVENTS & INPUT ====================
        CommandDoc("getevent", Category.EVENTS, "getevent [-lt] [-p] [device]",
            "Stream live raw Linux kernel input events (touchscreen, hardware keys, sensors).",
            "getevent -lt", listOf("-lt", "-p", "-S", "-c 20 -lt")),
        CommandDoc("sendevent", Category.EVENTS, "sendevent <device> <type> <code> <value>",
            "Inject raw low-level kernel input events to /dev/input/event*.",
            "sendevent /dev/input/event0 1 116 1"),
        CommandDoc("input", Category.EVENTS, "input <tap|swipe|text|keyevent|roll> ...",
            "Inject touch taps, swipes, text typing, or Android keyevents.",
            "input keyevent KEYCODE_HOME",
            listOf("tap", "swipe", "text", "keyevent KEYCODE_HOME", "keyevent KEYCODE_BACK",
                "keyevent KEYCODE_POWER", "keyevent KEYCODE_VOLUME_UP", "keyevent KEYCODE_VOLUME_DOWN")),
        CommandDoc("am broadcast", Category.EVENTS, "am broadcast -a <action> [--es k v]",
            "Dispatch a broadcast Intent event to test BroadcastReceivers and system listeners.",
            "am broadcast -a android.intent.action.MEDIA_MOUNTED",
            listOf("-a", "--es", "--ez", "--ei", "-p")),
        CommandDoc("am monitor", Category.EVENTS, "am monitor",
            "Live monitor for Activity Manager lifecycle events (activity starts, crashes, ANRs).",
            "am monitor"),
        CommandDoc("cmd statusbar", Category.EVENTS, "cmd statusbar <expand-notifications|expand-settings|collapse|click-tile>",
            "Trigger status bar, notification shade, Quick Settings panel, and QS tile events.",
            "cmd statusbar expand-notifications",
            listOf("expand-notifications", "expand-settings", "collapse", "click-tile", "get-status-icons")),
        CommandDoc("cmd notification", Category.EVENTS, "cmd notification <post|list|set_dnd|snooze>",
            "Post test notifications, inspect active notification events, or toggle Do Not Disturb.",
            "cmd notification post -t 'Test' test_tag 'Hello from Gterminal'",
            listOf("post -t", "list", "set_dnd on", "set_dnd off", "allow_dnd")),
        CommandDoc("cmd media_session", Category.EVENTS, "cmd media_session <dispatch|volume|list-sessions>",
            "Dispatch media playback events (play/pause/next/prev), adjust volume, or list sessions.",
            "cmd media_session dispatch play-pause",
            listOf("dispatch play-pause", "dispatch next", "dispatch previous", "volume --show", "list-sessions")),
        CommandDoc("cmd wifi", Category.EVENTS, "cmd wifi <status|set-wifi-enabled|start-scan|start-softap>",
            "Trigger Wi-Fi scan/toggle events, inspect connection status, or control hotspot (SoftAP).",
            "cmd wifi status",
            listOf("status", "set-wifi-enabled enabled", "set-wifi-enabled disabled",
                "start-scan", "list-scan-results", "start-softap", "stop-softap")),
        CommandDoc("cmd bluetooth_manager", Category.EVENTS, "cmd bluetooth_manager <enable|disable|wait-for-state>",
            "Enable or disable Bluetooth and wait for adapter state transition events.",
            "cmd bluetooth_manager enable",
            listOf("enable", "disable", "wait-for-state:STATE_ON", "wait-for-state:STATE_OFF")),
        CommandDoc("cmd usb", Category.EVENTS, "cmd usb <get-functions|set-functions|reset>",
            "Inspect or change active USB gadget functions and port connection events.",
            "cmd usb get-functions",
            listOf("get-functions", "set-functions mtp", "set-functions ptp", "reset")),
        CommandDoc("cmd power", Category.EVENTS, "cmd power <set-mode|stay-awake|set-adaptive-power-saver-enabled>",
            "Trigger power manager events such as Battery Saver mode (1=on, 0=off).",
            "cmd power set-mode 1",
            listOf("set-mode 1", "set-mode 0", "set-fixed-performance-mode-enabled true")),
        CommandDoc("cmd audio", Category.EVENTS, "cmd audio <get-devices|set-encoded-surround-mode>",
            "Inspect audio routing devices and audio framework state.",
            "cmd audio get-devices", listOf("get-devices")),
        CommandDoc("cmd telecom", Category.EVENTS, "cmd telecom <get-default-dialer|get-call-state>",
            "Inspect telecom call state events and default dialer/phone accounts.",
            "cmd telecom get-default-dialer", listOf("get-default-dialer", "get-sim-config")),

        // ==================== DEBUG & DIAGNOSTICS ====================
        CommandDoc("logcat", Category.DEBUG, "logcat [-b buf] [-d] [-c] [-t N] [tag:priority]",
            "Read or clear Android logs across main, system, events, crash, and radio buffers.",
            "logcat -d -t 100 *:E",
            listOf("-d", "-c", "-t 100", "-b events -d -t 80", "-b crash -d", "*:E", "*:W")),
        CommandDoc("dumpsys", Category.DEBUG, "dumpsys [-l | <service> [args]]",
            "Dump live internal diagnostics from any Android system service.",
            "dumpsys battery",
            listOf("-l", "battery", "window", "activity", "meminfo", "power", "wifi",
                "bluetooth_manager", "package", "user", "notification", "usb", "SurfaceFlinger",
                "gfxinfo", "batterystats", "lock_settings")),
        CommandDoc("dumpsys gfxinfo", Category.DEBUG, "dumpsys gfxinfo <package> [framestats]",
            "Profile UI rendering frames, janky frame counts, and GPU pipeline latency.",
            "dumpsys gfxinfo com.android.systemui",
            listOf("com.android.systemui", "com.android.launcher3", "framestats")),
        CommandDoc("dumpsys batterystats", Category.DEBUG, "dumpsys batterystats [--charged|--reset|<pkg>]",
            "Inspect detailed battery drain, wakelocks, wakeups, and power history.",
            "dumpsys batterystats --charged",
            listOf("--charged", "--reset", "--checkin")),
        CommandDoc("dmesg", Category.DEBUG, "dmesg [-T] | tail -n 50",
            "Read Linux kernel ring buffer messages (drivers, USB, thermal, SELinux AVC denials).",
            "dmesg | tail -n 40", listOf("-T", "-l err,warn")),
        CommandDoc("bugreportz", Category.DEBUG, "bugreportz [-p]",
            "Generate a full zipped Android bugreport for deep system debugging.",
            "bugreportz -p", listOf("-p", "-s")),
        CommandDoc("atrace", Category.DEBUG, "atrace [-t sec] <categories...>",
            "Capture kernel & Android framework trace events (gfx, view, wm, am, sched).",
            "atrace -t 3 gfx view wm am > /data/local/tmp/trace.out",
            listOf("--list_categories", "-t 3 gfx view wm am", "-t 3 sched freq idle")),
        CommandDoc("perfetto", Category.DEBUG, "perfetto -o <out.pftrace> -t <dur> <categories>",
            "Record system-wide performance, CPU scheduling, and UI frame traces.",
            "perfetto -o /data/local/tmp/trace.pftrace -t 5s sched freq idle am wm gfx view",
            listOf("--query")),
        CommandDoc("lsof", Category.DEBUG, "lsof [-p pid]",
            "List open files, sockets, pipes, and Binder FDs held by processes.",
            "lsof | head -n 40", listOf("-p")),
        CommandDoc("vmstat", Category.DEBUG, "vmstat [interval] [count]",
            "Report real-time virtual memory paging, context switches, interrupts, and CPU wait.",
            "vmstat 1 5", listOf("1 5", "1")),
        CommandDoc("showmap", Category.DEBUG, "showmap <pid>",
            "Display per-mapping memory breakdown (PSS, RSS, Private Dirty) for a process.",
            "showmap 1"),
        CommandDoc("am meminfo", Category.DEBUG, "am meminfo <pid|package>",
            "Inspect Java heap, Native heap, Graphics, and PSS memory usage of an app.",
            "am meminfo com.android.systemui", listOf("com.android.systemui", "-d")),
        CommandDoc("am dumpheap", Category.DEBUG, "am dumpheap [-n] <process> <file>",
            "Dump managed Java (.hprof) or native (-n) heap memory of a debuggable process.",
            "am dumpheap com.example.app /data/local/tmp/heap.hprof", listOf("-n")),
        CommandDoc("am profile", Category.DEBUG, "am profile <start|stop> <process> [file]",
            "Start or stop ART method-level CPU profiling for an app process.",
            "am profile start com.example.app /data/local/tmp/app.trace",
            listOf("start", "stop")),
        CommandDoc("cmd activity", Category.DEBUG, "cmd activity <get-config|logging|lru|broadcasts>",
            "Inspect ActivityManager process LRU list, configuration, and broadcast queues.",
            "cmd activity get-config",
            listOf("get-config", "lru", "logging enable-text")),
        CommandDoc("cmd window", Category.DEBUG, "cmd window <tracing|logging|dump-visible-window-views>",
            "Debug WindowManager shell transitions, ProtoLog tracing, and visible window trees.",
            "cmd window tracing status",
            listOf("tracing start", "tracing stop", "tracing status", "logging enable-text")),
        CommandDoc("sqlite3", Category.DEBUG, "sqlite3 <db_file> '<sql>'",
            "Query or inspect SQLite database files when readable.",
            "sqlite3 /data/local/tmp/test.db '.tables'"),
        CommandDoc("xxd", Category.DEBUG, "xxd [-l bytes] <file>",
            "Inspect binary files as a formatted hex + ASCII dump.",
            "xxd -l 64 /system/bin/sh", listOf("-l 64", "-p")),
        CommandDoc("strings", Category.DEBUG, "strings <binary>",
            "Extract printable ASCII strings from binaries, APKs, or shared libraries.",
            "strings /data/local/tmp/file"),

        // ==================== TESTING & AUTOMATION ====================
        CommandDoc("am instrument", Category.TESTING, "am instrument -w [-e class <cls>] <pkg>/<runner>",
            "Run Android JUnit / Instrumentation automated test suites from the shell.",
            "am instrument -w com.example.test/androidx.test.runner.AndroidJUnitRunner",
            listOf("-w", "-w -e class", "-r -w")),
        CommandDoc("monkey", Category.TESTING, "monkey -p <pkg> [--throttle ms] <count>",
            "Fuzz and stress-test an app with pseudo-random UI touches, gestures, and system events.",
            "monkey -p com.graphium.terminal --throttle 100 -v 200",
            listOf("-p", "--throttle 100 -v 200", "--pct-touch 50")),
        CommandDoc("uiautomator", Category.TESTING, "uiautomator dump [file.xml]",
            "Dump the current screen's live UI accessibility view hierarchy to XML for test inspection.",
            "uiautomator dump /data/local/tmp/ui.xml",
            listOf("dump /data/local/tmp/ui.xml", "events")),
        CommandDoc("cmd battery", Category.TESTING, "cmd battery <set level|set status|unplug|reset>",
            "Simulate battery percentage, AC/USB charging, or unplugged states for testing.",
            "cmd battery set level 15",
            listOf("set level 15", "set level 80", "set ac 1", "set usb 1", "unplug", "reset")),
        CommandDoc("cmd deviceidle", Category.TESTING, "cmd deviceidle <force-idle|unforce|step|whitelist>",
            "Force Doze / App Standby idle states to test background jobs, alarms, and notifications.",
            "cmd deviceidle force-idle",
            listOf("force-idle", "unforce", "step", "get deep", "whitelist")),
        CommandDoc("cmd jobscheduler", Category.TESTING, "cmd jobscheduler <run|get-job-state|timeout>",
            "Force-execute or inspect Android JobScheduler background jobs during testing.",
            "cmd jobscheduler get-job-state",
            listOf("run -f", "get-job-state", "timeout")),
        CommandDoc("cmd overlay", Category.TESTING, "cmd overlay <list|enable|disable|lookup>",
            "List, enable, or disable Runtime Resource Overlays (RRO) for theme/UI testing.",
            "cmd overlay list",
            listOf("list", "enable", "disable")),
        CommandDoc("cmd lock_settings", Category.TESTING, "cmd lock_settings <get-disabled|verify>",
            "Inspect or test lockscreen credential and user verification state.",
            "cmd lock_settings get-disabled",
            listOf("get-disabled", "verify --user 0")),
        CommandDoc("cmd user", Category.TESTING, "cmd user <list|report-system-user-package-whitelist-problems>",
            "List and test multi-user profiles, work profiles, and System Clone user states.",
            "cmd user list --all", listOf("list --all", "is-system-user-split")),
        CommandDoc("cmd shortcut", Category.TESTING, "cmd shortcut <reset-throttling|clear-default-launcher>",
            "Reset launcher shortcut rate limits and test dynamic/pinned shortcuts.",
            "cmd shortcut reset-throttling", listOf("reset-throttling")),
        CommandDoc("screencap", Category.TESTING, "screencap -p <file.png>",
            "Capture a lossless PNG screenshot for visual bug reports and UI tests.",
            "screencap -p /data/local/tmp/screen.png", listOf("-p")),
        CommandDoc("screenrecord", Category.TESTING, "screenrecord [--time-limit sec] <file.mp4>",
            "Record an MP4 screen video to verify animations, transitions, and repro steps.",
            "screenrecord --time-limit 30 /data/local/tmp/demo.mp4",
            listOf("--time-limit 15", "--time-limit 30", "--bugreport")),
        CommandDoc("time", Category.TESTING, "time <command>",
            "Measure real, user, and kernel execution time of a command or script.",
            "time pm list packages"),
        CommandDoc("watch", Category.TESTING, "watch [-n sec] <cmd>",
            "Continuously re-run a diagnostic or test command at a fixed interval.",
            "watch -n 2 dumpsys battery", listOf("-n 1", "-n 2")),
        CommandDoc("dd", Category.TESTING, "dd if=<src> of=<dst> bs=<size> count=<n>",
            "Generate test payloads or benchmark sequential storage I/O speed.",
            "dd if=/dev/zero of=/data/local/tmp/test.bin bs=1M count=10",
            listOf("if=/dev/zero of=/data/local/tmp/test.bin bs=1M count=10")),
        CommandDoc("seq", Category.TESTING, "seq <start> [step] <end>",
            "Generate sequences of numbers for shell test loops.",
            "seq 1 10"),

        // ==================== FILES & DIRECTORIES ====================
        CommandDoc("ls", Category.FILES, "ls [-laZh] [path]",
            "List directory contents with permissions, sizes, and SELinux contexts.",
            "ls -la /data/local/tmp",
            listOf("-la", "-lh", "-ldZ", "-lt", "-R")),
        CommandDoc("cd", Category.FILES, "cd [dir]",
            "Change the current working directory (defaults to \$HOME = /data/local/tmp).",
            "cd /data/local/tmp",
            listOf("/data/local/tmp", "/sdcard", "/system/bin", "..", "-")),
        CommandDoc("pwd", Category.FILES, "pwd",
            "Print the full path of the current working directory.", "pwd"),
        CommandDoc("cat", Category.FILES, "cat <file...>",
            "Display or concatenate file contents to standard output.",
            "cat /proc/version"),
        CommandDoc("head", Category.FILES, "head [-n N] <file>",
            "Show the first N lines of a file (default 10).",
            "head -n 20 /proc/meminfo", listOf("-n 20", "-n 50")),
        CommandDoc("tail", Category.FILES, "tail [-n N] [-f] <file>",
            "Show the last N lines of a file or follow live updates (-f).",
            "tail -n 30 /proc/kmsg", listOf("-n 30", "-f")),
        CommandDoc("mkdir", Category.FILES, "mkdir [-p] <dir>",
            "Create one or more directories (-p creates parent folders).",
            "mkdir -p /data/local/tmp/work", listOf("-p")),
        CommandDoc("rm", Category.FILES, "rm [-rf] <path>",
            "Remove files or directories (-r recursive, -f force).",
            "rm -rf /data/local/tmp/test", listOf("-f", "-rf")),
        CommandDoc("cp", Category.FILES, "cp [-r] <src> <dst>",
            "Copy files or directories.",
            "cp -r /sdcard/Download/test /data/local/tmp/", listOf("-r", "-a")),
        CommandDoc("mv", Category.FILES, "mv <src> <dst>",
            "Move or rename files and directories.",
            "mv old.txt new.txt"),
        CommandDoc("touch", Category.FILES, "touch <file>",
            "Create an empty file or update its modification timestamp.",
            "touch /data/local/tmp/note.txt"),
        CommandDoc("find", Category.FILES, "find <path> [-name pattern] [-type f|d]",
            "Search for files and directories matching criteria.",
            "find /sdcard -name '*.apk'", listOf("-name", "-type f", "-type d", "-maxdepth 2")),
        CommandDoc("grep", Category.FILES, "grep [-inEr] <pattern> [file]",
            "Search text or command output for matching lines.",
            "getprop | grep -i graphium", listOf("-i", "-rn", "-E", "-v")),
        CommandDoc("stat", Category.FILES, "stat [-c fmt] <path>",
            "Display detailed file metadata: permissions, UID/GID, size, timestamps.",
            "stat /data/local/tmp", listOf("-c '%a %U:%G %n'")),
        CommandDoc("du", Category.FILES, "du [-sh] <path>",
            "Estimate disk space usage of directories and files.",
            "du -sh /sdcard/*", listOf("-sh", "-h -d 1")),
        CommandDoc("tar", Category.FILES, "tar [-czvf|-xzvf] <archive> [files]",
            "Create or extract tar / tar.gz archives.",
            "tar -czvf backup.tar.gz /data/local/tmp/work", listOf("-czvf", "-xzvf", "-tvf")),
        CommandDoc("wc", Category.FILES, "wc [-lwc] [file]",
            "Count lines (-l), words (-w), or bytes (-c).",
            "pm list packages | wc -l", listOf("-l", "-w", "-c")),
        CommandDoc("sort", Category.FILES, "sort [-rnuk] [file]",
            "Sort lines of text alphabetically or numerically.",
            "pm list packages | sort", listOf("-r", "-n", "-u")),
        CommandDoc("uniq", Category.FILES, "uniq [-c] [file]",
            "Filter adjacent duplicate lines (-c counts occurrences).",
            "sort list.txt | uniq -c", listOf("-c", "-d")),
        CommandDoc("sed", Category.FILES, "sed [-i] 's/old/new/g' [file]",
            "Stream editor for transforming text.",
            "echo hello | sed 's/hello/world/'", listOf("-n", "-i")),
        CommandDoc("awk", Category.FILES, "awk '{print \$1}' [file]",
            "Pattern scanning and field processing tool.",
            "df -h | awk '{print \$1, \$5}'"),
        CommandDoc("sha256sum", Category.FILES, "sha256sum <file>",
            "Compute SHA-256 cryptographic checksum of a file.",
            "sha256sum /sdcard/Download/file.zip"),
        CommandDoc("realpath", Category.FILES, "realpath <path>",
            "Resolve symlinks and print the canonical absolute path.",
            "realpath /sdcard"),
        CommandDoc("ln", Category.FILES, "ln -s <target> <link>",
            "Create a symbolic or hard link.",
            "ln -s /sdcard/Download /data/local/tmp/dl", listOf("-s", "-sf")),

        // ==================== NETWORK ====================
        CommandDoc("ip", Category.NETWORK, "ip <addr|route|link|neigh>",
            "Inspect network interfaces, IP addresses, and routing tables.",
            "ip addr", listOf("addr", "route", "link", "neigh", "-br addr")),
        CommandDoc("ping", Category.NETWORK, "ping [-c N] <host>",
            "Send ICMP echo requests to test IPv4 network reachability and latency.",
            "ping -c 4 1.1.1.1", listOf("-c 4")),
        CommandDoc("ping6", Category.NETWORK, "ping6 [-c N] <host>",
            "Send ICMPv6 echo requests to test IPv6 connectivity.",
            "ping6 -c 4 2606:4700:4700::1111", listOf("-c 4")),
        CommandDoc("ss", Category.NETWORK, "ss [-tulnp]",
            "Inspect active TCP/UDP sockets and listening ports.",
            "ss -tuln", listOf("-tuln", "-an")),
        CommandDoc("netstat", Category.NETWORK, "netstat [-tuln]",
            "Display network connections, routing table, and listening sockets.",
            "netstat -tuln", listOf("-tuln", "-rn")),
        CommandDoc("nc", Category.NETWORK, "nc [-z] <host> <port>",
            "Netcat: open raw TCP/UDP connections or probe open ports.",
            "nc -zv 127.0.0.1 8080", listOf("-zv")),
        CommandDoc("cmd connectivity", Category.NETWORK, "cmd connectivity <airplane-mode|dumpsys>",
            "Inspect Android ConnectivityService state or toggle airplane mode.",
            "cmd connectivity airplane-mode",
            listOf("airplane-mode", "airplane-mode enable", "airplane-mode disable")),
        CommandDoc("cmd netpolicy", Category.NETWORK, "cmd netpolicy <get|set> restrict-background",
            "Inspect or toggle Android Data Saver / background network restriction policy.",
            "cmd netpolicy get restrict-background",
            listOf("get restrict-background", "set restrict-background true", "set restrict-background false")),

        // ==================== PERMISSIONS & SELINUX ====================
        CommandDoc("chmod", Category.PERMISSIONS, "chmod <mode> <path>",
            "Change file read/write/execute mode bits (e.g. 755, 644, +x).",
            "chmod +x /data/local/tmp/script.sh", listOf("+x", "755", "644", "600", "-R")),
        CommandDoc("chown", Category.PERMISSIONS, "chown <user:group> <path>",
            "Change owner and group of a file or directory.",
            "chown shell:shell /data/local/tmp/file"),
        CommandDoc("ls -Z", Category.PERMISSIONS, "ls -ldZ <path>",
            "Inspect SELinux security labels on files and directories.",
            "ls -ldZ /data /sdcard /system"),
        CommandDoc("getenforce", Category.PERMISSIONS, "getenforce",
            "Print current SELinux enforcement mode (Enforcing / Permissive).", "getenforce"),
        CommandDoc("cmd appops", Category.PERMISSIONS, "cmd appops <get|set|query-op> <pkg> [op] [mode]",
            "Inspect or modify Android AppOps permissions (allow, ignore, deny, default).",
            "cmd appops get com.graphium.terminal",
            listOf("get", "set", "reset")),
        CommandDoc("pm grant", Category.PERMISSIONS, "pm <grant|revoke> <pkg> <permission>",
            "Grant or revoke runtime Android permissions for an installed package.",
            "pm grant com.example.app android.permission.POST_NOTIFICATIONS",
            listOf("grant", "revoke")),
        CommandDoc("run-as", Category.PERMISSIONS, "run-as <debuggable.pkg> <cmd>",
            "Run commands inside a debuggable app's private /data/data sandbox.",
            "run-as com.example.app ls"),

        // ==================== SHELL & UTILITIES ====================
        CommandDoc("sh", Category.SHELL, "sh <script.sh> | sh -c '<cmd>'",
            "Run a shell script or inline command string (-x prints execution trace).",
            "sh /data/local/tmp/run.sh", listOf("-c", "-x")),
        CommandDoc("echo", Category.SHELL, "echo <text>",
            "Print text or expand environment variables like \$HOME or \$PATH.",
            "echo \$PATH"),
        CommandDoc("clear", Category.SHELL, "clear",
            "Clear the terminal screen.", "clear"),
        CommandDoc("export", Category.SHELL, "export VAR=value",
            "Set an environment variable for child processes.",
            "export MYVAR=1"),
        CommandDoc("alias", Category.SHELL, "alias name='command'",
            "Create a shorthand alias for a command in this session.",
            "alias ll='ls -la'"),
        CommandDoc("sleep", Category.SHELL, "sleep <seconds>",
            "Pause execution for a given number of seconds.", "sleep 2"),
        CommandDoc("base64", Category.SHELL, "base64 [-d] [file]",
            "Encode or decode (-d) Base64 data.",
            "echo hi | base64", listOf("-d")),
        CommandDoc("exit", Category.SHELL, "exit [code]",
            "Close the current shell session.", "exit"),
    )

    private val docByName: Map<String, CommandDoc> = COMMANDS.associateBy { it.name }

    /** Scans PATH directories once in the background to discover all binaries on the device. */
    fun warmPathScan() {
        if (scanStarted) return
        scanStarted = true
        Thread({
            val found = sortedSetOf<String>()
            for (dirPath in PATH_DIRS) {
                val dir = File(dirPath)
                val names = try { dir.list() } catch (_: SecurityException) { null } ?: continue
                for (name in names) {
                    if (name.isNotEmpty() && !name.startsWith(".")) found += name
                }
            }
            discoveredPathBins = found.toList()
        }, "gterm-path-scan").start()
    }

    fun getPathBinaries(): List<String> {
        if (!scanStarted) warmPathScan()
        return discoveredPathBins
    }

    fun recordHistory(context: Context, command: String) {
        val trimmed = command.trim()
        if (trimmed.length < 2) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val list = getHistory(context).toMutableList()
        list.remove(trimmed)
        list.add(0, trimmed)
        while (list.size > MAX_HISTORY) list.removeAt(list.lastIndex)
        prefs.edit().putString(KEY_HISTORY, list.joinToString("\n")).apply()
    }

    fun getHistory(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, "") ?: ""
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    /**
     * Produces ranked live auto-complete suggestions for the current command line before the cursor.
     */
    fun suggest(context: Context, rawInput: String): List<Suggestion> {
        val trimmedStart = rawInput.trimStart()
        val results = mutableListOf<Suggestion>()
        val seen = HashSet<String>()

        fun add(s: Suggestion) {
            if (seen.add(s.label)) results += s
        }

        // Empty input: show recent history + quick starters across system, events, debug, testing
        if (trimmedStart.isEmpty()) {
            for (h in getHistory(context).take(5)) {
                add(Suggestion(h, h, "Recent command", isHistory = true))
            }
            for (quick in listOf(
                "ls -la",
                "dumpsys battery",
                "logcat -d -t 50",
                "getevent -lt",
                "cmd statusbar ",
                "pm list packages -3",
                "ip addr",
            )) {
                add(Suggestion(quick.trim(), quick, "Quick command"))
            }
            return results.take(10)
        }

        val endsWithSpace = rawInput.endsWith(' ')
        // Split after the last shell separator (|, &&, ||, ;) so piped commands auto-complete too!
        val segStart = maxOf(
            trimmedStart.lastIndexOf('|'),
            trimmedStart.lastIndexOf(';'),
            trimmedStart.lastIndexOf('&'),
        )
        val segment = (if (segStart >= 0) trimmedStart.substring(segStart + 1) else trimmedStart).trimStart()
        val parts = if (segment.isEmpty()) emptyList() else segment.split(Regex("\\s+"))

        // 1) Matching recent history entries for the full input prefix
        if (trimmedStart.length >= 2) {
            for (h in getHistory(context)) {
                if (h.startsWith(trimmedStart, ignoreCase = false) && h.length > trimmedStart.length) {
                    val suffix = h.substring(trimmedStart.length)
                    add(Suggestion(h, suffix, "From history", isHistory = true))
                    if (results.size >= 3) break
                }
            }
        }

        // 2) Completing the first token (command name)
        if (parts.isEmpty() || (parts.size == 1 && !endsWithSpace)) {
            val prefix = parts.firstOrNull().orEmpty()
            // Path execution (e.g. /data/local/tmp/...)
            if (prefix.startsWith("/") || prefix.startsWith("./")) {
                suggestPaths(context, prefix).forEach(::add)
                return results.take(12)
            }
            // Curated single-word commands matching prefix
            for (doc in COMMANDS) {
                if (doc.name.startsWith(prefix, ignoreCase = true) && !doc.name.contains(' ')) {
                    val suffix = if (doc.name.length > prefix.length) doc.name.substring(prefix.length) + " " else " "
                    add(Suggestion(doc.name, suffix, "[${doc.category.label}] ${doc.description}"))
                }
            }
            // Discovered device PATH binaries
            if (prefix.isNotEmpty()) {
                for (bin in discoveredPathBins) {
                    if (bin.startsWith(prefix, ignoreCase = true) && bin !in docByName) {
                        val suffix = if (bin.length > prefix.length) bin.substring(prefix.length) + " " else " "
                        add(Suggestion(bin, suffix, "Executable in PATH"))
                        if (results.size >= 12) break
                    }
                }
            }
            return results.take(12)
        }

        // 3) Completing arguments: compound curated commands (e.g. `cmd battery`, `am instrument`),
        //    subcommands, flags, or filesystem paths
        val cmdName = parts.first()
        val argPrefix = if (endsWithSpace) "" else parts.last()
        val argsSoFar = if (endsWithSpace) parts.drop(1).joinToString(" ") else parts.drop(1).dropLast(1).joinToString(" ")
        val fullArgQuery = if (argsSoFar.isEmpty()) argPrefix else "$argsSoFar $argPrefix".trim()
        val normalizedSegment = if (endsWithSpace) "$segment " else segment

        // Check compound CommandDoc entries (e.g. "cmd battery", "am broadcast", "dumpsys gfxinfo")
        if (parts.size >= 2) {
            val compoundKey = "${parts[0]} ${parts[1]}"
            val compoundDoc = docByName[compoundKey]
            if (compoundDoc != null && (parts.size > 2 || endsWithSpace)) {
                val compArgs = if (endsWithSpace) parts.drop(2).joinToString(" ") else parts.drop(2).dropLast(1).joinToString(" ")
                val compQuery = if (compArgs.isEmpty()) argPrefix else "$compArgs $argPrefix".trim()
                for (sub in compoundDoc.subcommands) {
                    if (compQuery.isEmpty()) {
                        add(Suggestion(sub, "$sub ", "[${compoundDoc.category.label}] ${compoundDoc.name} $sub"))
                    } else if (sub.startsWith(compQuery, ignoreCase = true) && sub.length > compQuery.length) {
                        add(Suggestion(sub, sub.substring(compQuery.length) + " ", "[${compoundDoc.category.label}] ${compoundDoc.name} $sub"))
                    }
                }
            }
        }
        // Match prefix of compound command names (e.g. "cmd b" -> "cmd battery", "am i" -> "am instrument")
        for (doc in COMMANDS) {
            if (doc.name.contains(' ') &&
                doc.name.startsWith(normalizedSegment.trimEnd(), ignoreCase = true) &&
                doc.name.length > normalizedSegment.trimEnd().length
            ) {
                val baseLen = normalizedSegment.length
                if (doc.name.length > baseLen) {
                    val suffix = doc.name.substring(baseLen) + " "
                    add(Suggestion(doc.name, suffix, "[${doc.category.label}] ${doc.description}"))
                }
            }
        }

        // Path completion when token looks like a path or command takes paths
        if (argPrefix.startsWith("/") || argPrefix.startsWith("./") ||
            (cmdName in PATH_TAKING_COMMANDS && argPrefix.isEmpty())
        ) {
            suggestPaths(context, argPrefix).forEach(::add)
        }

        // Subcommand & flag suggestions from curated single-word doc
        val doc = docByName[cmdName]
        if (doc != null) {
            for (sub in doc.subcommands) {
                if (fullArgQuery.isEmpty()) {
                    add(Suggestion(sub, "$sub ", "${doc.name} $sub"))
                } else if (sub.startsWith(fullArgQuery, ignoreCase = true) && sub.length > fullArgQuery.length) {
                    val suffix = sub.substring(fullArgQuery.length) + " "
                    add(Suggestion(sub, suffix, "${doc.name} $sub"))
                } else if (argPrefix.isNotEmpty() && sub.startsWith(argPrefix, ignoreCase = true) && sub.length > argPrefix.length) {
                    val suffix = sub.substring(argPrefix.length) + " "
                    add(Suggestion(sub, suffix, "${doc.name} $sub"))
                }
            }
        }

        return results.take(12)
    }

    private fun suggestPaths(context: Context, prefix: String): List<Suggestion> {
        val out = mutableListOf<Suggestion>()
        if (prefix.isEmpty()) {
            for (p in COMMON_PATHS) {
                if (RestrictionPolicy.isReadAllowedForAutocomplete(context, p)) {
                    out += Suggestion(p, p, "Directory", isPath = true)
                }
            }
            return out.take(8)
        }

        // Suggest matching common Android paths first
        for (p in COMMON_PATHS) {
            if (p.startsWith(prefix) && p.length > prefix.length &&
                RestrictionPolicy.isReadAllowedForAutocomplete(context, p)
            ) {
                out += Suggestion(p, p.substring(prefix.length), "Common path", isPath = true)
            }
        }

        // Live filesystem directory completion if readable & permitted by RestrictionPolicy
        val lastSlash = prefix.lastIndexOf('/')
        if (lastSlash >= 0) {
            val dirStr = if (lastSlash == 0) "/" else prefix.substring(0, lastSlash)
            val leafPrefix = prefix.substring(lastSlash + 1)
            if (RestrictionPolicy.isReadAllowedForAutocomplete(context, dirStr)) {
                val dir = File(dirStr)
                val children = try { dir.listFiles() } catch (_: SecurityException) { null }
                if (children != null) {
                    children
                        .filter { it.name.startsWith(leafPrefix) }
                        .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                        .take(8)
                        .forEach { child ->
                            val suffixName = child.name + if (child.isDirectory) "/" else " "
                            val completion = suffixName.substring(leafPrefix.length)
                            val display = if (child.isDirectory) "${child.name}/" else child.name
                            out += Suggestion(display, completion, if (child.isDirectory) "Directory" else "File", isPath = true)
                        }
                }
            }
        }
        return out.take(8)
    }
}
