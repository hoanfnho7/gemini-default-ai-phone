package com.aikeybridge.shell

import com.aikeybridge.data.ActionMode
import com.aikeybridge.model.OverlayMic
import com.aikeybridge.model.ShellWatch
import java.util.Base64
import kotlin.math.roundToInt

/**
 * Script nền chạy bằng quyền shell, cùng cơ chế với scripts/gemini.sh trong README:
 * đọc kênh events của logcat, thấy cửa sổ trợ lý gốc thì Back, rồi đánh thức màn hình và gọi trợ lý.
 * Mỗi lần chuyển hướng ghi một dòng "<epoch giây> voice|button" vào [eventLog] để app đưa vào Nhật ký.
 */
object WatchScript {

    const val PATH = "/data/local/tmp/akb-gemini.sh"

    /**
     * @param dismissDelayMs chờ sau Back để trợ lý gốc nhả Micro; chỉ áp dụng cho khẩu lệnh.
     * Nút lối tắt không có panel nào cần đóng nên gọi trợ lý ngay. Màn hình đang sáng thì bỏ
     * bước đánh thức (224) và khoảng chờ sau nó.
     * @param mic có thì chạm nút Micro sau khi lớp phủ hiện, để vừa khoanh tròn được (phím 219) vừa nghe ngay.
     */
    fun content(
        watch: ShellWatch,
        keyevent: Int,
        eventLog: String,
        dismissDelayMs: Long = 500,
        mic: OverlayMic? = null,
        voiceAction: ActionMode = ActionMode.DEFAULT,
        buttonAction: ActionMode = ActionMode.DEFAULT,
        defaultCommand: String? = null,
        defaultNeedsOverlayMic: Boolean = true,
        overlayOwner: String? = mic?.owner,
    ): String {
        val pattern = listOfNotNull(watch.panel, watch.button).joinToString("|")
        val panelCase = watch.panel.split('|').filter { it.isNotBlank() }.joinToString("|") { "*$it*" }
        val dismiss = seconds(dismissDelayMs)
        val voiceTapMic = mic != null && (
            voiceAction == ActionMode.GEMINI_VOICE ||
                (voiceAction == ActionMode.DEFAULT && defaultNeedsOverlayMic)
            )
        val buttonTapMic = mic != null && (
            buttonAction == ActionMode.GEMINI_VOICE ||
                (buttonAction == ActionMode.DEFAULT && defaultNeedsOverlayMic)
            )
        val activeMic = mic?.takeIf { voiceTapMic || buttonTapMic }
        val isGoogleOverlayAction = { mode: ActionMode ->
            mode == ActionMode.GOOGLE_CTS ||
                (overlayOwner != null && (
                    mode == ActionMode.GEMINI_SCREEN ||
                        mode == ActionMode.GEMINI_VOICE ||
                        (mode == ActionMode.DEFAULT && defaultNeedsOverlayMic)
                    ))
        }
        val voiceOverlayGuard = !voiceTapMic && isGoogleOverlayAction(voiceAction)
        val buttonOverlayGuard = !buttonTapMic && isGoogleOverlayAction(buttonAction)
        val splitPowerFromPanel = voiceAction != buttonAction && watch.panel.contains("CopilotPanelWindow")
        val listenPattern = if (splitPowerFromPanel) {
            listOfNotNull("Focus entering.*CopilotPanelWindow", watch.button).joinToString("|")
        } else {
            pattern
        }
        val voiceCmd = launchCommandFor(voiceAction, keyevent, defaultCommand)
        val buttonCmd = launchCommandFor(buttonAction, keyevent, defaultCommand)
        val voiceRetryCmd = retryLaunchCommandFor(voiceAction, keyevent, defaultCommand)
        val buttonRetryCmd = retryLaunchCommandFor(buttonAction, keyevent, defaultCommand)
        val defaultKeyeventCmd = "input keyevent $keyevent"
        return buildString {
            appendLine("#!/system/bin/sh")
            appendLine("# AI Key Bridge — script nền (Shizuku/ADB). Bỏ qua HUP/INT/TERM để rút cáp không chết.")
            appendLine("exec </dev/null >/dev/null 2>&1")
            appendLine("trap \"\" HUP INT TERM")
            appendLine("# Tắt Gỡ lỗi / Tuỳ chọn nhà phát triển thì init dừng adbd và giết cả nhóm tiến trình (cgroup) của nó.")
            appendLine("# Chuyển sang nhóm gốc như Shizuku, logcat/input sinh ra sau đó cũng nằm ngoài nhóm của adbd.")
            appendLine("for cg in $ESCAPE_CGROUPS; do echo \$\$ 2>/dev/null > \"\$cg/cgroup.procs\"; done")
            appendLine("# Trên Vivo OriginOS, dừng mọi app_process akb_engine cũ để VivoCommonService giữ HasShellAppProc=false.")
            appendLine("# Tuyệt đối không tự ý bật adb_wifi_enabled=1 để tránh bung popup Gỡ lỗi không dây liên tục.")
            appendLine("ps -A -o PID,ARGS 2>/dev/null | grep -E '[a]kb_engine|[c]om\\.aikeybridge:shell|[c]om\\.android\\.commands\\.content\\.Content' | while read p r; do kill -9 \$p 2>/dev/null; done")
            appendLine("pm grant com.aikeybridge android.permission.WRITE_SECURE_SETTINGS 2>/dev/null")
            appendLine("cmd appops set com.aikeybridge SYSTEM_ALERT_WINDOW allow 2>/dev/null")
            appendLine("LOG='$eventLog'")
            appendLine("DIR=\"\${LOG%/*}\"")
            appendLine("echo 1 > \"\$DIR/$ENABLED_FILE\" 2>/dev/null")
            appendLine("echo 1 > '$TMP_ENABLED_PATH' 2>/dev/null")
            val extDir = eventLog.substringBeforeLast('/', "/sdcard/Android/data/com.aikeybridge/files")
            val engineB64 = Base64.getEncoder().encodeToString(
                EngineDaemonMain.engineScriptContent(extDir).toByteArray(Charsets.UTF_8),
            )
            appendLine("echo $engineB64 | base64 -d > ${EngineDaemonMain.PATH}.tmp 2>/dev/null")
            appendLine("if ! cmp -s ${EngineDaemonMain.PATH}.tmp ${EngineDaemonMain.PATH} 2>/dev/null || ! ps -A -o ARGS 2>/dev/null | grep -q '[a]kb-engine.sh'; then")
            appendLine("  chmod 755 ${EngineDaemonMain.PATH}.tmp 2>/dev/null && mv -f ${EngineDaemonMain.PATH}.tmp ${EngineDaemonMain.PATH} 2>/dev/null")
            appendLine("  [ -f ${EngineDaemonMain.PATH} ] && setsid sh ${EngineDaemonMain.PATH} </dev/null >/dev/null 2>&1 &")
            appendLine("else")
            appendLine("  rm -f ${EngineDaemonMain.PATH}.tmp 2>/dev/null")
            appendLine("fi")
            appendLine("# Tự phục hồi vai trò trợ lý mặc định khi lớp phủ không lên (xuyên qua shouldBlockShell trên OriginOS).")
            appendLine("GPKG='com.google.android.googlequicksearchbox'")
            appendLine("GSVC=\"\$GPKG/com.google.android.voiceinteraction.GsaVoiceInteractionService\"")
            appendLine("heal_assist() {")
            appendLine("  role=\$(timeout 2 cmd role get-role-holders android.app.role.ASSISTANT 2>/dev/null)")
            appendLine("  if [ \"\${role#*\"\$GPKG\"}\" = \"\$role\" ]; then")
            appendLine("    timeout 2 cmd role add-role-holder android.app.role.ASSISTANT \"\$GPKG\" >/dev/null 2>&1")
            appendLine("  fi")
            appendLine("  a=\$(timeout 2 settings get secure assistant 2>/dev/null)")
            appendLine("  v=\$(timeout 2 settings get secure voice_interaction_service 2>/dev/null)")
            appendLine("  s1=\$(timeout 2 settings get secure assist_structure_enabled 2>/dev/null)")
            appendLine("  s2=\$(timeout 2 settings get secure assist_screenshot_enabled 2>/dev/null)")
            appendLine("  if [ \"\$a\" != \"\$GSVC\" ] || [ \"\$v\" != \"\$GSVC\" ] || [ \"\$s1\" = \"0\" ] || [ \"\$s2\" = \"0\" ]; then")
            appendLine("    timeout 2 settings put secure assistant \"\$GSVC\" 2>/dev/null")
            appendLine("    timeout 2 settings put secure voice_interaction_service \"\$GSVC\" 2>/dev/null")
            appendLine("    timeout 2 settings put secure assist_structure_enabled 1 2>/dev/null")
            appendLine("    timeout 2 settings put secure assist_screenshot_enabled 1 2>/dev/null")
            appendLine("    timeout 2 settings put secure visual_query_accessibility_detection_enabled 1 2>/dev/null")
            appendLine("    a2=\$(timeout 2 settings get secure assistant 2>/dev/null)")
            appendLine("    v2=\$(timeout 2 settings get secure voice_interaction_service 2>/dev/null)")
            appendLine("    if [ \"\$a2\" != \"\$GSVC\" ] || [ \"\$v2\" != \"\$GSVC\" ]; then")
            appendLine("      timeout 2 cmd activity broadcast -n com.aikeybridge/.shell.WirelessAdbPairingReceiver -a ${BuiltInWirelessAdb.ACTION_HEAL_ASSISTANT} --receiver-include-background >/dev/null 2>&1")
            appendLine("    fi")
            appendLine("  fi")
            appendLine("}")
            appendLine("# Chẩn đoán đọc được cả khi Shizuku đã chết: trạng thái lúc khởi động + nhịp còn sống mỗi ${ALIVE_INTERVAL_S}s.")
            appendLine(
                "{ echo \"start \$(date '+%F %T') pid=\$\$ ppid=\$PPID uid=\$(id -u) ctx=\$(cat /proc/self/attr/current 2>/dev/null)\"; " +
                    "cat /proc/\$\$/cgroup; } > \"\$DIR/$STATE_FILE\" 2>/dev/null",
            )
            appendLine("( while true; do date '+%F %T' > \"\$DIR/$ALIVE_FILE\" 2>/dev/null; sleep $ALIVE_INTERVAL_S; done ) </dev/null >/dev/null 2>&1 &")
            if (activeMic != null) {
                appendLine("# Toạ độ nút Micro của lớp phủ: ưu tiên tính theo dp (wm density + navigation_mode) từ mép phải/dưới")
                appendLine("# vì thanh nhập FloatyActivity neo 2 nút phải cố định theo dp (Mic cách mép phải ~113dp),")
                appendLine("# tránh chạm nhầm vào ô 'Hỏi Gemini' làm bật bàn phím trên màn rộng dp (X200 Ultra / 411dp) hoặc điều hướng 3 nút.")
                appendLine("set -- \$(wm size | tail -1 | sed 's/.*: //; s/x/ /')")
                appendLine("MX=\$((\$1 * ${permille(activeMic.x)} / 1000)); MY=\$((\$2 * ${permille(activeMic.y)} / 1000))")
                appendLine("D=\$(wm density 2>/dev/null | tail -1 | sed 's/.*: //')")
                appendLine("if [ -n \"\$D\" ] && [ \"\$D\" -gt 0 ] 2>/dev/null; then")
                appendLine("  MX=\$((\$1 - 113 * D / 160))")
                appendLine("  if [ \"\$(settings get secure navigation_mode 2>/dev/null)\" = \"0\" ]; then")
                appendLine("    MY=\$((\$2 - 80 * D / 160))")
                appendLine("  else")
                appendLine("    MY=\$((\$2 - 48 * D / 160))")
                appendLine("  fi")
                appendLine("fi")
            }
            appendLine("while true; do")
            appendLine("  logcat -b events -c")
            appendLine("  line=\$(logcat -b events -e '$listenPattern' -m 1)")
            appendLine("  [ -z \"\$line\" ] && { sleep 1; continue; }")
            if (splitPowerFromPanel) {
                appendLine("  case \"\$line\" in")
                appendLine("    *\"Focus leaving\"*) continue ;;")
                appendLine("    $panelCase)")
                appendLine("      # Bắn Back ngay lập tức trước khi đọc logcat phân loại nút, để Jovi đóng song song (tránh bị bóp CPU trong Game Space).")
                appendLine("      input keyevent 4")
                appendLine("      # Phân biệt Giữ nút nguồn (intercept_power trong 4s gần nhất, kể cả khi Jovi vừa unfreeze sau 30 phút idle)")
                appendLine("      # với Giữ thanh cử chỉ (SideSlideGestureBar-Bottom) hoặc khẩu lệnh Hi Jovi.")
                appendLine("      last_trig=\$(logcat -b events -d -v epoch -t 300 2>/dev/null | grep -E 'intercept_power|SideSlideGestureBar-Bottom' | tail -n 1)")
                appendLine("      kind=voice")
                appendLine("      if [ \"\${last_trig#*intercept_power}\" != \"\$last_trig\" ]; then")
                appendLine("        ts=\"\${last_trig%%.*}\"; ts=\"\${ts##* }\"; now_s=\$(date +%s)")
                appendLine("        if [ \"\$ts\" -gt 0 ] 2>/dev/null && [ \$((now_s - ts)) -le 4 ]; then kind=button; fi")
                appendLine("      fi")
                val ctsFastDismissCond = when {
                    voiceAction == ActionMode.GOOGLE_CTS && buttonAction == ActionMode.GOOGLE_CTS -> "true"
                    voiceAction == ActionMode.GOOGLE_CTS -> "[ \"\$kind\" = \"voice\" ]"
                    buttonAction == ActionMode.GOOGLE_CTS -> "[ \"\$kind\" = \"button\" ]"
                    else -> "false"
                }
                val micWaitCond = when {
                    voiceTapMic && buttonTapMic -> "true"
                    voiceTapMic -> "[ \"\$kind\" = \"voice\" ]"
                    buttonTapMic -> "[ \"\$kind\" = \"button\" ]"
                    else -> "false"
                }
                appendLine("      if $micWaitCond; then")
                appendLine("        sleep $dismiss")
                appendLine("      else")
                appendLine("        # Xác nhận CopilotPanelWindow đã rời focus (last_trig ở trên đã ăn ~50ms song song rồi); nếu còn mở (game nặng/màn ngang) thì Back thêm.")
                appendLine("        d=0")
                appendLine("        while [ \$d -lt 5 ]; do")
                appendLine("          if ! timeout 1 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*CopilotPanelWindow'; then break; fi")
                appendLine("          input keyevent 4")
                appendLine("          sleep 0.08")
                appendLine("          d=\$((d + 1))")
                appendLine("        done")
                appendLine("        if $ctsFastDismissCond; then sleep 0.12; fi")
                appendLine("      fi")
                appendLine("      ;;")
                appendLine("    *) kind=button ;;")
                appendLine("  esac")
            } else {
                appendLine("  case \"\$line\" in")
                appendLine("    # Cửa sổ trợ lý gốc tự đóng cũng sinh dòng có tên nó: bỏ qua, không mở trợ lý ngoài ý muốn.")
                appendLine("    *\"Focus leaving\"*) continue ;;")
                appendLine("    $panelCase) input keyevent 4; kind=voice; sleep $dismiss ;;")
                appendLine("    *) kind=button ;;")
                appendLine("  esac")
            }
            if (voiceCmd == defaultKeyeventCmd && buttonCmd == defaultKeyeventCmd) {
                appendLine("  if dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake'; then")
                appendLine("    input keyevent $keyevent")
                appendLine("  else")
                appendLine("    input keyevent 224")
                appendLine("    sleep 0.5")
                appendLine("    input keyevent $keyevent")
                appendLine("  fi")
                appendLine("  echo \"\$(date +%T) \$kind · đã gửi phím $keyevent\" > \"\$DIR/$TRACE_FILE\" 2>/dev/null")
            } else {
                appendLine("  if ! dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake'; then")
                appendLine("    input keyevent 224")
                appendLine("    sleep 0.5")
                appendLine("  fi")
                if (voiceCmd == buttonCmd) {
                    appendLine("  $voiceCmd")
                } else {
                    appendLine("  if [ \"\$kind\" = \"voice\" ]; then")
                    appendLine("    $voiceCmd")
                    appendLine("  else")
                    appendLine("    $buttonCmd")
                    appendLine("  fi")
                }
                appendLine("  echo \"\$(date +%T) \$kind · đã gọi hành động\" > \"\$DIR/$TRACE_FILE\" 2>/dev/null")
            }
            if (activeMic != null) {
                val onlyKind = when {
                    voiceTapMic && !buttonTapMic -> "voice"
                    !voiceTapMic && buttonTapMic -> "button"
                    else -> null
                }
                val indent = if (onlyKind != null) "  " else ""
                if (onlyKind != null) {
                    appendLine("  if [ \"\$kind\" = \"$onlyKind\" ]; then")
                }
                val focused = "timeout 2 dumpsys window displays 2>/dev/null | grep -q 'mCurrentFocus=.*${activeMic.window}'"
                appendLine("$indent  # Chỉ chạm khi lớp phủ đã giữ focus và đứng yên: chạm lúc lớp phủ còn trượt lên là trúng ô nhập chữ,")
                appendLine("$indent  # chạm khi chưa hiện là trúng app bên dưới. timeout để script không kẹt và bỏ lỡ lần gọi sau.")
                appendLine("$indent  i=0")
                appendLine("$indent  while [ \$i -lt $MIC_TRIES ]; do")
                appendLine("$indent    if $focused; then")
                appendLine("$indent      sleep ${seconds(MIC_SETTLE_MS)}")
                appendLine("$indent      if timeout 2 dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true'; then")
                appendLine("$indent        input keyevent 4; sleep 0.4")
                appendLine("$indent      fi")
                appendLine("$indent      $focused && timeout 2 input tap \$MX \$MY && echo \"\$(date +%T) chạm Micro\" >> \"\$DIR/$TRACE_FILE\" 2>/dev/null")
                appendLine("$indent      sleep 0.35")
                appendLine("$indent      if timeout 2 dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true'; then")
                appendLine("$indent        input keyevent 4; sleep 0.4")
                appendLine("$indent        $focused && timeout 2 input tap \$MX \$MY && echo \"\$(date +%T) đóng bàn phím & chạm lại Micro\" >> \"\$DIR/$TRACE_FILE\" 2>/dev/null")
                appendLine("$indent        sleep 0.35; timeout 2 dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true' && input keyevent 4")
                appendLine("$indent      fi")
                appendLine("$indent      break")
                appendLine("$indent    fi")
                appendLine("$indent    [ \$i -eq 6 ] && heal_assist")
                appendLine("$indent    # Dọn đa nhiệm giết cả dịch vụ trợ lý của Google; phím đầu tới lúc nó đang chạy lại thì bị bỏ qua.")
                appendLine("$indent    [ \$i -eq $MIC_RESEND_AT ] && timeout 2 input keyevent $keyevent && echo \"\$(date +%T) gửi lại phím $keyevent\" >> \"\$DIR/$TRACE_FILE\" 2>/dev/null")
                if (activeMic.owner != null) {
                    appendLine("$indent    [ \$i -eq 13 ] && heal_assist")
                    appendLine("$indent    # App trợ lý có lúc kẹt, từ chối mọi lời gọi (\"Invocation source … is not enabled\") tới khi khởi động lại.")
                    appendLine(
                        "$indent    [ \$i -eq $MIC_RESET_AT ] && timeout 3 am force-stop ${activeMic.owner} && sleep 1 && timeout 2 input keyevent $keyevent && " +
                            "echo \"\$(date +%T) khởi động lại ${activeMic.owner}, gửi lại phím\" >> \"\$DIR/$TRACE_FILE\" 2>/dev/null",
                    )
                }
                appendLine("$indent    sleep 0.2; i=\$((i + 1))")
                appendLine("$indent  done")
                if (onlyKind != null) {
                    appendLine("  fi")
                }
            }
            if (voiceOverlayGuard || buttonOverlayGuard) {
                val guardKind = when {
                    voiceOverlayGuard && !buttonOverlayGuard -> "voice"
                    !voiceOverlayGuard && buttonOverlayGuard -> "button"
                    else -> null
                }
                val indent = if (guardKind != null) "  " else ""
                if (guardKind != null) {
                    appendLine("  if [ \"\$kind\" = \"$guardKind\" ]; then")
                }
                val retryCmd = when {
                    guardKind == "voice" -> voiceRetryCmd
                    guardKind == "button" -> buttonRetryCmd
                    voiceRetryCmd == buttonRetryCmd -> voiceRetryCmd
                    else -> "if [ \"\$kind\" = \"voice\" ]; then $voiceRetryCmd; else $buttonRetryCmd; fi"
                }
                appendLine("$indent  # Xác nhận lớp phủ Google / Circle to Search đã hiện; nếu Vivo cleaner vừa giết :interactor thì tự vá & gọi lại.")
                appendLine("$indent  # Nếu người dùng giữ nút nguồn quá lâu làm hiện menu Tắt nguồn (VivoGlobalActionsDialogPlugin) thì dừng retry.")
                appendLine("$indent  j=0")
                appendLine("$indent  while [ \$j -lt 18 ]; do")
                appendLine("$indent    focus=\$(timeout 1 dumpsys window displays 2>/dev/null | grep 'mCurrentFocus=')")
                appendLine("$indent    if [ \"\${focus#*Omnient}\" != \"\$focus\" ] || [ \"\${focus#*FloatyActivity}\" != \"\$focus\" ] || [ \"\${focus#*googlequicksearchbox}\" != \"\$focus\" ]; then break; fi")
                appendLine("$indent    if [ \"\${focus#*VivoGlobalActionsDialogPlugin}\" != \"\$focus\" ]; then break; fi")
                appendLine("$indent    if [ \$j -eq 8 ]; then")
                appendLine("$indent      heal_assist")
                appendLine("$indent      $retryCmd")
                appendLine("$indent      echo \"\$(date +%T) \$kind · gọi lại sau khi kiểm tra trợ lý\" >> \"\$DIR/$TRACE_FILE\" 2>/dev/null")
                appendLine("$indent    fi")
                appendLine("$indent    if [ \$j -eq 13 ]; then")
                appendLine("$indent      heal_assist")
                appendLine("$indent      timeout 3 am force-stop com.google.android.googlequicksearchbox && sleep 1")
                appendLine("$indent      $retryCmd")
                appendLine("$indent      echo \"\$(date +%T) \$kind · khởi động lại Google & gọi lại\" >> \"\$DIR/$TRACE_FILE\" 2>/dev/null")
                appendLine("$indent    fi")
                appendLine("$indent    sleep 0.2; j=\$((j + 1))")
                appendLine("$indent  done")
                if (guardKind != null) {
                    appendLine("  fi")
                }
            }
            appendLine("  echo \"\$(date +%s) \$kind\" >> \"\$LOG\" 2>/dev/null")
            appendLine("  sleep 0.5")
            appendLine("done")
        }
    }

