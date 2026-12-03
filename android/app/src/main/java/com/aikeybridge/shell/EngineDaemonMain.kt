package com.aikeybridge.shell

import android.content.Context
import java.io.File
import java.util.Base64
import kotlin.system.exitProcess

/**
 * Engine nội bộ chạy dưới quyền `shell` (UID 2000) thuần `/system/bin/sh` (`/data/local/tmp/akb-engine.sh`).
 *
 * Đặc điểm cốt lõi trên Vivo OriginOS & Android 16:
 * 1. **TUYỆT ĐỐI KHÔNG giữ `/system/bin/app_process` trong RAM**:
 *    Trên Vivo OriginOS (`vivo-services.jar` + `SettingsProvider.apk`), mọi `app_process` chạy dưới UID 2000
 *    đều đăng ký `SHELL_MONITOR` với `VivoCommonService`, đặt cờ `mHasShellAppProc = true` (`HasShellAppProc=true`).
 *    Khi cờ này bật, `SettingsProvider.shouldBlockShell()` chặn toàn bộ lệnh `settings put system/secure/global`
 *    từ UID 2000. Chạy thuần `/system/bin/sh` giúp `HasShellAppProc=false` 100% thời gian, mọi lệnh `settings put`
 *    đều hoạt động bình thường.
 * 2. **Sống sót khi tắt Gỡ lỗi USB (`adb_enabled=0`) và tắt Tùy chọn nhà phát triển (`development_settings_enabled=0`)**:
 *    Tự chuyển sang cgroup gốc ([WatchScript.ESCAPE_CGROUPS]). Tuyệt đối KHÔNG tự ý bật `adb_wifi_enabled=1`
 *    khi đang tắt để tránh kích hoạt hộp thoại hệ thống “Cho phép gỡ lỗi không dây trên mạng này?” lặp vô tận
 *    khi người dùng đổi mạng Wi-Fi, tắt Wi-Fi hoặc bấm Từ chối.
 * 3. **Không mở cổng mạng TCP**: Giao tiếp với app qua thư mục IPC riêng (`getExternalFilesDir`),
 *    an toàn tuyệt đối trước mọi trình quét cổng của ứng dụng ngân hàng và VNeID.
 */
object EngineDaemonMain {

    const val PATH = "/data/local/tmp/akb-engine.sh"

    @JvmStatic
    fun main(args: Array<String>) {
        // Nếu được gọi qua app_process cũ, cài đặt & khởi chạy ngay daemon thuần /system/bin/sh rồi thoát ngay
        // để VivoCommonService trả HasShellAppProc về false tức thì.
        val extDir = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: "/sdcard/Android/data/com.aikeybridge/files"
        runCatching {
            val scriptFile = File(PATH)
            scriptFile.writeText(engineScriptContent(extDir), Charsets.UTF_8)
            scriptFile.setExecutable(true, false)
            ProcessBuilder("sh", "-c", "setsid sh $PATH </dev/null >/dev/null 2>&1 &")
                .redirectErrorStream(true)
                .start()
                .waitFor()
        }
        exitProcess(0)
    }

