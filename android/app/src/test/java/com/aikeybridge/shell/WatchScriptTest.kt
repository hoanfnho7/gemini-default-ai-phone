package com.aikeybridge.shell

import com.aikeybridge.data.ActionMode
import com.aikeybridge.model.ShellWatch
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchScriptTest {

    private val watch = ShellWatch("CopilotPanelWindow", "ACTION_BUTTON_TO_START_FUNCTIONS")
    private val log = "/storage/emulated/0/Android/data/com.aikeybridge/files/script-events.log"

    @Test
    fun scriptMatchesReadmeFlowAndLogsEachRedirect() {
        val script = WatchScript.content(watch, 231, log)

        assertTrue(script.contains("trap \"\" HUP INT TERM"))
        assertTrue(script.contains("logcat -b events -e 'CopilotPanelWindow|ACTION_BUTTON_TO_START_FUNCTIONS' -m 1"))
        // Trợ lý gốc tự đóng cũng sinh dòng có tên cửa sổ: không được coi là vừa gọi.
        assertTrue(script.indexOf("*\"Focus leaving\"*) continue ;;") in 0 until script.indexOf("*CopilotPanelWindow*)"))
        assertTrue(script.contains("*CopilotPanelWindow*)"))
        assertTrue(script.contains("mCurrentFocus=.*CopilotPanelWindow"))
        assertTrue(script.contains("sleep 0.5"))
        assertTrue(script.contains("*) kind=button ;;"))
        assertTrue(script.contains("grep -q 'mWakefulness=Awake'"))
        assertTrue(script.contains("input keyevent 224"))
        assertTrue(script.contains("input keyevent 231"))
        assertTrue(script.contains("LOG='$log'"))
        assertTrue(script.contains("echo \"\$(date +%s) \$kind\" >> \"\$LOG\""))
    }

    @Test
    fun buttonPathHasNoFixedDelayBeforeAssistant() {
        val script = WatchScript.content(watch, 231, log, dismissDelayMs = 700)
        val lines = script.lines().map { it.trim() }

        // Nút: không còn "sleep 0.5" chung trước khi gọi trợ lý như bản cũ.
        val esac = lines.indexOf("esac")
        assertEquals("if dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake'; then", lines[esac + 1])
        assertEquals("input keyevent 231", lines[esac + 2])
        // Khẩu lệnh dùng độ trễ của cấu hình.
        assertTrue(script.contains("sleep 0.7"))
    }

    @Test
    fun micTapOnlyWhenOverlayHasFocus() {
        val mic = com.aikeybridge.model.OverlayMic("FloatyActivity", 0.686f, 0.940f)
        val script = WatchScript.content(watch, 219, log, mic = mic)

        assertTrue(script.contains("set -- \$(wm size | tail -1 | sed 's/.*: //; s/x/ /')"))
        assertTrue(script.contains("MX=\$((\$SW * 686 / 1000)); MY=\$((\$SH * 940 / 1000))"))
        assertTrue(script.contains("MX=\$((\$SW - 113 * D / 160))"))
        assertTrue(script.contains("MY=\$((\$SH - 88 * D / 160))"))
        assertTrue(script.contains("MY=\$((\$SH - 64 * D / 160))"))
        assertTrue(script.contains("calibrate_mic()"))
        // Chạm khi lớp phủ chưa hiện là chạm vào app bên dưới (có thể là app ngân hàng); chạm lúc nó còn trượt lên
        // là trúng ô nhập chữ. Mọi lệnh có timeout để script không kẹt rồi bỏ lỡ lần gọi sau.
        val focused = "timeout 2 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*FloatyActivity'"
        assertTrue(script.contains(BuiltInWirelessAdb.ACTION_LAUNCH_GEMINI))
        assertTrue(script.contains("if [ \"\$_used_assist_bc\" = \"1\" ]; then"))
        assertTrue(script.contains("    if $focused; then\n"))
        assertTrue(script.contains("      _kb=0; _kc=0\n      while [ \$_kc -lt 10 ]; do"))
        assertTrue(script.contains("      $focused && timeout 2 input tap \$MX \$MY"))
        assertTrue(script.contains("dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true'"))
        // Dọn đa nhiệm giết dịch vụ trợ lý của Google: chưa thấy lớp phủ thì hạ cờ broadcast và gửi lại phím một lần.
        assertTrue(script.contains("[ \$i -eq 7 ] && { _used_assist_bc=0; timeout 2 input keyevent 219; }"))
        // Không khai báo gói trợ lý thì không dừng app nào.
        assertFalse(script.contains("am force-stop"))

        // App Google kẹt ("Invocation source … is not enabled"): gửi lại vẫn không lên thì khởi động lại nó.
        val owned = WatchScript.content(watch, 219, log, mic = mic.copy(owner = "com.google.android.googlequicksearchbox"))
        assertTrue(
            owned.contains(
                "[ \$i -eq 14 ] && { _used_assist_bc=0; timeout 3 am force-stop com.google.android.googlequicksearchbox && sleep 1 && timeout 2 input keyevent 219; }",
            ),
        )
        assertTrue(script.indexOf("input tap") > script.indexOf(BuiltInWirelessAdb.ACTION_LAUNCH_GEMINI))
        assertFalse(WatchScript.content(watch, 219, log).contains("input tap"))
    }

    @Test
    fun secondsFormatting() {
        assertEquals("0.5", WatchScript.seconds(500))
        assertEquals("1.2", WatchScript.seconds(1150))
        assertEquals("0.0", WatchScript.seconds(-20))
    }

    @Test
    fun installCommandRoundTripsThroughBase64() {
        val script = WatchScript.content(watch, 231, log)
        val command = WatchScript.installCommand(script)
        val encoded = command.removePrefix("echo ").substringBefore(" | base64 -d")

        assertEquals(script, String(Base64.getDecoder().decode(encoded), Charsets.UTF_8))
        assertTrue(command.endsWith("> ${WatchScript.PATH} && chmod 755 ${WatchScript.PATH}"))
    }

    @Test
    fun stopPatternHitsScriptsButNotItsOwnCommandLine() {
        val pattern = Regex(WatchScript.STOP_PATTERN)
        val stop = WatchScript.stopCommand()

        assertTrue(pattern.containsMatchIn(" 2031 sh /data/local/tmp/akb-gemini.sh"))
        assertTrue(pattern.containsMatchIn("29961 sh /data/local/tmp/gemini.sh"))
        assertTrue(pattern.containsMatchIn(" 1322 logcat -b events -e CopilotPanelWindow|ACTION_BUTTON_TO_START_FUNCTIONS -m 1"))
        assertTrue(pattern.containsMatchIn(" 1450 logcat -b events -e com.miui.voiceassist -m 1"))
        // Dòng ps của chính "sh -c <stop>" và của grep không được khớp, nếu không lệnh sẽ tự giết mình.
        assertFalse(pattern.containsMatchIn("sh -c $stop"))
        assertFalse(pattern.containsMatchIn("grep -E ${WatchScript.STOP_PATTERN}"))
        assertFalse(stop.contains("pkill"))
    }

    @Test
    fun startCommandOnlyStarts() {
        val start = WatchScript.startCommand()
        assertFalse(start.contains("kill"))
        assertTrue(start.startsWith("setsid sh ${WatchScript.PATH}"))
    }

    @Test
    fun scriptLeavesAdbdProcessGroupBeforeSpawningChildren() {
        val lines = WatchScript.content(watch, 231, log).lines().map { it.trim() }
        val escape = lines.indexOf(
            "for cg in /sys/fs/cgroup /acct /dev/cg2_bpf; do echo \$\$ 2>/dev/null > \"\$cg/cgroup.procs\"; done",
        )

        assertTrue(escape > 0)
        assertTrue(escape < lines.indexOf("while true; do"))
    }

    @Test
    fun scriptRecordsStateAndHeartbeatNextToEventLog() {
        val script = WatchScript.content(watch, 231, log)

        assertTrue(script.contains("DIR=\"\${LOG%/*}\""))
        assertFalse(script.contains("settings put global adb_wifi_enabled 1"))
        assertFalse(script.contains("com.aikeybridge.action.ANCHOR_ADB_WIFI"))
        assertTrue(script.contains("[ -f \"\$DIR/script-enabled\" ] && echo 1 > \"\$DIR/script-enabled\" 2>/dev/null"))
        assertTrue(script.contains("cat /proc/\$\$/cgroup; } > \"\$DIR/script-state.log\""))
        assertTrue(script.contains("( while true; do [ -f \"\$DIR/script-alive\" ] && date '+%F %T' > \"\$DIR/script-alive\" 2>/dev/null; sleep 30; done ) </dev/null >/dev/null 2>&1 &"))
    }

    @Test
    fun detectsProcessGroupOfAdbd() {
        assertEquals(listOf("0::/uid_0/pid_1834"), WatchScript.processGroups("0::/uid_0/pid_1834\n"))
        assertEquals(
            listOf("1:cpuacct:/uid_2000/pid_771"),
            WatchScript.processGroups("1:cpuacct:/uid_2000/pid_771\n0::/\n"),
        )
        assertTrue(WatchScript.processGroups("0::/\n").isEmpty())
        assertTrue(WatchScript.processGroups("0::/system\n").isEmpty())
    }

    @Test
    fun parsesEventLines() {
        assertEquals(1_793_120_047_000L to "voice", WatchScript.parseEvent("1793120047 voice"))
        assertEquals(1_793_120_050_000L to "button", WatchScript.parseEvent(" 1793120050 button \n"))
        assertNull(WatchScript.parseEvent("garbage"))
    }

    @Test
    fun multiPatternPanelFormatsValidShellCaseBranches() {
        val multi = ShellWatch("com.heytap.speechassist|com.coloros.speechassist", null)
        val script = WatchScript.content(multi, 231, log)

        assertTrue(script.contains("*com.heytap.speechassist*|*com.coloros.speechassist*) input keyevent 4; kind=voice; sleep 0.5 ;;"))
    }

    @Test
    fun perActionCustomModesGenerateIndependentVoiceAndButtonBranches() {
        val mic = com.aikeybridge.model.OverlayMic("FloatyActivity", 0.642f, 0.939f)
        val script = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = mic,
            voiceAction = ActionMode.GEMINI_VOICE,
            buttonAction = ActionMode.GOOGLE_CTS,
        )

        assertTrue(script.contains("if [ \"\$kind\" = \"voice\" ]; then"))
        assertTrue(script.contains("logcat -b events -d -v epoch -t 300"))
        assertTrue(script.contains("grep -E 'intercept_power|SideSlideGestureBar-Bottom'"))
        assertTrue(script.contains("last_trig#*intercept_power"))
        assertTrue(script.contains("VivoGlobalActionsDialogPlugin"))
        assertTrue(script.contains("Focus entering.*CopilotPanelWindow"))
        assertTrue(script.contains("input keyevent 219"))
        assertTrue(script.contains("if pidof com.aikeybridge >/dev/null 2>&1; then cmd activity broadcast"))
        assertTrue(script.contains(BuiltInWirelessAdb.ACTION_LAUNCH_CTS))
        assertTrue(script.contains("am start --user 0 --activity-no-animation -a com.aikeybridge.action.CTS -n com.aikeybridge/.LaunchActivity --es action_mode GOOGLE_CTS"))
        assertTrue(script.contains("input tap \$MX \$MY"))

        val screenOnly = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = mic,
            voiceAction = ActionMode.GEMINI_SCREEN,
            buttonAction = ActionMode.GEMINI_SCREEN,
        )
        assertFalse(screenOnly.contains("input tap"))
    }

    @Test
    fun shellLoopsAndBranchesAreBalanced() {
        val mic = com.aikeybridge.model.OverlayMic("FloatyActivity", 0.642f, 0.939f, "com.google.android.googlequicksearchbox")
        val scripts = listOf(
            WatchScript.content(watch, 231, log),
            WatchScript.content(watch, 219, log, mic = mic),
            WatchScript.content(watch, 219, log, mic = mic, voiceAction = ActionMode.GEMINI_VOICE, buttonAction = ActionMode.GOOGLE_CTS),
            WatchScript.content(watch, 219, log, mic = mic, voiceAction = ActionMode.GEMINI_VOICE, buttonAction = ActionMode.GEMINI_SCREEN),
            WatchScript.content(watch, 219, log, mic = mic, voiceAction = ActionMode.GOOGLE_CTS, buttonAction = ActionMode.GOOGLE_CTS),
            EngineDaemonMain.engineScriptContent("/storage/emulated/0/Android/data/com.aikeybridge/files"),
        )
        val tokenRegex = Regex("\\b(do|done|if|elif|then|fi|case|esac)\\b")
        for (script in scripts) {
            val codeLines = script.lines().filterNot { it.trimStart().startsWith("#") }
            val tokens = codeLines.flatMap { line -> tokenRegex.findAll(line).map { it.value } }
            assertEquals(tokens.count { it == "do" }, tokens.count { it == "done" })
            assertEquals(tokens.count { it == "if" }, tokens.count { it == "fi" })
            assertEquals(tokens.count { it == "if" } + tokens.count { it == "elif" }, tokens.count { it == "then" })
            assertEquals(tokens.count { it == "case" }, tokens.count { it == "esac" })
        }
    }

    @Test
    fun engineDaemonPreservesInFlightIpcAndAvoidsSelfOverwrite() {
        val daemon = EngineDaemonMain.engineScriptContent("/storage/emulated/0/Android/data/com.aikeybridge/files")
        // Daemon khởi động lại tuyệt đối không được xoá .run-* hay req-* đang chạy dở.
        assertFalse(daemon.contains("rm -f \"\$IPC_DIR\"/req-*"))
        assertFalse(daemon.contains("rm -f \"\$IPC_DIR\"/.run-*"))
        assertTrue(daemon.contains("rm -f \"\$IPC_DIR\"/.tmp-* 2>/dev/null"))
        // Không được redirect trực tiếp fd 1/fd 2 của /system/bin/sh "$work" vào file FUSE vì SELinux
        // chặn system_server nhận fuse:file descriptor qua Binder (Failed transaction 2147483646).
        assertFalse(daemon.contains("/system/bin/sh \"\$work\" > \"\$IPC_DIR/out-\$id\""))
        assertTrue(daemon.contains("timeout 12 /system/bin/sh \"\$work\" </dev/null 3>&-"))
        assertTrue(daemon.contains(") 2>&1 1>&3 | cat > \"\$IPC_DIR/err-\$id\""))
        assertTrue(daemon.contains(") 3>&1 | cat > \"\$IPC_DIR/out-\$id\""))
        // Tuyệt đối không tự ý bật adb_wifi_enabled=1 để tránh bung popup Gỡ lỗi không dây liên tục
        // khi người dùng đổi mạng Wi-Fi, tắt Wi-Fi hoặc bấm Hủy.
        assertFalse(daemon.contains("settings put global adb_wifi_enabled 1"))
        assertFalse(daemon.contains("com.aikeybridge.action.ANCHOR_ADB_WIFI"))
        assertFalse(EngineDaemonMain.LOCK_DEV_MODE_CMD.contains("adb_wifi_enabled"))
        assertTrue(daemon.contains("pm grant com.aikeybridge android.permission.WRITE_SECURE_SETTINGS"))
        assertTrue(EngineDaemonMain.LOCK_DEV_MODE_CMD.contains("[c]om\\.android\\.commands\\.content\\.Content"))
        assertTrue(EngineDaemonMain.LOCK_DEV_MODE_CMD.contains("com.aikeybridge.action.LOCK_DEV_MODE"))

        val watchScript = WatchScript.content(watch, 219, log)
        assertTrue(watchScript.contains("if ! cmp -s ${EngineDaemonMain.PATH}.tmp ${EngineDaemonMain.PATH} 2>/dev/null || ! ps -A -o ARGS 2>/dev/null | grep -q '[a]kb-engine.sh'; then"))
        assertTrue(watchScript.contains("mv -f ${EngineDaemonMain.PATH}.tmp ${EngineDaemonMain.PATH}"))
        assertFalse(watchScript.contains("com.aikeybridge.action.ANCHOR_ADB_WIFI"))
        assertFalse(watchScript.contains("settings put global adb_wifi_enabled 1"))
    }

    @Test
    fun watchdogHealsAssistantViaDualTierAndAvoidsFuseSuicide() {
        val daemon = EngineDaemonMain.engineScriptContent("/storage/emulated/0/Android/data/com.aikeybridge/files")
        // PID & enabled state nằm trên /data/local/tmp để không bị FUSE hiccup làm daemon tự thoát.
        assertTrue(daemon.contains("PID_FILE='/data/local/tmp/akb-engine.pid'"))
        assertTrue(daemon.contains("TMP_ENABLED='/data/local/tmp/akb-script-enabled'"))
        assertTrue(daemon.contains("if [ -n \"\$cur_pid\" ] && [ \"\$cur_pid\" != \"\$MY_PID\" ]; then break; fi"))
        // Adaptive sleep: rảnh lúc sáng màn hình sleep 2, tắt màn hình sleep 4 & dãn watchdog 5 phút.
        assertTrue(daemon.contains("sleep 2"))
        assertTrue(daemon.contains("sleep 4"))
        assertTrue(daemon.contains("mWakefulness=Awake"))
        assertTrue(daemon.contains("heal_lim=3000"))
        // Watchdog 2 tầng: cmd role + settings put + broadcast ACTION_HEAL_ASSISTANT vượt shouldBlockShell.
        assertTrue(daemon.contains("cmd role get-role-holders android.app.role.ASSISTANT"))
        assertTrue(daemon.contains("cmd role add-role-holder android.app.role.ASSISTANT"))
        assertTrue(daemon.contains(BuiltInWirelessAdb.ACTION_HEAL_ASSISTANT))

        val ctsScript = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            voiceAction = ActionMode.GOOGLE_CTS,
            buttonAction = ActionMode.GOOGLE_CTS,
        )
        assertTrue(ctsScript.contains("[ -z \"\$line\" ] && { sleep 1; continue; }"))
        // Kể cả khi 2 nút cùng chọn GOOGLE_CTS vẫn phải dùng Focus entering và vòng xác nhận Jovi đóng.
        assertTrue(ctsScript.contains("Focus entering.*CopilotPanelWindow"))
        assertTrue(ctsScript.contains("heal_assist"))
        assertTrue(ctsScript.contains("\${focus#*Omnient}"))
        assertTrue(ctsScript.contains("\${focus#*LensientActivity}"))
        assertFalse(ctsScript.contains("\${focus#*googlequicksearchbox}"))
        assertTrue(ctsScript.contains("am force-stop com.google.android.googlequicksearchbox"))
        val stop = WatchScript.stopCommand()
        assertTrue(stop.contains(WatchScript.TMP_ENABLED_PATH))
        assertTrue(stop.indexOf("kill -9") < stop.indexOf(WatchScript.ALIVE_FILE))
    }

    @Test
    fun vivoAppPermsNeverReportsNullWhenRequiredFieldIsFalse() {
        val missingAutostart = com.aikeybridge.data.VivoAppPerms(
            autostart = false,
            floating = true,
            lockScreen = null,
            bgPopup = null,
        )
        assertEquals(false, missingAutostart.googleAllGranted)
        assertEquals(false, missingAutostart.geminiAllGranted)

        val allGranted = com.aikeybridge.data.VivoAppPerms(
            autostart = true,
            floating = true,
            lockScreen = true,
            bgPopup = true,
        )
        assertEquals(true, allGranted.googleAllGranted)
        assertEquals(true, allGranted.geminiAllGranted)
    }

    @Test
    fun wifiAutoReconnectAttemptsOncePerNetworkHandle() {
        val now = 1_000_000_000L
        // Chưa có Wi-Fi (handle == 0) thì không bao giờ thử.
        assertFalse(WifiAutoReconnectJob.shouldAttemptForHandle(0L, 0L, 0L, now))
        // Mạng Wi-Fi mới (handle khác) -> được phép thử ngay.
        assertTrue(WifiAutoReconnectJob.shouldAttemptForHandle(101L, 0L, 0L, now))
        assertTrue(WifiAutoReconnectJob.shouldAttemptForHandle(202L, 101L, now - 5_000L, now))
        // Cùng 1 kết nối Wi-Fi (ví dụ quán cafe bấm Hủy) -> chặn lặp popup trong 12 giờ.
        assertFalse(WifiAutoReconnectJob.shouldAttemptForHandle(101L, 101L, now - 60_000L, now))
        // Sau 12 giờ mới cho phép thử lại.
        assertTrue(WifiAutoReconnectJob.shouldAttemptForHandle(101L, 101L, now - 13L * 60 * 60 * 1000L, now))

        // Ping-Pong PendingIntent: không bao giờ gài callback trùng mạng đang bật (tránh Android tự hủy sau 5s).
        assertEquals(
            PendingWatchMode.WAIT_WIFI,
            WifiAutoReconnectJob.decidePendingWatchMode(hasWifiInternet = false, hasCellularInternet = true),
        )
        assertEquals(
            PendingWatchMode.WAIT_WIFI,
            WifiAutoReconnectJob.decidePendingWatchMode(hasWifiInternet = false, hasCellularInternet = false),
        )
        assertEquals(
            PendingWatchMode.WAIT_CELLULAR,
            WifiAutoReconnectJob.decidePendingWatchMode(hasWifiInternet = true, hasCellularInternet = false),
        )
        assertEquals(
            PendingWatchMode.DEFER_WAIT_CELLULAR,
            WifiAutoReconnectJob.decidePendingWatchMode(hasWifiInternet = true, hasCellularInternet = true),
        )
    }

    @Test
    fun regressionGuardsForBugs1Through8() {
        val mic = com.aikeybridge.model.OverlayMic("FloatyActivity", 0.686f, 0.940f, "com.google.android.googlequicksearchbox")
        // Bug #1: buttonRetryCmd phải dùng buttonAction (không copy-paste nhầm voiceAction)
        val mixed = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = mic,
            voiceAction = ActionMode.GOOGLE_CTS,
            buttonAction = ActionMode.GEMINI_SCREEN,
        )
        assertTrue(mixed.contains("if [ \"\$kind\" = \"voice\" ]; then am start --user 0 --activity-no-animation -a com.aikeybridge.action.CTS"))
        assertTrue(mixed.contains("; else input keyevent 219; fi"))

        // Bug #3: kiểm tra FloatyActivity đã mở sẵn kể cả khi GEMINI_SCREEN không truyền overlayOwner
        val screenOnly = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = null,
            voiceAction = ActionMode.GEMINI_SCREEN,
            buttonAction = ActionMode.GEMINI_SCREEN,
            overlayOwner = null,
        )
        assertTrue(screenOnly.contains("mCurrentFocus=.*FloatyActivity' && _already_open=1"))

        // Bug #8: calibrate_mic lọc đúng package Google/Gemini để tránh nhiễm tọa độ Gboard
        val withMic = WatchScript.content(watch, 219, log, mic = mic)
        assertTrue(withMic.contains("_pkg_re='package=\"com\\.google\\.android\\.(googlequicksearchbox|apps\\.bard)\"'"))

        // Bug #2: LOCK_ALL_DEBUG_CMD tắt sạch cả 3 khóa
        assertTrue(EngineDaemonMain.LOCK_ALL_DEBUG_CMD.contains("settings put global adb_enabled 0"))
        assertTrue(EngineDaemonMain.LOCK_ALL_DEBUG_CMD.contains("settings put global adb_wifi_enabled 0"))
        assertTrue(EngineDaemonMain.LOCK_ALL_DEBUG_CMD.contains("settings put global development_settings_enabled 0"))

        // Bug #5: VIVO_QUERY_CMD kiểm tra cả com.aikeybridge
        assertTrue(com.aikeybridge.data.PermissionsReader.VIVO_QUERY_CMD.contains("com\\.aikeybridge"))
    }

    @Test
    fun regressionGuardsForRealDeviceBugs15And17() {
        val bootAt = 1_000_000L
        val now = 2_000_000L
        // Bug #15: heartbeat cũ hơn 75s sau khi adbd restart phải trả false, mới <= 75s trả true
        assertTrue(com.aikeybridge.ui.AppViewModel.isScriptHeartbeatFresh(now - 30_000L, now, bootAt))
        assertTrue(com.aikeybridge.ui.AppViewModel.isScriptHeartbeatFresh(now - 75_000L, now, bootAt))
        assertFalse(com.aikeybridge.ui.AppViewModel.isScriptHeartbeatFresh(now - 75_001L, now, bootAt))
        assertFalse(com.aikeybridge.ui.AppViewModel.isScriptHeartbeatFresh(bootAt - 1L, now, bootAt))

        // Bug #17: GEMINI_SCREEN dùng keyevent 219 + dò bàn phím 10x80ms + kiểm tra lại sau 250ms, KHÔNG gọi ACTION_LAUNCH_GEMINI
        val screenOnly = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = null,
            voiceAction = ActionMode.GEMINI_SCREEN,
            buttonAction = ActionMode.GEMINI_SCREEN,
            overlayOwner = "com.google.android.googlequicksearchbox",
        )
        assertFalse(screenOnly.contains(BuiltInWirelessAdb.ACTION_LAUNCH_GEMINI))
        assertTrue(screenOnly.contains("while [ \$_kc -lt 10 ]; do"))
        assertTrue(screenOnly.contains("sleep 0.08"))
        assertTrue(screenOnly.contains("sleep 0.25"))
        // Không bao giờ bắn Back mù khi CopilotPanelWindow hoặc FloatyActivity không còn focus
        assertTrue(screenOnly.contains("grep -q 'mCurrentFocus=.*CopilotPanelWindow' && input keyevent 4"))
        assertTrue(screenOnly.contains("grep -q 'mCurrentFocus=.*FloatyActivity' && input keyevent 4"))

        // Bug #17: GEMINI_VOICE ưu tiên broadcast ACTION_LAUNCH_GEMINI khi app sống và không tap ngược Micro
        val mic = com.aikeybridge.model.OverlayMic("FloatyActivity", 0.686f, 0.940f, "com.google.android.googlequicksearchbox")
        val voiceMode = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = mic,
            voiceAction = ActionMode.GEMINI_VOICE,
            buttonAction = ActionMode.GEMINI_VOICE,
        )
        assertTrue(voiceMode.contains(BuiltInWirelessAdb.ACTION_LAUNCH_GEMINI))
        assertTrue(voiceMode.contains("_used_assist_bc=1"))
        assertTrue(voiceMode.contains("if [ \"\$_already_open\" != \"1\" ]; then if pidof com.aikeybridge"))
    }

    @Test
    fun lockScreenFiltersShortPowerPressAndUsesKeyeventForGeminiVoice() {
        val mic = com.aikeybridge.model.OverlayMic("FloatyActivity", 0.686f, 0.940f, "com.google.android.googlequicksearchbox")
        val script = WatchScript.content(
            watch = watch,
            keyevent = 219,
            eventLog = log,
            mic = mic,
            voiceAction = ActionMode.GEMINI_VOICE,
            buttonAction = ActionMode.GOOGLE_CTS,
        )

        assertTrue(script.contains("intercept_power.*ACTION_DOWN"))
        assertTrue(script.contains("-ge 450"))
        assertTrue(script.contains("ACTION_UP,0,"))
        assertTrue(script.contains("isKeyguardShowing=true"))
        assertTrue(script.contains(BuiltInWirelessAdb.ACTION_LAUNCH_CTS))
        assertTrue(script.contains("GOOGLE_CTS"))
    }
}