    private const val CTS_ACTIVITY_CMD =
        "am start --user 0 --activity-no-animation -a com.aikeybridge.action.CTS -n com.aikeybridge/.LaunchActivity --es action_mode GOOGLE_CTS --ez from_script true >/dev/null 2>&1"

    private fun launchCommandFor(mode: ActionMode, keyevent: Int, defaultCommand: String? = null): String = when (mode) {
        ActionMode.GOOGLE_CTS ->
            "if pidof com.aikeybridge >/dev/null 2>&1; then cmd activity broadcast -n com.aikeybridge/.shell.WirelessAdbPairingReceiver -a ${BuiltInWirelessAdb.ACTION_LAUNCH_CTS} --receiver-include-background >/dev/null 2>&1; else $CTS_ACTIVITY_CMD; fi"
        ActionMode.GOOGLE_APP ->
            "monkey -p com.google.android.googlequicksearchbox -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1"
        ActionMode.DEFAULT ->
            defaultCommand ?: "input keyevent $keyevent"
        ActionMode.GEMINI_VOICE, ActionMode.GEMINI_SCREEN ->
            "input keyevent $keyevent"
    }

    private fun retryLaunchCommandFor(mode: ActionMode, keyevent: Int, defaultCommand: String? = null): String = when (mode) {
        ActionMode.GOOGLE_CTS -> CTS_ACTIVITY_CMD
        else -> launchCommandFor(mode, keyevent, defaultCommand)
    }