    /**
     * Nội dung daemon thuần `/system/bin/sh` chạy ngầm dưới UID 2000 (`/data/local/tmp/akb-engine.sh`).
     */
    fun engineScriptContent(extDir: String): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("# AI Key Bridge — Engine nội bộ thuần /system/bin/sh (UID 2000).")
        appendLine("# Không dùng app_process để giữ VivoCommonService HasShellAppProc=false.")
        appendLine("exec </dev/null >/dev/null 2>&1")
        appendLine("trap \"\" HUP INT TERM")
        appendLine("for cg in ${WatchScript.ESCAPE_CGROUPS}; do echo \$\$ 2>/dev/null > \"\$cg/cgroup.procs\"; done")
        appendLine("MY_PID=\$\$")
        appendLine("ps -A -o PID,ARGS 2>/dev/null | grep -E '[a]kb_engine|[c]om\\.aikeybridge:shell|[i]notifyd - .*com\\.aikeybridge|[c]om\\.android\\.commands\\.content\\.Content' | while read p r; do")
        appendLine("  [ \"\$p\" != \"\$MY_PID\" ] && kill -9 \"\$p\" 2>/dev/null")
        appendLine("done")
        appendLine("pm grant com.aikeybridge android.permission.WRITE_SECURE_SETTINGS 2>/dev/null")
        appendLine("pm grant com.aikeybridge android.permission.READ_LOGS 2>/dev/null")
        appendLine("cmd appops set com.aikeybridge SYSTEM_ALERT_WINDOW allow 2>/dev/null")
        appendLine("DIR='$extDir'")
        appendLine("IPC_DIR=\"\$DIR/${EngineBinderProvider.IPC_DIR}\"")
        appendLine("PID_FILE='/data/local/tmp/akb-engine.pid'")
        appendLine("LEGACY_PID_FILE=\"\$DIR/${EngineBinderProvider.PID_FILE}\"")
        appendLine("ALIVE_FILE=\"\$DIR/${EngineBinderProvider.ALIVE_FILE}\"")
        appendLine("REQ_FILE=\"\$DIR/${EngineBinderProvider.REQ_FILE}\"")
        appendLine("ENABLED_FILE=\"\$DIR/${WatchScript.ENABLED_FILE}\"")
        appendLine("TMP_ENABLED='${WatchScript.TMP_ENABLED_PATH}'")
        appendLine("GPKG='com.google.android.googlequicksearchbox'")
        appendLine("GSVC=\"\$GPKG/com.google.android.voiceinteraction.GsaVoiceInteractionService\"")
        appendLine("[ \"\$(stat -c %u \"\$IPC_DIR\" 2>/dev/null)\" = \"2000\" ] && rm -rf \"\$IPC_DIR\" 2>/dev/null")
        appendLine("for sf in \"\$ALIVE_FILE\" \"\$REQ_FILE\" \"\$ENABLED_FILE\" \"\$DIR/${WatchScript.ALIVE_FILE}\" \"\$DIR/script-events.log\" \"\$DIR/${WatchScript.STATE_FILE}\" \"\$DIR/${WatchScript.TRACE_FILE}\"; do")
        appendLine("  [ \"\$(stat -c %u \"\$sf\" 2>/dev/null)\" = \"2000\" ] && rm -f \"\$sf\" 2>/dev/null")
        appendLine("done")
        appendLine("for pf in \"\$PID_FILE\" \"\$LEGACY_PID_FILE\"; do")
        appendLine("  if [ -f \"\$pf\" ]; then")
        appendLine("    OLD_PID=\$(cat \"\$pf\" 2>/dev/null)")
        appendLine("    if [ -n \"\$OLD_PID\" ] && [ \"\$OLD_PID\" != \"\$MY_PID\" ]; then")
        appendLine("      kill -9 \"\$OLD_PID\" 2>/dev/null")
        appendLine("    fi")
        appendLine("  fi")
        appendLine("done")
        appendLine("ps -A -o PID,PPID,ARGS 2>/dev/null | grep '[a]kb-engine\\.sh' | while read p pp r; do [ \"\$p\" != \"\$MY_PID\" ] && [ \"\$pp\" != \"\$MY_PID\" ] && kill -9 \"\$p\" 2>/dev/null; done")
        appendLine("if grep -q 'ANCHOR_ADB_WIFI' ${WatchScript.PATH} 2>/dev/null; then")
        appendLine("  sed -i '/adb_wifi_enabled/d; /ANCHOR_ADB_WIFI/d' ${WatchScript.PATH} 2>/dev/null")
        appendLine("  ps -A -o PID,ARGS 2>/dev/null | grep -E '${WatchScript.STOP_PATTERN}' | while read p r; do kill -9 \"\$p\" 2>/dev/null; done")
        appendLine("  if [ -s \"\$TMP_ENABLED\" ] || [ -s \"\$ENABLED_FILE\" ]; then")
        appendLine("    setsid sh ${WatchScript.PATH} </dev/null >/dev/null 2>&1 &")
        appendLine("  fi")
        appendLine("fi")
        appendLine("echo \"\$MY_PID\" > \"\$PID_FILE\" 2>/dev/null")
        appendLine("[ -f \"\$LEGACY_PID_FILE\" ] && echo \"\$MY_PID\" > \"\$LEGACY_PID_FILE\" 2>/dev/null")
        appendLine("rm -f \"\$IPC_DIR\"/.tmp-* 2>/dev/null")
        appendLine("[ -f \"\$ALIVE_FILE\" ] && [ \"\$(stat -c %u \"\$ALIVE_FILE\" 2>/dev/null)\" != \"2000\" ] && date +%s > \"\$ALIVE_FILE\" 2>/dev/null")
        appendLine("heal_assistant() {")
        appendLine("  if [ ! -s \"\$TMP_ENABLED\" ] && [ ! -s \"\$ENABLED_FILE\" ]; then return; fi")
        appendLine("  role=\$(cmd role get-role-holders android.app.role.ASSISTANT 2>/dev/null)")
        appendLine("  if [ \"\${role#*\"\$GPKG\"}\" = \"\$role\" ]; then")
        appendLine("    cmd role add-role-holder android.app.role.ASSISTANT \"\$GPKG\" >/dev/null 2>&1")
        appendLine("  fi")
        appendLine("  a=\$(settings get secure assistant 2>/dev/null)")
        appendLine("  v=\$(settings get secure voice_interaction_service 2>/dev/null)")
        appendLine("  s1=\$(settings get secure assist_structure_enabled 2>/dev/null)")
        appendLine("  s2=\$(settings get secure assist_screenshot_enabled 2>/dev/null)")
        appendLine("  if [ \"\$a\" != \"\$GSVC\" ] || [ \"\$v\" != \"\$GSVC\" ] || [ \"\$s1\" = \"0\" ] || [ \"\$s2\" = \"0\" ]; then")
        appendLine("    settings put secure assistant \"\$GSVC\" 2>/dev/null")
        appendLine("    settings put secure voice_interaction_service \"\$GSVC\" 2>/dev/null")
        appendLine("    settings put secure assist_structure_enabled 1 2>/dev/null")
        appendLine("    settings put secure assist_screenshot_enabled 1 2>/dev/null")
        appendLine("    settings put secure visual_query_accessibility_detection_enabled 1 2>/dev/null")
        appendLine("    a2=\$(settings get secure assistant 2>/dev/null)")
        appendLine("    v2=\$(settings get secure voice_interaction_service 2>/dev/null)")
        appendLine("    s1b=\$(settings get secure assist_structure_enabled 2>/dev/null)")
        appendLine("    s2b=\$(settings get secure assist_screenshot_enabled 2>/dev/null)")
        appendLine("    if [ \"\$a2\" != \"\$GSVC\" ] || [ \"\$v2\" != \"\$GSVC\" ] || [ \"\$s1b\" = \"0\" ] || [ \"\$s2b\" = \"0\" ]; then")
        appendLine("      cmd activity broadcast -n com.aikeybridge/.shell.WirelessAdbPairingReceiver -a ${BuiltInWirelessAdb.ACTION_HEAL_ASSISTANT} --receiver-include-background >/dev/null 2>&1")
        appendLine("    fi")
        appendLine("  fi")
        appendLine("  wl=\$(dumpsys deviceidle whitelist 2>/dev/null)")
        appendLine("  if [ \"\${wl#*\"\$GPKG\"}\" = \"\$wl\" ]; then")
        appendLine("    dumpsys deviceidle whitelist +\"\$GPKG\" >/dev/null 2>&1")
        appendLine("    dumpsys deviceidle whitelist +com.google.android.apps.bard >/dev/null 2>&1")
        appendLine("    cmd appops set \"\$GPKG\" RUN_IN_BACKGROUND allow >/dev/null 2>&1")
        appendLine("    cmd appops set \"\$GPKG\" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1")
        appendLine("  fi")
        appendLine("  if [ \"\${wl#*com.aikeybridge}\" = \"\$wl\" ]; then")
        appendLine("    dumpsys deviceidle whitelist +com.aikeybridge >/dev/null 2>&1")
        appendLine("    cmd appops set com.aikeybridge RUN_IN_BACKGROUND allow >/dev/null 2>&1")
        appendLine("    cmd appops set com.aikeybridge RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1")
        appendLine("  fi")
        appendLine("}")
        appendLine("( sleep 1; heal_assistant ) </dev/null >/dev/null 2>&1 &")
        appendLine("run_ipc() {")
        appendLine("  did_ipc=0")
        appendLine("  for req in \"\$IPC_DIR\"/req-*.sh; do")
        appendLine("    [ -s \"\$req\" ] || continue")
        appendLine("    did_ipc=1")
        appendLine("    id=\"\${req##*/req-}\"")
        appendLine("    id=\"\${id%.sh}\"")
        appendLine("    [ -f \"\$IPC_DIR/out-\$id\" ] && [ -f \"\$IPC_DIR/err-\$id\" ] && [ -f \"\$IPC_DIR/rc-\$id\" ] || continue")
        appendLine("    work=\"/data/local/tmp/.akb-run-\$id.sh\"")
        appendLine("    cp \"\$req\" \"\$work\" 2>/dev/null || continue")
        appendLine("    : > \"\$req\" 2>/dev/null")
        appendLine("    (")
        appendLine("      (")
        appendLine("        (")
        appendLine("          timeout 12 /system/bin/sh \"\$work\" </dev/null 3>&-")
        appendLine("          echo \$? > \"/data/local/tmp/.akb-rc-\$id\"")
        appendLine("        ) 2>&1 1>&3 | cat > \"\$IPC_DIR/err-\$id\"")
        appendLine("      ) 3>&1 | cat > \"\$IPC_DIR/out-\$id\"")
        appendLine("      cat \"/data/local/tmp/.akb-rc-\$id\" > \"\$IPC_DIR/rc-\$id\" 2>/dev/null")
        appendLine("      rm -f \"\$work\" \"/data/local/tmp/.akb-rc-\$id\" 2>/dev/null")
        appendLine("      ( sleep 5; rm -f \"\$req\" \"\$IPC_DIR/out-\$id\" \"\$IPC_DIR/err-\$id\" \"\$IPC_DIR/rc-\$id\" 2>/dev/null ) </dev/null >/dev/null 2>&1 &")
        appendLine("    ) </dev/null >/dev/null 2>&1 &")
        appendLine("  done")
        appendLine("  if [ -s \"\$REQ_FILE\" ]; then")
        appendLine("    did_ipc=1")
        appendLine("    : > \"\$REQ_FILE\" 2>/dev/null")
        appendLine("    [ -f \"\$ALIVE_FILE\" ] && [ \"\$(stat -c %u \"\$ALIVE_FILE\" 2>/dev/null)\" != \"2000\" ] && date +%s > \"\$ALIVE_FILE\" 2>/dev/null")
        appendLine("  fi")
        appendLine("  if [ \$did_ipc -eq 1 ]; then")
        appendLine("    awake=1")
        appendLine("    fast_ticks=120")
        appendLine("  fi")
        appendLine("}")
        appendLine("fast_ticks=120")
        appendLine("awake=1")
        appendLine("hb_t=0")
        appendLine("watch_t=0")
        appendLine("heal_t=500")
        appendLine("while true; do")
        appendLine("  run_ipc")
        appendLine("  if [ \$fast_ticks -gt 0 ]; then")
        appendLine("    fast_ticks=\$((fast_ticks - 1))")
        appendLine("    step=1")
        appendLine("    sleep 0.1")
        appendLine("  else")
        appendLine("    if [ \$awake -eq 1 ]; then")
        appendLine("      step=20")
        appendLine("      sleep 2")
        appendLine("    else")
        appendLine("      step=40")
        appendLine("      sleep 4")
        appendLine("    fi")
        appendLine("  fi")
        appendLine("  hb_t=\$((hb_t + step))")
        appendLine("  watch_t=\$((watch_t + step))")
        appendLine("  heal_t=\$((heal_t + step))")
        appendLine("  if [ \$hb_t -ge 60 ]; then")
        appendLine("    hb_t=0")
        appendLine("    cur_pid=\"\"")
        appendLine("    read -r cur_pid < \"\$PID_FILE\" 2>/dev/null")
        appendLine("    if [ -n \"\$cur_pid\" ] && [ \"\$cur_pid\" != \"\$MY_PID\" ]; then break; fi")
        appendLine("    [ -f \"\$ALIVE_FILE\" ] && [ \"\$(stat -c %u \"\$ALIVE_FILE\" 2>/dev/null)\" != \"2000\" ] && date +%s > \"\$ALIVE_FILE\" 2>/dev/null")
        appendLine("  fi")
        appendLine("  if [ \$awake -eq 1 ]; then watch_lim=300; heal_lim=600; else watch_lim=600; heal_lim=3000; fi")
        appendLine("  if [ \$watch_t -ge \$watch_lim ]; then")
        appendLine("    watch_t=0")
        appendLine("    prev_awake=\$awake")
        appendLine("    if dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake'; then awake=1; else awake=0; fi")
        appendLine("    if [ \$prev_awake -eq 0 ] && [ \$awake -eq 1 ]; then heal_t=3000; fi")
        appendLine("    if [ -f ${WatchScript.PATH} ]; then")
        appendLine("      if [ -s \"\$TMP_ENABLED\" ] || [ -s \"\$ENABLED_FILE\" ]; then")
        appendLine("        if ! ps -A -o ARGS 2>/dev/null | grep -q '[a]kb-gemini.sh'; then")
        appendLine("          setsid sh ${WatchScript.PATH} </dev/null >/dev/null 2>&1 &")
        appendLine("        fi")
        appendLine("      fi")
        appendLine("    fi")
        appendLine("  fi")
        appendLine("  if [ \$heal_t -ge \$heal_lim ]; then")
        appendLine("    heal_t=0")
        appendLine("    heal_assistant </dev/null >/dev/null 2>&1 &")
        appendLine("  fi")
        appendLine("done")
    }

    /**
     * Lệnh shell cài đặt và khởi chạy `/data/local/tmp/akb-engine.sh` tách khỏi cgroup của `adbd`
     * mà không dùng `app_process`.
     */
    fun bootstrapCommand(context: Context): String {
        val pkg = context.packageName
        val extDir = context.getExternalFilesDir(null)?.absolutePath
            ?: "/sdcard/Android/data/$pkg/files"
        val encoded = Base64.getEncoder().encodeToString(
            engineScriptContent(extDir).toByteArray(Charsets.UTF_8),
        )
        return buildString {
            append("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>/dev/null; ")
            append("pm grant $pkg android.permission.READ_LOGS 2>/dev/null; ")
            append("cmd appops set $pkg SYSTEM_ALERT_WINDOW allow 2>/dev/null; ")
            append("ps -A -o PID,ARGS 2>/dev/null | grep -E '[a]kb_engine' | while read p r; do kill -9 \$p 2>/dev/null; done; ")
            append("[ \"\$(stat -c %u '$extDir/${EngineBinderProvider.IPC_DIR}' 2>/dev/null)\" = \"2000\" ] && rm -rf '$extDir/${EngineBinderProvider.IPC_DIR}' 2>/dev/null; ")
            append("for sf in '$extDir/${EngineBinderProvider.ALIVE_FILE}' '$extDir/${EngineBinderProvider.REQ_FILE}' '$extDir/${WatchScript.ENABLED_FILE}' '$extDir/${WatchScript.ALIVE_FILE}' '$extDir/script-events.log' '$extDir/${WatchScript.STATE_FILE}' '$extDir/${WatchScript.TRACE_FILE}'; do [ \"\$(stat -c %u \"\$sf\" 2>/dev/null)\" = \"2000\" ] && rm -f \"\$sf\" 2>/dev/null; done; ")
            append("echo $encoded | base64 -d > $PATH.tmp; ")
            append("if ! cmp -s $PATH.tmp $PATH 2>/dev/null || ! ps -A -o ARGS 2>/dev/null | grep -q '[a]kb-engine.sh'; then ")
            append("chmod 755 $PATH.tmp && mv -f $PATH.tmp $PATH; ")
            append("setsid sh $PATH </dev/null >/dev/null 2>&1 & sleep 0.2; ")
            append("else rm -f $PATH.tmp 2>/dev/null; fi")
        }
    }

    /**
     * Lệnh tự động tắt Gỡ lỗi USB (`adb_enabled=0`) và ẩn Tùy chọn nhà phát triển (`development_settings_enabled=0`)
     * cho app ngân hàng / VNeID. Không tự ý bật `adb_wifi_enabled=1` để tránh bung popup Gỡ lỗi không dây.
     */
    const val LOCK_DEV_MODE_CMD: String =
        "pm grant com.aikeybridge android.permission.WRITE_SECURE_SETTINGS 2>/dev/null; " +
            "cmd activity broadcast -n com.aikeybridge/.shell.WirelessAdbPairingReceiver -a com.aikeybridge.action.LOCK_DEV_MODE --receiver-include-background >/dev/null 2>&1; " +
            "settings put global adb_enabled 0; " +
            "settings put global development_settings_enabled 0; " +
            "ps -A -o PID,ARGS 2>/dev/null | grep -E '[a]kb_engine|[c]om\\.android\\.commands\\.content\\.Content' | while read p r; do kill -9 \$p 2>/dev/null; done"

    /**
     * Lệnh Chế độ Ngân hàng / VNeID (tắt sạch cả 3 khóa: `adb_enabled=0`, `adb_wifi_enabled=0`,
     * `development_settings_enabled=0` và dừng script nền) để qua 100% VNeID & mọi app ngân hàng gắt.
     */
    const val LOCK_ALL_DEBUG_CMD: String =
        "pm grant com.aikeybridge android.permission.WRITE_SECURE_SETTINGS 2>/dev/null; " +
            "ps -A -o PID,ARGS 2>/dev/null | grep -E '${WatchScript.STOP_PATTERN}' | while read p r; do kill -9 \$p 2>/dev/null; done; " +
            ": > ${WatchScript.TMP_ENABLED_PATH} 2>/dev/null; " +
            "settings put global adb_enabled 0; " +
            "settings put global adb_wifi_enabled 0; " +
            "settings put global development_settings_enabled 0"
}