    /** 0.642 → 642: sh chỉ tính số nguyên. */
    fun permille(fraction: Float): Int = (fraction * 1000).roundToInt().coerceIn(0, 1000)

    /** Chờ lớp phủ có focus tối đa khoảng 7 giây (gồm cả lần khởi động lại app trợ lý) trước khi bỏ chạm Micro. */
    private const val MIC_TRIES = 28

    /** Sau khoảng 1,4 giây chưa thấy lớp phủ thì gửi lại phím trợ lý một lần. */
    private const val MIC_RESEND_AT = 7

    /** Gửi lại rồi mà khoảng 3 giây vẫn chưa thấy lớp phủ thì dừng hẳn app trợ lý cho nó khởi động lại. */
    private const val MIC_RESET_AT = 14

    /** Lớp phủ trượt lên mất khoảng nửa giây sau khi có focus; chạm sớm hơn là trúng ô nhập chữ. */
    private const val MIC_SETTLE_MS = 600L

    /** 500 → "0.5" cho lệnh sleep của toybox. */
    fun seconds(ms: Long): String {
        val tenths = (ms.coerceAtLeast(0) + 50) / 100
        return "${tenths / 10}.${tenths % 10}"
    }

    /** Ghi script qua base64 để không phải escape dấu nháy trong sh -c. */
    fun installCommand(script: String): String {
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        return "echo $encoded | base64 -d > $PATH && chmod 755 $PATH"
    }

    /** Chạy script bằng setsid. Gọi [stopCommand] ở một lệnh riêng trước đó. */
    fun startCommand(): String = "setsid sh $PATH </dev/null >/dev/null 2>&1 & sleep 0.1"

    /**
     * Dừng mọi bản đang chạy (cả gemini.sh của README) và logcat con của chúng.
     * Không dùng pkill -f: trên toybox của OriginOS nó giết luôn sh -c gọi nó.
     * Mẫu "[s]h", "[l]ogcat" để grep không khớp vào chính dòng lệnh này.
     */
    fun stopCommand(): String =
        ": > $TMP_ENABLED_PATH 2>/dev/null; " +
            ": > /sdcard/Android/data/com.aikeybridge/files/$ENABLED_FILE 2>/dev/null; " +
            ": > /sdcard/Android/data/com.aikeybridge/files/$ALIVE_FILE 2>/dev/null; " +
            "ps -A -o PID,ARGS | grep -E '$STOP_PATTERN' | while read pid rest; do kill -9 \$pid; done"

    /** In ra "pid args" nếu script đang chạy; rỗng nếu không. */
    fun statusCommand(): String = "ps -A -o PID,ARGS | grep '[a]kb-gemini.sh'"

    /** Hai file script ghi cạnh file sự kiện (thư mục riêng của app, app tự đọc được). */
    const val STATE_FILE = "script-state.log"
    const val ALIVE_FILE = "script-alive"
    const val ENABLED_FILE = "script-enabled"
    const val TMP_ENABLED_PATH = "/data/local/tmp/akb-script-enabled"

    /** Các bước của lần gọi gần nhất kèm giờ, để biết script kẹt ở đâu. */
    const val TRACE_FILE = "script-trace.log"
    const val ALIVE_INTERVAL_S = 30

    /** Cây cgroup gốc mà script thử chuyển vào, cùng danh sách với starter của Shizuku. */
    const val ESCAPE_CGROUPS = "/sys/fs/cgroup /acct /dev/cg2_bpf"

    fun cgroupCommand(pid: String): String = "cat /proc/$pid/cgroup"

    /**
     * Các dòng /proc/<pid>/cgroup còn nằm trong nhóm tiến trình "uid_X/pid_Y" — nhóm init giết cả cụm
     * khi dừng adbd. Rỗng nghĩa là đã ra nhóm gốc, tắt Gỡ lỗi không kéo script chết theo.
     */
    fun processGroups(cgroup: String): List<String> =
        cgroup.lines().map { it.trim() }.filter { PROCESS_GROUP.containsMatchIn(it) }

    private val PROCESS_GROUP = Regex("/uid_\\d+/pid_\\d+")

    fun adbCommands(script: String): List<String> = listOf(
        "adb shell \"${installCommand(script)}\"",
        "adb shell \"${stopCommand().replace("$", "\\$")}\"",
        "adb shell \"${startCommand()}\"",
    )

    const val STOP_PATTERN = "[s]h /data/local/tmp/(akb-)?gemini\\.sh|[l]ogcat -b events -e .*-m 1"

    /** Dòng "1793120047 voice" → (epoch ms, kind). */
    fun parseEvent(line: String): Pair<Long, String>? {
        val parts = line.trim().split(' ')
        if (parts.size != 2) return null
        val seconds = parts[0].toLongOrNull() ?: return null
        return seconds * 1000 to parts[1]
    }
}
