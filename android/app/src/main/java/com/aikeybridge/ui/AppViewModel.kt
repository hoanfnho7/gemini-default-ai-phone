package com.aikeybridge.ui

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aikeybridge.data.ActionMode
import com.aikeybridge.data.ActiveConfig
import com.aikeybridge.data.ConfigResolver
import com.aikeybridge.data.ConfigSource
import com.aikeybridge.data.CustomTrigger
import com.aikeybridge.data.HardwareMode
import com.aikeybridge.data.ThemeMode
import com.aikeybridge.data.UsageMode
import com.aikeybridge.data.PermissionSnapshot
import com.aikeybridge.data.PermissionsReader
import com.aikeybridge.data.SettingsRepository
import com.aikeybridge.data.ShellBackend
import com.aikeybridge.diagnostics.AttemptLog
import com.aikeybridge.diagnostics.AttemptStats
import com.aikeybridge.diagnostics.AttemptSummary
import com.aikeybridge.diagnostics.Diagnostics
import com.aikeybridge.model.AssistantTarget
import com.aikeybridge.model.OemProfile
import com.aikeybridge.service.LogSniffer
import com.aikeybridge.service.LogStatus
import com.aikeybridge.service.RedirectState
import com.aikeybridge.service.RuntimeStatus
import com.aikeybridge.service.Sniffer
import com.aikeybridge.shell.BuiltInWirelessAdb
import com.aikeybridge.shell.EngineBinderProvider
import com.aikeybridge.shell.EngineDaemonMain
import com.aikeybridge.shell.ProvisionReport
import com.aikeybridge.shell.Provisioner
import com.aikeybridge.shell.ShizukuShell
import com.aikeybridge.shell.StepPhase
import com.aikeybridge.shell.WatchScript
import com.aikeybridge.shell.WifiAutoReconnectJob
import java.io.File
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

data class AppEntry(val packageName: String, val label: String)

/** Trạng thái script nền. [running] = null nghĩa là chưa kiểm tra được (thiếu Shizuku). */
data class ScriptStatus(
    val running: Boolean? = null,
    val busy: Boolean = false,
    val pid: String = "",
    val detachedFromAdbd: Boolean? = null,
)

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application
    private val settingsRepository = SettingsRepository(app)
    private val source = ConfigSource(app, settingsRepository)
    private val shell = ShizukuShell(app)

    val catalog = source.catalog
    val device = source.device
    val settings = settingsRepository.state

    val config: StateFlow<ActiveConfig> = settings
        .map(source::resolve)
        .stateIn(viewModelScope, SharingStarted.Eagerly, source.current())

    private val _permissions = MutableStateFlow(PermissionSnapshot())
    val permissions: StateFlow<PermissionSnapshot> = _permissions.asStateFlow()

    private val _setup = MutableStateFlow(config.value.let { SetupUiState.from(it.provisioning, it.restore) })
    val setup: StateFlow<SetupUiState> = _setup.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _exportFile = MutableStateFlow<File?>(null)
    val exportFile: StateFlow<File?> = _exportFile.asStateFlow()

    private val _apps = MutableStateFlow<List<AppEntry>?>(null)
    val apps: StateFlow<List<AppEntry>?> = _apps.asStateFlow()

    val logEntries = Diagnostics.entries
    val attempts = AttemptLog.attempts
    val redirectState: StateFlow<RedirectState> = RuntimeStatus.state
    val serviceConnected: StateFlow<Boolean> = RuntimeStatus.connected
    val sniffer = Sniffer.state
    val logSniffer = LogSniffer.state
    val logAccess = LogStatus.access
    val wirelessAdb = BuiltInWirelessAdb.state
    val readLogsCommand: String = "adb shell pm grant ${application.packageName} android.permission.READ_LOGS"

    private val minuteTicker = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(30_000)
        }
    }

    val now: StateFlow<Long> = minuteTicker
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), System.currentTimeMillis())

    val summary: StateFlow<AttemptSummary> = combine(attempts, minuteTicker) { list, now ->
        AttemptStats.summarize(list, now)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        AttemptStats.summarize(emptyList(), System.currentTimeMillis()),
    )

    val romChanged: StateFlow<Boolean> = settings
        .map { it.provisionedFingerprint != null && it.provisionedFingerprint != device.fingerprint }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private var snifferJob: Job? = null

    private val _script = MutableStateFlow(ScriptStatus())
    val script: StateFlow<ScriptStatus> = _script.asStateFlow()

    /**
     * Nhịp sống script ghi mỗi [WatchScript.ALIVE_INTERVAL_S] giây vào thư mục của app, đọc được cả khi Shizuku đã dừng.
     * true = còn chạy, false = đã dừng trong lần khởi động này, null = chưa chạy từ khi bật máy.
     */
    private fun scriptAlive(): Boolean? {
        val dir = scriptEventLog?.parentFile ?: return null
        val alive = File(dir, WatchScript.ALIVE_FILE)
        if (!alive.exists() || alive.length() == 0L) return if (scriptStartedThisBoot) false else null
        val now = System.currentTimeMillis()
        val bootAt = now - android.os.SystemClock.elapsedRealtime()
        val modified = alive.lastModified()
        if (modified < bootAt) return null

        // Kiểm tra tuổi nhịp sống script-alive (chu kỳ ghi 30s, ngưỡng chịu Doze 75s):
        // nếu adbd vừa restart đổi PID giết sạch akb-gemini.sh nhưng adb/adb_wifi vẫn = 1, file đứng im > 75s -> báo đã dừng.
        if (!isScriptHeartbeatFresh(modifiedMs = modified, nowMs = now, bootAtMs = bootAt)) {
            runCatching { alive.writeText("") }
            return false
        }

        // Kiểm tra xem script có bị khóa trong cgroup của adbd hay không: nếu adbd đã tắt hoàn toàn
        // (cả adb_wifi_enabled lẫn adb_enabled đều bằng 0) thì script trong cgroup adbd chắc chắn đã bị SIGKILL.
        val stateFile = File(dir, WatchScript.STATE_FILE)
        val stateText = runCatching { if (stateFile.exists()) stateFile.readText() else "" }.getOrDefault("")
        val explicitlyDetached = stateText.isNotBlank() && WatchScript.processGroups(stateText).isEmpty()
        val explicitlyInAdbdCgroup = stateText.isNotBlank() && WatchScript.processGroups(stateText).isNotEmpty()
        val adbdStopped = !_permissions.value.adbWifiEnabled && !_permissions.value.adbEnabled
        if (adbdStopped && (explicitlyInAdbdCgroup || (!explicitlyDetached && EngineBinderProvider.isAdbdFullyStoppedOnLockedCgroup(app)))) {
            runCatching { alive.writeText("") }
            return false
        }
        return true
    }

    /** Script đã bật sau lần khởi động máy gần nhất thì nhiều khả năng còn chạy. */
    val scriptStartedThisBoot: Boolean
        get() {
            val bootAt = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()
            return settingsRepository.state.value.scriptStartedAt > bootAt
        }

    /** File script nền ghi mỗi lần chuyển hướng; nằm trong thư mục riêng của app để app đọc được. */
    private val scriptEventLog: File?
        get() = app.getExternalFilesDir(null)?.let { File(it, "script-events.log") }

    fun scriptContent(): String? =
        WifiAutoReconnectJob.buildScriptForContext(app, source, settingsRepository)

    private val scriptImportLock = Any()
    private val importedEventFallbackKeys = HashSet<String>()
    private val repairingOwnedEventLog = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Đưa các lượt script nền đã ghi vào Nhật ký, rồi xoá file. */
    fun importScriptEvents() {
        val file = scriptEventLog ?: return
        viewModelScope.launch(Dispatchers.IO) {
            var needsShellOwnerFix = false
            val lines = synchronized(scriptImportLock) {
                val read = runCatching { if (file.exists()) file.readLines() else emptyList() }.getOrDefault(emptyList())
                if (read.isEmpty()) return@synchronized emptyList()
                val cleared = runCatching {
                    file.writeText("")
                    true
                }.getOrDefault(false)
                if (cleared) {
                    importedEventFallbackKeys.clear()
                    read
                } else {
                    val deleted = runCatching { file.delete() }.getOrDefault(false)
                    if (deleted) {
                        EngineBinderProvider.ensureSharedFilesOwnedByApp(app)
                        importedEventFallbackKeys.clear()
                        read
                    } else {
                        needsShellOwnerFix = true
                        read.filter { line -> importedEventFallbackKeys.add(line.trim()) }
                    }
                }
            }
            if (needsShellOwnerFix && _permissions.value.shizukuGranted && repairingOwnedEventLog.compareAndSet(false, true)) {
                try {
                    val escaped = file.absolutePath.replace("'", "'\\''")
                    shell.exec("rm -f '$escaped' 2>/dev/null")
                    EngineBinderProvider.ensureSharedFilesOwnedByApp(app)
                    synchronized(scriptImportLock) { importedEventFallbackKeys.clear() }
                } finally {
                    repairingOwnedEventLog.set(false)
                }
            }
            if (lines.isEmpty()) return@launch
            val active = config.value
            lines.mapNotNull(WatchScript::parseEvent).forEach { (at, kind) ->
                val mode = if (kind == "voice") active.voiceAction else active.buttonAction
                val dst = when (mode) {
                    ActionMode.GOOGLE_CTS -> "Google · Circle to Search"
                    ActionMode.GOOGLE_APP -> "Google"
                    ActionMode.GEMINI_SCREEN -> "Gemini · Hỏi màn hình"
                    ActionMode.GEMINI_VOICE -> "Gemini"
                    ActionMode.DEFAULT -> active.target.displayName
                }
                AttemptLog.record(
                    com.aikeybridge.diagnostics.Attempt(
                        at = at,
                        flow = if (kind == "voice") "${active.profile.assistantName} → $dst" else "Nút → $dst",
                        ok = true,
                        durationMs = SCRIPT_FLOW_MS,
                        detail = "script nền · ${if (kind == "voice") "khẩu lệnh" else "nút"}",
                    ),
                )
            }
            Diagnostics.info("script", "Nhập ${lines.size} lượt từ script nền.")
        }
    }

    fun checkScript() {
        refreshPermissions()
        if (_script.value.busy || checkScriptJob?.isActive == true) return
        if (!_permissions.value.shizukuGranted) {
            // Không có Shizuku/Engine thì không xem được tiến trình: dựa vào nhịp sống script tự ghi (đã lọc cgroup adbd).
            _script.update { it.copy(running = scriptAlive(), pid = "", detachedFromAdbd = null) }
            return
        }
        checkScriptJob = viewModelScope.launch {
            val result = shell.exec(WatchScript.statusCommand())
            if (!result.ok) {
                val aliveDaemon = EngineBinderProvider.probeDaemonAlive(app, timeoutMs = 1_200L)
                if (!aliveDaemon) {
                    _script.update { it.copy(running = scriptAlive(), pid = "", detachedFromAdbd = null) }
                    refreshPermissions()
                    return@launch
                }
            }
            val pid = result.stdout.trim().lineSequence().firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
            val running = result.stdout.isNotBlank()
            if (!running) {
                runCatching {
                    scriptEventLog?.parentFile?.let { File(it, WatchScript.ALIVE_FILE).writeText("") }
                }
            }
            val detached = if (running && pid.isNotEmpty()) {
                val cg = shell.exec(WatchScript.cgroupCommand(pid))
                if (cg.ok && cg.stdout.isNotBlank()) WatchScript.processGroups(cg.stdout).isEmpty() else null
            } else {
                null
            }
            _script.update { it.copy(running = running, pid = pid, detachedFromAdbd = detached) }
        }
    }

    fun startScript(autoLockDevMode: Boolean = false) {
        val content = scriptContent() ?: run {
            _message.value = "${config.value.profile.displayName} chưa có mẫu cửa sổ cho script nền. Hãy bấm Dò trợ lý."
            return
        }
        if (_script.value.busy) return
        scriptManuallyStopped = false
        settingsRepository.setRedirectEnabled(true)
        if (settingsRepository.state.value.usageMode == UsageMode.ONE_TIME) {
            settingsRepository.setUsageMode(UsageMode.SCRIPT)
        }
        vivoQueryJob?.cancel()
        EngineBinderProvider.ensureSharedFilesOwnedByApp(app)
        _script.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                scriptMutex.withLock {
                    refreshPermissions()
                    val backend = settingsRepository.state.value.shellBackend
                    if (backend == ShellBackend.SHIZUKU) {
                        if (!_permissions.value.shizukuPermissionGranted) {
                            connectOrOpenShizuku()
                            return@withLock
                        }
                    } else if (!_permissions.value.shizukuGranted ||
                        (!_permissions.value.shizukuPermissionGranted &&
                            !EngineBinderProvider.probeDaemonAlive(app, timeoutMs = 1_500L))
                    ) {
                        val connected = BuiltInWirelessAdb.connectAndBootstrapDaemon(
                            context = app,
                            allowAutoEnableWifiAdb = true,
                            forceReconnect = true,
                        )
                        refreshPermissions()
                        if (!connected && !_permissions.value.shizukuGranted) {
                            _message.value = "Chưa kết nối được Engine hoặc Shizuku. Hãy bật Gỡ lỗi không dây (hoặc tắt rồi bật lại trên mạng Wi-Fi mới) / mở Shizuku."
                            return@withLock
                        }
                    }
                    // Đảm bảo EngineDaemonMain (UID 2000) đã chạy trong RAM và cập nhật lên bản mới nhất
                    shell.exec(EngineDaemonMain.bootstrapCommand(app))
                    val active = source.current()
                    ensureAppPrivileges(active.target.id)
                    if (autoLockDevMode) {
                        // QUAN TRỌNG (OriginOS 6 / Android 16): phải tắt adb_enabled=0 & development_settings_enabled=0 TRƯỚC khi
                        // khởi chạy akb-gemini.sh, vì tắt Gỡ lỗi USB có thể làm init restart adbd và giết sạch script vừa bật.
                        lockDevModeAndKeepEngineAlive()
                    }
                    if (active.provisioning.isNotEmpty()) {
                        _setup.value = SetupUiState.from(active.provisioning, active.restore).copy(running = true)
                        Diagnostics.info("setup", "Tự chạy ${active.provisioning.size} lệnh kích hoạt trước khi bật script · ${active.flowLabel}.")
                        val report = Provisioner(shell, active.provisioning, active.restore).runProvisioning { step, phase, detail ->
                            _setup.update { state ->
                                state.copy(
                                    steps = state.steps.map { item ->
                                        if (item.id == step.id) item.copy(status = phase.toStatus(), message = detail) else item
                                    },
                                )
                            }
                        }
                        _setup.update { it.copy(running = false, provisioningReport = report) }
                        if (report.passed > 0) settingsRepository.setProvisionedFingerprint(device.fingerprint)
                    }
                    val latestContent = scriptContent() ?: content
                    val install = shell.exec(WatchScript.installCommand(latestContent))
                    if (!install.ok) {
                        Diagnostics.error("script", "Ghi script lỗi: ${install.output}")
                        _message.value = "Không ghi được script: ${install.output.ifBlank { "lệnh trả về ${install.exitCode}" }}"
                        refreshPermissions()
                        return@withLock
                    }
                    shell.exec(WatchScript.stopCommand())
                    shell.exec(WatchScript.startCommand())
                    delay(700)
                    val status = shell.exec(WatchScript.statusCommand())
                    val running = status.stdout.isNotBlank()
                    if (running) {
                        scriptUpdatedThisProcess = true
                        settingsRepository.setScriptStartedAt(System.currentTimeMillis())
                        WifiAutoReconnectJob.resetAttemptGuard(app)
                        WifiAutoReconnectJob.ensureScheduled(app)
                    }
                    val pid = status.stdout.trim().lineSequence().firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
                    val detached = if (running && pid.isNotEmpty()) logScriptCgroup(pid) else null

                    _script.value = ScriptStatus(
                        running = running,
                        busy = false,
                        pid = pid,
                        detachedFromAdbd = detached,
                    )
                    refreshPermissions()
                    Diagnostics.log(
                        if (running) Diagnostics.Level.SUCCESS else Diagnostics.Level.ERROR,
                        "script",
                        if (running) "Script nền đang chạy (${WatchScript.PATH})." else "Script nền không chạy được.",
                    )
                    val fullyBankSafe = !_permissions.value.devOptionsEnabled &&
                        !_permissions.value.adbEnabled &&
                        !_permissions.value.adbWifiEnabled
                    _message.value = when {
                        running && autoLockDevMode && fullyBankSafe ->
                            "Đã tắt sạch cả 3 khóa Gỡ lỗi & bật Script nền ổn định! An toàn 100% VNeID & Ngân hàng."
                        running && autoLockDevMode ->
                            "Đã tắt USB & Tùy chọn nhà phát triển, Script đang chạy. (Gỡ lỗi Wi-Fi vẫn giữ để nuôi Script — nếu vào VNeID hãy bấm Chế độ VNeID)."
                        running ->
                            "Script nền đang chạy ổn định."
                        autoLockDevMode ->
                            "Đã tắt Gỡ lỗi nhưng không giữ được Script (cần Gỡ lỗi không dây đang bật trên Wi-Fi)."
                        else ->
                            "Script không chạy được — xem Nhật ký."
                    }
                }
            } finally {
                _script.update { it.copy(busy = false) }
            }
        }
    }

    /**
     * Tắt Gỡ lỗi USB (`adb_enabled=0`) & ẩn Tùy chọn nhà phát triển (`development_settings_enabled=0`)
     * trước khi chạy script, rồi đợi `adbd` ổn định và tự nối lại Engine nếu `adbd` vừa restart.
     */
    private suspend fun lockDevModeAndKeepEngineAlive(): Boolean {
        val devOn = _permissions.value.devOptionsEnabled || _permissions.value.adbEnabled
        if (!devOn) return true
        val lockedFromApp = PermissionsReader.lockDeveloperModeFromApp(app)
        val res = shell.exec(EngineDaemonMain.LOCK_DEV_MODE_CMD)
        delay(550)
        if (!ShizukuShell.isEngineOrShizukuReady(app) || !EngineBinderProvider.isAlive(app)) {
            BuiltInWirelessAdb.connectAndBootstrapDaemon(app, allowAutoEnableWifiAdb = true)
        }
        if (ShizukuShell.isEngineOrShizukuReady(app)) {
            shell.exec(EngineDaemonMain.bootstrapCommand(app))
        }
        val ok = lockedFromApp || res.ok
        if (ok) {
            Diagnostics.success("security", "Đã tắt Tùy chọn nhà phát triển & Gỡ lỗi USB trước khi chạy Script.")
        }
        return ok
    }

    private suspend fun ensureAppPrivileges(targetId: String = config.value.target.id) {
        if (!PermissionsReader.hasWriteSecureSettings(app)) {
            shell.exec("pm grant ${app.packageName} android.permission.WRITE_SECURE_SETTINGS")
        }
        if (!_permissions.value.readLogs) {
            shell.exec("pm grant ${app.packageName} android.permission.READ_LOGS")
        }
        PermissionsReader.applyAssistantSecureSettingsFromApp(app, targetId)
    }

    /**
     * Đảm bảo `akb-gemini.sh` đã được cài và chạy ngầm khi đang ở chế độ [UsageMode.SCRIPT].
     * Giúp người dùng dù bấm "Tắt Tùy chọn nhà phát triển" ngay ở bước 3 hay vừa chạy xong 9 lệnh ở bước 4
     * thì script nền vẫn luôn được cài đặt và kích hoạt đầy đủ.
     */
    private suspend fun ensureWatchScriptStartedQuietly() {
        if (settingsRepository.state.value.usageMode != UsageMode.SCRIPT) return
        val content = scriptContent() ?: return
        EngineBinderProvider.ensureSharedFilesOwnedByApp(app)
        ensureAppPrivileges()
        val install = shell.exec(WatchScript.installCommand(content))
        if (!install.ok) return
        shell.exec(WatchScript.stopCommand())
        shell.exec(WatchScript.startCommand())
        delay(350)
        val status = shell.exec(WatchScript.statusCommand())
        val running = status.stdout.isNotBlank()
        if (running) {
            scriptUpdatedThisProcess = true
            settingsRepository.setScriptStartedAt(System.currentTimeMillis())
            val pid = status.stdout.trim().lineSequence().firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
            val detached = if (pid.isNotEmpty()) logScriptCgroup(pid) else null
            _script.value = ScriptStatus(running = true, busy = false, pid = pid, detachedFromAdbd = detached)
            Diagnostics.success("script", "Đã tự động cài đặt & khởi chạy Script nền (${WatchScript.PATH}).")
        }
    }

    /**
     * Tắt sạch Gỡ lỗi USB và Tùy chọn nhà phát triển bằng 1 chạm, rồi tự kiểm tra & khởi chạy lại
     * Script nền ngay sau khi `adbd` ổn định (tránh bị chết script trên OriginOS 6 / Android 16).
     */
    fun lockDeveloperMode() {
        if (_script.value.busy) return
        scriptManuallyStopped = false
        vivoQueryJob?.cancel()
        viewModelScope.launch {
            scriptMutex.withLock {
                _script.update { it.copy(busy = true) }
                try {
                    shell.exec(EngineDaemonMain.bootstrapCommand(app))
                    ensureAppPrivileges()
                    val locked = lockDevModeAndKeepEngineAlive()
                    val oneTime = settingsRepository.state.value.usageMode == UsageMode.ONE_TIME
                    val shellReady = ShizukuShell.isEngineOrShizukuReady(app)
                    var scriptRunning = false
                    if (!oneTime) {
                        if (shellReady) {
                            val status = shell.exec(WatchScript.statusCommand())
                            if (status.stdout.isNotBlank()) {
                                val pid = status.stdout.trim().lineSequence().firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
                                val detached = if (pid.isNotEmpty()) logScriptCgroup(pid) else null
                                _script.value = ScriptStatus(running = true, busy = false, pid = pid, detachedFromAdbd = detached)
                                scriptRunning = true
                            } else {
                                ensureWatchScriptStartedQuietly()
                                scriptRunning = _script.value.running == true
                            }
                        } else {
                            val alive = scriptAlive()
                            _script.update { it.copy(running = alive, pid = "", busy = false) }
                            scriptRunning = alive == true
                        }
                    }
                    refreshPermissions()
                    val devOff = !_permissions.value.devOptionsEnabled && !_permissions.value.adbEnabled
                    val fullyBankSafe = devOff && !_permissions.value.adbWifiEnabled
                    if (locked || devOff) {
                        _message.value = when {
                            oneTime && fullyBankSafe ->
                                "Đã tắt sạch cả 3 khóa Gỡ lỗi! Dùng ngân hàng & VNeID bình thường."
                            oneTime ->
                                "Đã tắt Tùy chọn nhà phát triển / Gỡ lỗi USB (bấm Tắt sạch 3 khóa nếu VNeID báo Gỡ lỗi Wi-Fi)."
                            scriptRunning && fullyBankSafe ->
                                "Đã tắt sạch Gỡ lỗi — Script nền vẫn đang chạy ổn định! An toàn 100% VNeID."
                            scriptRunning ->
                                "Đã tắt USB & Dev Options — Script vẫn chạy (còn Gỡ lỗi Wi-Fi nuôi adbd; dùng Chế độ VNeID khi cần mở VNeID)."
                            else ->
                                "Đã tắt Gỡ lỗi, nhưng Script dừng do không còn Gỡ lỗi không dây. Hãy bật lại khi có Wi-Fi."
                        }
                    } else {
                        Intents.openDeveloperSettings(app)
                        _message.value = "Hãy gạt tắt công tắc Tùy chọn nhà phát triển ở đầu trang."
                    }
                } finally {
                    _script.update { it.copy(busy = false) }
                }
            }
        }
    }

    /** Kết nối Engine nội bộ qua Gỡ lỗi không dây (hoặc đánh thức daemon sẵn có trong RAM). */
    fun connectBuiltInEngine() {
        if (BuiltInWirelessAdb.state.value.connecting || _script.value.busy) {
            _message.value = "Đang kết nối Gỡ lỗi không dây, vui lòng đợi vài giây…"
            return
        }
        if (settingsRepository.state.value.shellBackend == ShellBackend.SHIZUKU) {
            settingsRepository.setShellBackend(ShellBackend.AUTO)
        }
        viewModelScope.launch {
            if (EngineBinderProvider.isAlive(app) &&
                EngineBinderProvider.probeDaemonAlive(app, timeoutMs = 1_200L)
            ) {
                scriptMutex.withLock {
                    _script.update { it.copy(busy = true) }
                    try {
                        shell.exec(EngineDaemonMain.bootstrapCommand(app))
                        if (_script.value.running != true) ensureWatchScriptStartedQuietly()
                    } finally {
                        _script.update { it.copy(busy = false) }
                    }
                }
                refreshPermissions()
                _message.value = "Đã kết nối Engine nội bộ (UID 2000) trong RAM!"
                return@launch
            }
            val ok = BuiltInWirelessAdb.connectAndBootstrapDaemon(
                context = app,
                allowAutoEnableWifiAdb = true,
                forceReconnect = true,
            )
            if (ok && _script.value.running != true) {
                scriptMutex.withLock {
                    _script.update { it.copy(busy = true) }
                    try {
                        ensureWatchScriptStartedQuietly()
                    } finally {
                        _script.update { it.copy(busy = false) }
                    }
                }
            }
            refreshPermissions()
            if (ok) {
                _message.value = "Đã kết nối Engine nội bộ qua Gỡ lỗi không dây!"
            } else {
                BuiltInWirelessAdb.startPairingFlow(app)
                Intents.openWirelessDebuggingSettings(app)
                _message.value = if (BuiltInWirelessAdb.isPaired(app)) {
                    "Hãy gạt bật Gỡ lỗi không dây (hoặc bấm Cho phép mạng Wi-Fi này) — app sẽ tự nối và quay lại ngay."
                } else {
                    "Mở Gỡ lỗi không dây → Ghép nối thiết bị bằng mã ghép nối, rồi nhập 6 số vào thanh thông báo."
                }
            }
        }
    }

    /** Mở ứng dụng Shizuku hoặc xin quyền Shizuku (dự phòng ổn định cho Engine nội bộ). */
    fun connectOrOpenShizuku() {
        val shizukuRawRunning = runCatching { !Shizuku.isPreV11() && Shizuku.pingBinder() }.getOrDefault(false)
        val shizukuRawGranted = shizukuRawRunning && runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (shizukuRawGranted) {
            if (settingsRepository.state.value.shellBackend == ShellBackend.BUILTIN) {
                settingsRepository.setShellBackend(ShellBackend.AUTO)
            }
            refreshPermissions()
            _message.value = "Shizuku đã cấp quyền & sẵn sàng chạy lệnh!"
            return
        }
        if (shizukuRawRunning) {
            if (settingsRepository.state.value.shellBackend == ShellBackend.BUILTIN) {
                settingsRepository.setShellBackend(ShellBackend.AUTO)
            }
            runCatching { Shizuku.requestPermission(SHIZUKU_REQUEST_CODE) }
                .onFailure { _message.value = "Không gửi được yêu cầu quyền Shizuku: ${it.message}" }
            return
        }
        Intents.openShizuku(app)
        _message.value = if (_permissions.value.shizukuAppInstalled) {
            "Hãy mở Shizuku → bấm Start (Gỡ lỗi không dây), sau đó quay lại AI Key Bridge."
        } else {
            "Hãy cài đặt ứng dụng Shizuku, bấm Start rồi quay lại AI Key Bridge."
        }
    }

    fun startWirelessPairing() {
        BuiltInWirelessAdb.startPairingFlow(app)
        Intents.openWirelessDebuggingSettings(app)
        _message.value = "Mở Gỡ lỗi không dây → Ghép nối thiết bị bằng mã ghép nối, rồi nhập 6 số vào thanh thông báo."
    }

    fun stopWirelessPairing() {
        BuiltInWirelessAdb.stopPairingFlow(app)
    }

    fun submitWirelessPairingCode(code: String) {
        BuiltInWirelessAdb.submitPairingCode(app, code) { ok, msg ->
            viewModelScope.launch {
                if (ok && _script.value.running != true) {
                    ensureWatchScriptStartedQuietly()
                }
                refreshPermissions()
                _message.value = msg
            }
        }
    }

    /** Script còn trong nhóm tiến trình của adbd (như Android 16) thì neo giữ adbd qua adb_wifi_enabled=1. */
    private suspend fun logScriptCgroup(pid: String): Boolean? {
        val result = shell.exec(WatchScript.cgroupCommand(pid))
        if (!result.ok || result.stdout.isBlank()) {
            Diagnostics.warn("script", "Không đọc được cgroup của script (pid $pid): ${result.output}")
            return null
        }
        val groups = WatchScript.processGroups(result.stdout)
        return if (groups.isEmpty()) {
            Diagnostics.success("script", "Script đã ra nhóm gốc · tắt Gỡ lỗi không làm script dừng.")
            true
        } else {
            Diagnostics.info(
                "script",
                "Script đang chạy trong nhóm ${groups.joinToString()}.",
            )
            false
        }
    }

    fun stopScript() {
        if (_script.value.busy) return
        scriptManuallyStopped = true
        WifiAutoReconnectJob.cancelAll(app)
        refreshPermissions()
        val hasShell = _permissions.value.shizukuGranted
        val canLockFromApp = PermissionsReader.hasWriteSecureSettings(app)
        if (!hasShell && !canLockFromApp) {
            _message.value = "Cần Shizuku hoặc Engine nội bộ để tắt script. Hoặc khởi động lại máy."
            return
        }
        viewModelScope.launch {
            scriptMutex.withLock {
                _script.update { it.copy(busy = true) }
                try {
                    if (hasShell) {
                        shell.exec(WatchScript.stopCommand())
                        shell.exec(EngineDaemonMain.LOCK_ALL_DEBUG_CMD)
                    }
                    // Luôn hạ cả adb_wifi_enabled=0 qua WRITE_SECURE_SETTINGS để VNeID không bắt sống sau khi Tắt Script.
                    PermissionsReader.lockAllDebugFromApp(app)
                    runCatching {
                        scriptEventLog?.parentFile?.let {
                            File(it, WatchScript.ENABLED_FILE).writeText("")
                            File(it, WatchScript.ALIVE_FILE).writeText("")
                            File(it, EngineBinderProvider.ALIVE_FILE).delete()
                        }
                    }
                    settingsRepository.setScriptStartedAt(0)
                    delay(300)
                    val stillRunning = if (ShizukuShell.isEngineOrShizukuReady(app)) {
                        shell.exec(WatchScript.statusCommand()).stdout.isNotBlank()
                    } else {
                        false
                    }
                    _script.value = ScriptStatus(running = stillRunning, busy = false)
                    refreshPermissions()
                    val allOff = !_permissions.value.devOptionsEnabled &&
                        !_permissions.value.adbEnabled &&
                        !_permissions.value.adbWifiEnabled
                    Diagnostics.info("script", "Đã tắt script nền (allDebugOff=$allOff).")
                    _message.value = if (allOff) {
                        "Đã tắt Script nền & tắt sạch cả 3 khóa Gỡ lỗi (an toàn VNeID & Ngân hàng)."
                    } else {
                        "Đã tắt Script nền."
                    }
                } finally {
                    _script.update { it.copy(busy = false) }
                }
            }
        }
    }

    /**
     * Chế độ Ngân hàng / VNeID (1 chạm): tắt sạch cả 3 khóa `adb_enabled=0`, `adb_wifi_enabled=0`,
     * `development_settings_enabled=0` (và dừng Script nền nếu bị khóa cgroup theo adbd trên Android 15/16).
     */
    fun enableBankMode() {
        if (_script.value.busy) return
        scriptManuallyStopped = true
        WifiAutoReconnectJob.cancelAll(app)
        refreshPermissions()
        val hasShell = _permissions.value.shizukuGranted
        val canLockFromApp = PermissionsReader.hasWriteSecureSettings(app)
        if (!hasShell && !canLockFromApp) {
            Intents.openDeveloperSettings(app)
            _message.value = "Hãy tắt Gỡ lỗi không dây và công tắc Tùy chọn nhà phát triển để vào VNeID."
            return
        }
        viewModelScope.launch {
            scriptMutex.withLock {
                _script.update { it.copy(busy = true) }
                try {
                    if (hasShell) {
                        shell.exec(WatchScript.stopCommand())
                        shell.exec(EngineDaemonMain.LOCK_ALL_DEBUG_CMD)
                    }
                    PermissionsReader.lockAllDebugFromApp(app)
                    runCatching {
                        scriptEventLog?.parentFile?.let {
                            File(it, WatchScript.ENABLED_FILE).writeText("")
                            File(it, WatchScript.ALIVE_FILE).writeText("")
                            File(it, EngineBinderProvider.ALIVE_FILE).delete()
                        }
                    }
                    settingsRepository.setScriptStartedAt(0)
                    delay(300)
                    _script.value = ScriptStatus(running = false, busy = false)
                    refreshPermissions()
                    val allOff = !_permissions.value.devOptionsEnabled &&
                        !_permissions.value.adbEnabled &&
                        !_permissions.value.adbWifiEnabled
                    if (allOff) {
                        Diagnostics.success("security", "Chế độ VNeID: đã tắt sạch adb_enabled, adb_wifi_enabled và development_settings_enabled.")
                        _message.value = "Đã tắt sạch cả 3 khóa Gỡ lỗi! Dùng VNeID & Ngân hàng thoải mái — xong bấm Bật Script để chạy lại."
                    } else {
                        Intents.openDeveloperSettings(app)
                        _message.value = "Chưa tắt được hết Gỡ lỗi không dây — hãy gạt tắt trong Tùy chọn nhà phát triển."
                    }
                } finally {
                    _script.update { it.copy(busy = false) }
                }
            }
        }
    }
    private val scriptMutex: Mutex get() = WatchScript.lifecycleMutex
    private var checkScriptJob: Job? = null
    private var logSnifferJob: Job? = null
    private var vivoQueryJob: Job? = null
    private val vivoQueryRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val autoStartingScript = java.util.concurrent.atomic.AtomicBoolean(false)
    private val autoConnectingWifiAdb = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastAutoConnectAtMs = 0L
    @Volatile
    private var scriptUpdatedThisProcess = false
    @Volatile
    private var scriptManuallyStopped = false
    private var exporting = false

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        viewModelScope.launch { refreshPermissions() }
    }
    private val binderDead = Shizuku.OnBinderDeadListener {
        viewModelScope.launch { refreshPermissions() }
    }
    private val engineListener: () -> Unit = {
        viewModelScope.launch { refreshPermissions() }
    }

    init {
        Diagnostics.init(app)
        AttemptLog.init(app)
        BuiltInWirelessAdb.init(app)
        refreshPermissions()
        EngineBinderProvider.addListener(engineListener)
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceived) }
        runCatching { Shizuku.addBinderDeadListener(binderDead) }

        viewModelScope.launch {
            while (true) {
                delay(30_000)
                importScriptEvents()
            }
        }

        viewModelScope.launch {
            config.collect { active ->
                refreshPermissions()
                val current = _setup.value
                val ids = active.provisioning.map { it.id }
                if (!current.running && !current.restoring && current.steps.map { it.id } != ids) {
                    _setup.value = SetupUiState.from(active.provisioning, active.restore)
                }
            }
        }
    }

    fun refreshPermissions() {
        importScriptEvents()
        val active = config.value
        val currentSettings = settingsRepository.state.value
        val snap = PermissionsReader.read(
            context = app,
            settings = currentSettings,
            targetPackages = active.target.packages,
            assistantRequired = false,
            nativeAssistantPackages = active.profile.assistantPackages,
        )
        _permissions.value = snap
        if (!snap.shizukuGranted && !_script.value.busy) {
            _script.update { it.copy(running = scriptAlive(), pid = "", detachedFromAdbd = null) }
        }
        if (!scriptManuallyStopped &&
            currentSettings.usageMode == UsageMode.SCRIPT &&
            currentSettings.redirectEnabled
        ) {
            WifiAutoReconnectJob.ensureScheduled(app)
        }
        val nowMs = System.currentTimeMillis()
        if (!snap.shizukuGranted &&
            !scriptManuallyStopped &&
            currentSettings.usageMode == UsageMode.SCRIPT &&
            currentSettings.redirectEnabled &&
            currentSettings.shellBackend != ShellBackend.SHIZUKU &&
            !_setup.value.running &&
            !_script.value.busy &&
            !exporting &&
            !BuiltInWirelessAdb.state.value.connecting &&
            nowMs - lastAutoConnectAtMs >= 15_000L &&
            BuiltInWirelessAdb.canAutoEnableWifiAdb(app) &&
            autoConnectingWifiAdb.compareAndSet(false, true)
        ) {
            lastAutoConnectAtMs = nowMs
            viewModelScope.launch {
                try {
                    val ok = BuiltInWirelessAdb.connectAndBootstrapDaemon(
                        context = app,
                        allowAutoEnableWifiAdb = true,
                        forceReconnect = true,
                    )
                    if (ok) {
                        _script.update { it.copy(running = null) }
                        refreshPermissions()
                    }
                } finally {
                    autoConnectingWifiAdb.set(false)
                }
            }
        }
        if (snap.shizukuGranted &&
            !scriptManuallyStopped &&
            currentSettings.usageMode == UsageMode.SCRIPT &&
            currentSettings.redirectEnabled &&
            !_setup.value.running &&
            !_script.value.busy &&
            !exporting &&
            (!scriptUpdatedThisProcess || _script.value.running != true) &&
            autoStartingScript.compareAndSet(false, true)
        ) {
            viewModelScope.launch {
                try {
                    if (!snap.shizukuPermissionGranted &&
                        !EngineBinderProvider.probeDaemonAlive(app, timeoutMs = 1_200L)
                    ) {
                        refreshPermissions()
                        return@launch
                    }
                    scriptMutex.withLock {
                        if (scriptManuallyStopped || settingsRepository.state.value.usageMode != UsageMode.SCRIPT) {
                            return@withLock
                        }
                        if (!scriptUpdatedThisProcess || !EngineBinderProvider.isAlive(app)) {
                            shell.exec(EngineDaemonMain.bootstrapCommand(app))
                        }
                        if (!scriptUpdatedThisProcess) {
                            ensureWatchScriptStartedQuietly()
                        } else {
                            val status = shell.exec(WatchScript.statusCommand())
                            val running = status.stdout.isNotBlank()
                            if (running) {
                                val pid = status.stdout.trim().lineSequence().firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
                                _script.update { it.copy(running = true, pid = pid) }
                            } else {
                                ensureWatchScriptStartedQuietly()
                            }
                        }
                    }
                } finally {
                    autoStartingScript.set(false)
                }
            }
        }
        if (snap.shizukuGranted && !_setup.value.running && !_script.value.busy && !exporting &&
            PermissionsReader.shouldQueryVivoShell() &&
            vivoQueryRunning.compareAndSet(false, true)
        ) {
            vivoQueryJob = viewModelScope.launch {
                try {
                    delay(650)
                    if (_setup.value.running || _script.value.busy || exporting || !_permissions.value.shizukuGranted) {
                        return@launch
                    }
                    val res = shell.exec(PermissionsReader.VIVO_QUERY_CMD)
                    if (res.ok && PermissionsReader.updateFromVivoShell(app, res.stdout)) {
                        val latestActive = config.value
                        _permissions.value = PermissionsReader.read(
                            context = app,
                            settings = settingsRepository.state.value,
                            targetPackages = latestActive.target.packages,
                            assistantRequired = false,
                            nativeAssistantPackages = latestActive.profile.assistantPackages,
                        )
                    }
                } finally {
                    vivoQueryRunning.set(false)
                }
            }
        }
    }

    fun markOnboardingDone() {
        settingsRepository.setOnboardingDone(true)
        settingsRepository.setOnboardingStep(0)
    }

    fun setOnboardingStep(step: Int) {
        if (settingsRepository.state.value.onboardingStep != step) settingsRepository.setOnboardingStep(step)
    }

    /**
     * Lệnh khởi động Engine nội bộ (UID 2000) qua ADB cho máy này — bọc base64 để copy dán lên PowerShell/Terminal
     * không bị vỡ dấu nháy kép hay bị shell máy tính tự bung biến `$`.
     */
    val shizukuStartCommand: String
        get() {
            val b64 = Base64.getEncoder().encodeToString(
                EngineDaemonMain.bootstrapCommand(app).toByteArray(Charsets.UTF_8),
            )
            return "adb shell \"echo $b64 | base64 -d | sh\""
        }

    fun setAutoMic(value: Boolean) {
        settingsRepository.setAutoMic(value)
        val cur = settingsRepository.state.value
        val bothOverridden = cur.voiceAction != ActionMode.DEFAULT && cur.buttonAction != ActionMode.DEFAULT
        val label = if (bothOverridden) {
            "Đã ${if (value) "bật" else "tắt"} Tự động bật Micro (lưu ý: Khẩu lệnh & Nút cứng đang đặt chế độ riêng)"
        } else {
            "Tự động bật Micro: ${if (value) "BẬT" else "TẮT"}"
        }
        syncRunningScriptIfNeeded(announce = label)
    }

    fun setLockScreen(value: Boolean) = settingsRepository.setLockScreen(value)

    fun setRedirectEnabled(value: Boolean) {
        if (value) scriptManuallyStopped = false
        settingsRepository.setRedirectEnabled(value)
        if (value) refreshPermissions()
    }

    fun setDedupe(value: Boolean) = settingsRepository.setDedupe(value)

    fun setThemeMode(mode: ThemeMode) = settingsRepository.setThemeMode(mode)

    fun setShellBackend(backend: ShellBackend) {
        settingsRepository.setShellBackend(backend)
        refreshPermissions()
        _message.value = "Công cụ chạy lệnh: ${backend.label}."
    }

    fun setVoiceAction(mode: ActionMode) {
        settingsRepository.setVoiceAction(mode)
        syncRunningScriptIfNeeded(announce = "Khẩu lệnh: ${mode.title}")
    }

    fun setButtonAction(mode: ActionMode) {
        settingsRepository.setButtonAction(mode)
        syncRunningScriptIfNeeded(announce = "Nút cứng: ${mode.title}")
    }

    fun setShortcutAction(mode: ActionMode) {
        settingsRepository.setShortcutAction(mode)
        _message.value = "Lối tắt Gọi AI: ${mode.title}."
    }

    fun setManualAutostart(value: Boolean) {
        settingsRepository.setManualAutostart(value)
        refreshPermissions()
    }

    fun selectProfile(id: String?, announce: Boolean = true) {
        settingsRepository.setProfileOverride(id)
        if (!announce) return
        val name = when (id) {
            null -> "tự nhận diện"
            OemProfile.GENERIC_ID -> "hãng khác"
            else -> catalog.profile(id)?.displayName ?: id
        }
        _message.value = "Đã chuyển profile: $name. Chạy lại Kích hoạt nếu đổi hãng."
    }

    fun selectTarget(id: String) {
        settingsRepository.setTarget(id)
        PermissionsReader.applyAssistantSecureSettingsFromApp(app, id)
        syncRunningScriptIfNeeded()
    }

    private fun syncRunningScriptIfNeeded(announce: String? = null) {
        viewModelScope.launch {
            scriptMutex.withLock {
                val currentSettings = settingsRepository.state.value
                if (scriptManuallyStopped || currentSettings.usageMode != UsageMode.SCRIPT || !currentSettings.redirectEnabled) {
                    if (announce != null) _message.value = announce
                    return@withLock
                }
                val content = scriptContent()
                if (content == null) {
                    if (announce != null) _message.value = announce
                    return@withLock
                }
                if (!_permissions.value.shizukuGranted && currentSettings.shellBackend != ShellBackend.SHIZUKU) {
                    // Engine có thể vừa chết sau khi adbd restart: chủ động tự nối lại trước khi cập nhật script.
                    BuiltInWirelessAdb.connectAndBootstrapDaemon(app, allowAutoEnableWifiAdb = true)
                    refreshPermissions()
                }
                if (_permissions.value.shizukuGranted || ShizukuShell.isEngineOrShizukuReady(app)) {
                    EngineBinderProvider.ensureSharedFilesOwnedByApp(app)
                    val install = shell.exec(WatchScript.installCommand(content))
                    if (install.ok) {
                        shell.exec(WatchScript.stopCommand())
                        shell.exec(WatchScript.startCommand())
                        delay(350)
                        val status = shell.exec(WatchScript.statusCommand())
                        val running = status.stdout.isNotBlank()
                        val pid = status.stdout.trim().lineSequence().firstOrNull()?.trim()?.substringBefore(' ').orEmpty()
                        _script.update { it.copy(running = running, pid = pid) }
                        if (running) {
                            scriptUpdatedThisProcess = true
                            settingsRepository.setScriptStartedAt(System.currentTimeMillis())
                        }
                        Diagnostics.info("script", "Đã tự cập nhật Script nền theo tùy chọn mới.")
                        if (announce != null) {
                            _message.value = "$announce · đã cập nhật Script nền."
                        }
                        return@withLock
                    }
                }
                refreshPermissions()
                _message.value = if (announce != null) {
                    "$announce — chưa cập nhật được Script (cần kết nối lại Engine/Shizuku ở Trang chủ)."
                } else {
                    "Đã lưu cài đặt nhưng chưa cập nhật được Script — hãy kết nối lại Engine/Shizuku."
                }
            }
        }
    }

    fun selectCustomTarget(entry: AppEntry) {
        settingsRepository.setTarget(AssistantTarget.CUSTOM, entry.packageName, entry.label)
        syncRunningScriptIfNeeded(announce = "Đích mới: ${entry.label}.")
    }

    fun nudgeDismissDelay(deltaMs: Long) {
        val next = (config.value.dismissDelayMs + deltaMs)
            .coerceIn(ConfigResolver.MIN_DISMISS_DELAY, ConfigResolver.MAX_DISMISS_DELAY)
        settingsRepository.setDismissDelay(next)
        syncRunningScriptIfNeeded()
    }

    fun nudgeMicTimeout(deltaMs: Long) {
        val next = (config.value.micTimeoutMs + deltaMs)
            .coerceIn(ConfigResolver.MIN_MIC_TIMEOUT, ConfigResolver.MAX_MIC_TIMEOUT)
        settingsRepository.setMicTimeout(next)
    }

    fun resetTuning() {
        settingsRepository.setDismissDelay(null)
        settingsRepository.setMicTimeout(null)
        syncRunningScriptIfNeeded(announce = "Đã trả độ trễ về mặc định của profile.")
    }

    fun loadApps() {
        if (_apps.value != null) return
        viewModelScope.launch {
            _apps.value = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
                    .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                    .filter { (pkg, _) -> pkg != app.packageName }
                    .distinctBy { it.first }
                    .map { (pkg, label) -> AppEntry(pkg, label) }
                    .sortedBy { it.label.lowercase() }
            }
        }
    }

    fun startSniffer() {
        refreshPermissions()
        if (!_permissions.value.shizukuGranted && (!_permissions.value.accessibility || !serviceConnected.value)) {
            _message.value = "Cần cấp quyền Shizuku trước khi dò cửa sổ."
            return
        }
        snifferJob?.cancel()
        Sniffer.start(SNIFF_WINDOW_MS)
        Diagnostics.info("sniff", "Bắt đầu dò cửa sổ trong ${SNIFF_WINDOW_MS / 1000}s.")
        snifferJob = viewModelScope.launch {
            if (_permissions.value.shizukuGranted) {
                shell.exec("logcat -b events -c")
                while (isActive && Sniffer.isActive) {
                    delay(800)
                    val res = shell.exec("logcat -b events -d")
                    parseShizukuEventWindows(res.stdout)
                }
            } else {
                delay(SNIFF_WINDOW_MS)
            }
            if (isActive) Sniffer.stop()
            Diagnostics.info("sniff", "Dò xong · ${Sniffer.state.value.candidates.size} cửa sổ.")
        }
    }

    private fun parseShizukuEventWindows(stdout: String) {
        val slashRegex = Regex("([a-zA-Z0-9_.]+)/([a-zA-Z0-9_.\$]+)")
        val focusRegex = Regex("Focus entering [^ ]+ ([^ )\\]]+)")
        for (line in stdout.lineSequence()) {
            slashRegex.findAll(line).forEach { m ->
                val pkg = m.groupValues[1]
                val cls = m.groupValues[2].let { if (it.startsWith(".")) pkg + it else it }
                Sniffer.observe(pkg, cls, app.packageName)
            }
            focusRegex.find(line)?.let { m ->
                val token = m.groupValues[1].trim()
                if ('/' !in token && token.isNotBlank() && !token.startsWith("0x")) {
                    val pkg = config.value.profile.assistantPackages.firstOrNull() ?: "event.window"
                    Sniffer.observe(pkg, token, app.packageName)
                }
            }
        }
    }

    fun stopSniffer() {
        snifferJob?.cancel()
        Sniffer.stop()
    }

    fun saveTrigger(candidate: Sniffer.Candidate) {
        settingsRepository.addCustomTrigger(CustomTrigger(candidate.packageName, candidate.className))
        Diagnostics.success("sniff", "Lưu trigger ${candidate.packageName}/${candidate.className}")
        syncRunningScriptIfNeeded(announce = "Đã lưu cửa sổ vào Script nền.")
    }

    fun removeTrigger(trigger: CustomTrigger) {
        settingsRepository.removeCustomTrigger(trigger)
        syncRunningScriptIfNeeded()
    }

    fun setUsageMode(mode: UsageMode, announce: Boolean = true) {
        settingsRepository.setUsageMode(mode)
        if (mode == UsageMode.ONE_TIME) {
            val hadShell = _permissions.value.shizukuGranted
            if (hadShell) {
                stopScript()
            } else {
                scriptManuallyStopped = true
                WifiAutoReconnectJob.cancelAll(app)
            }
            if (announce) {
                _message.value = if (hadShell) {
                    "Đã chuyển sang Chỉ dùng lối tắt và tắt Script nền."
                } else {
                    "Đã chuyển sang Chỉ dùng lối tắt (nếu script đang chạy, cần kết nối Engine/Shizuku để dừng)."
                }
            }
            return
        }
        if (mode == UsageMode.SCRIPT) {
            scriptManuallyStopped = false
            settingsRepository.setRedirectEnabled(true)
        }
        refreshPermissions()
        if (announce) {
            _message.value = when (mode) {
                UsageMode.ONE_TIME -> "Đã chuyển sang Chỉ dùng lối tắt — không chạy Script nền."
                UsageMode.SCRIPT -> "Đã chuyển sang Script nền — tự động khởi chạy lại script."
                UsageMode.FULL -> "Đã chuyển sang Đầy đủ — cần bật Trợ năng."
            }
        }
    }

    fun setHardwareMode(mode: HardwareMode) {
        if (settingsRepository.state.value.hardwareMode != mode) {
            _message.value = if (mode == HardwareMode.LOGCAT) "Nút cứng: chế độ B (đọc event log)." else "Nút cứng: chế độ A (bắt cửa sổ)."
        }
        settingsRepository.setHardwareMode(mode)
        refreshPermissions()
        LogStatus.permissionChanged()
    }

    /** Cấp READ_LOGS cho chính app bằng shell của Shizuku (pm grant). */
    fun grantReadLogs() {
        refreshPermissions()
        if (_permissions.value.readLogs) {
            LogStatus.permissionChanged()
            _message.value = "Đã có quyền READ_LOGS."
            return
        }
        if (!_permissions.value.shizukuGranted) {
            _message.value = "Cần Shizuku để tự cấp. Hoặc chạy trên máy tính: $readLogsCommand"
            return
        }
        viewModelScope.launch {
            val result = shell.exec("pm grant ${app.packageName} android.permission.READ_LOGS")
            refreshPermissions()
            LogStatus.permissionChanged()
            val ok = _permissions.value.readLogs
            Diagnostics.log(
                if (ok) Diagnostics.Level.SUCCESS else Diagnostics.Level.ERROR,
                "logcat",
                if (ok) "Đã cấp READ_LOGS qua Shizuku." else "pm grant READ_LOGS lỗi: ${result.output}",
            )
            _message.value = if (ok) {
                "Đã cấp READ_LOGS. Nếu Android hỏi quyền truy cập log, chọn Cho phép."
            } else {
                "Không cấp được READ_LOGS: ${result.output.ifBlank { "lệnh trả về ${result.exitCode}" }}"
            }
        }
    }

    fun startLogSniffer() {
        refreshPermissions()
        when {
            !_permissions.value.shizukuGranted && !_permissions.value.readLogs ->
                _message.value = "Cần cấp quyền Shizuku hoặc READ_LOGS trước khi dò log."
            else -> {
                logSnifferJob?.cancel()
                LogSniffer.start(SNIFF_WINDOW_MS)
                Diagnostics.info("sniff", "Bắt đầu dò event log trong ${SNIFF_WINDOW_MS / 1000}s.")
                logSnifferJob = viewModelScope.launch {
                    if (_permissions.value.shizukuGranted) {
                        LogStatus.set(com.aikeybridge.service.LogAccess.SYSTEM)
                        shell.exec("logcat -b main -b system -b events -c")
                        while (isActive && LogSniffer.isActive) {
                            delay(900)
                            val res = shell.exec("logcat -v brief -b main -b system -b events -d -t 300")
                            res.stdout.lineSequence().forEach(LogSniffer::observe)
                        }
                    } else {
                        delay(SNIFF_WINDOW_MS)
                    }
                    if (isActive) LogSniffer.stop()
                }
            }
        }
    }

    fun stopLogSniffer() {
        logSnifferJob?.cancel()
        LogSniffer.stop()
    }

    fun saveLogPattern(line: LogSniffer.Line) {
        settingsRepository.addLogPattern(line.key)
        Diagnostics.success("sniff", "Lưu mẫu log: ${line.key}")
        _message.value = "Đã lưu mẫu log vào Script nền. Bấm Bật lại script để áp dụng."
    }

    fun removeLogPattern(pattern: String) {
        settingsRepository.removeLogPattern(pattern)
    }

    fun requestShizukuPermission() {
        val backend = settingsRepository.state.value.shellBackend
        val snapshot = _permissions.value
        if (backend == ShellBackend.SHIZUKU) {
            connectOrOpenShizuku()
            return
        }
        if (backend == ShellBackend.BUILTIN) {
            if (snapshot.engineDaemonRunning) {
                _message.value = "Engine nội bộ (UID 2000) đã kết nối sẵn sàng!"
            } else {
                connectBuiltInEngine()
            }
            return
        }
        if (snapshot.shizukuBinderAlive && !snapshot.shizukuPermissionGranted) {
            connectOrOpenShizuku()
            return
        }
        if (snapshot.shizukuPermissionGranted || snapshot.engineDaemonRunning) {
            _message.value = when {
                snapshot.shizukuPermissionGranted && snapshot.engineDaemonRunning ->
                    "Cả Shizuku và Engine nội bộ đều đã sẵn sàng!"
                snapshot.shizukuPermissionGranted ->
                    "Shizuku đã cấp quyền & sẵn sàng!"
                else ->
                    "Engine nội bộ (UID 2000) đã kết nối sẵn sàng!"
            }
            return
        }
        connectBuiltInEngine()
    }

    fun onShizukuPermissionResult(granted: Boolean) {
        if (granted) {
            scriptManuallyStopped = false
            settingsRepository.setRedirectEnabled(true)
            refreshPermissions()
            _message.value = "Đã cấp quyền Shizuku & sẵn sàng chạy ${_setup.value.steps.size} lệnh."
        } else {
            refreshPermissions()
            _message.value = "Bạn đã từ chối quyền Shizuku."
        }
    }

    fun runProvisioning() {
        if (_setup.value.running) return
        scriptManuallyStopped = false
        settingsRepository.setRedirectEnabled(true)
        vivoQueryJob?.cancel()
        val active = config.value
        if (active.provisioning.isEmpty()) {
            settingsRepository.setProvisionedFingerprint(device.fingerprint)
            _message.value = "${active.target.displayName} không cần lệnh shell nào."
            return
        }

        viewModelScope.launch {
            _setup.value = SetupUiState.from(active.provisioning, active.restore).copy(running = true)
            if (!_permissions.value.shizukuGranted) {
                val backend = settingsRepository.state.value.shellBackend
                if (backend == ShellBackend.SHIZUKU) {
                    _setup.update { it.copy(running = false) }
                    connectOrOpenShizuku()
                    return@launch
                }
                BuiltInWirelessAdb.connectAndBootstrapDaemon(app)
                refreshPermissions()
                if (!_permissions.value.shizukuGranted) {
                    _setup.update { it.copy(running = false) }
                    _message.value = "Chưa kết nối được Engine hoặc Shizuku. Hãy ghép nối 6 số Gỡ lỗi không dây hoặc bật ứng dụng Shizuku."
                    return@launch
                }
            }
            shell.exec(EngineDaemonMain.bootstrapCommand(app))
            ensureAppPrivileges(active.target.id)
            Diagnostics.info("setup", "Bắt đầu chạy ${active.provisioning.size} lệnh · ${active.flowLabel}.")

            val report = Provisioner(shell, active.provisioning, active.restore).runProvisioning { step, phase, detail ->
                _setup.update { state ->
                    state.copy(
                        steps = state.steps.map { item ->
                            if (item.id == step.id) item.copy(status = phase.toStatus(), message = detail) else item
                        },
                    )
                }
            }

            _setup.update { it.copy(running = false, provisioningReport = report) }
            Diagnostics.log(
                if (report.ok) Diagnostics.Level.SUCCESS else Diagnostics.Level.WARN,
                "setup",
                "Kết quả ${report.passed}/${report.total} bước.",
            )
            if (report.passed > 0) settingsRepository.setProvisionedFingerprint(device.fingerprint)
            if (_script.value.running != true) {
                ensureWatchScriptStartedQuietly()
            }
            refreshPermissions()
            _message.value = if (report.ok) {
                "Đã xác minh đủ ${report.total} bước. Gọi ${active.profile.assistantName} để thử."
            } else {
                "Còn ${report.total - report.passed} bước chưa hoàn tất — xem chi tiết."
            }
        }
    }

    fun restoreDefaults() {
        if (_setup.value.restoring) return
        if (!_permissions.value.shizukuGranted) {
            _message.value = "Cần cấp quyền Shizuku hoặc Engine nội bộ trước khi khôi phục."
            return
        }
        scriptManuallyStopped = true
        WifiAutoReconnectJob.cancelAll(app)
        vivoQueryJob?.cancel()
        val active = config.value

        viewModelScope.launch {
            scriptMutex.withLock {
                _setup.update { state ->
                    state.copy(
                        restoring = true,
                        restoreReport = null,
                        restoreSteps = state.restoreSteps.map { it.copy(status = StepStatus.PENDING, message = "") },
                    )
                }
                Diagnostics.info("restore", "Bắt đầu khôi phục mặc định.")
                shell.exec(WatchScript.stopCommand())
                settingsRepository.setScriptStartedAt(0)
                _script.update { it.copy(running = false, pid = "") }

                val report: ProvisionReport =
                    Provisioner(shell, active.provisioning, active.restore).runRestore { step, phase, detail ->
                        _setup.update { state ->
                            state.copy(
                                restoreSteps = state.restoreSteps.map { item ->
                                    if (item.id == step.id) item.copy(status = phase.toStatus(), message = detail) else item
                                },
                            )
                        }
                    }

                _setup.update { it.copy(restoring = false, restoreReport = report) }
                settingsRepository.setRedirectEnabled(false)
                settingsRepository.setProvisionedFingerprint(null)
                refreshPermissions()
                _message.value = if (report.ok) {
                    "Đã khôi phục. Chọn lại ${active.profile.assistantName} trong cài đặt trợ lý."
                } else {
                    "Khôi phục xong một phần — kiểm tra các bước lỗi trong nhật ký."
                }
            }
        }
    }

    /** Đọc lại quyền + so fingerprint ROM với lần kích hoạt gần nhất. */
    fun checkRom() {
        runDiagnostics(announce = false)
        settingsRepository.setLastRomCheck(System.currentTimeMillis())
        val saved = settingsRepository.state.value.provisionedFingerprint
        val snapshot = _permissions.value
        _message.value = when {
            saved == null -> "Chưa kích hoạt lần nào trên máy này."
            saved != device.fingerprint -> "ROM đã cập nhật từ lần kích hoạt trước — nên chạy lại Kích hoạt & vá lỗi."
            !snapshot.assistantDefault -> "ROM không đổi, nhưng trợ lý mặc định đã bị đặt lại. Chạy lại kích hoạt."
            else -> "ROM không đổi, cấu hình vẫn còn."
        }
    }

    fun runDiagnostics(announce: Boolean = true) {
        refreshPermissions()
        val snapshot = _permissions.value
        val active = config.value
        Diagnostics.info(
            "diag",
            "Thiết bị: ${device.manufacturer} ${device.model} · Android ${device.androidRelease} (API ${device.sdk})",
        )
        Diagnostics.info(
            "diag",
            "Profile: ${active.profile.id}${if (active.manualProfile) " (chọn tay)" else ""} · đích ${active.target.id}",
        )
        Diagnostics.log(
            if (snapshot.accessibility) Diagnostics.Level.SUCCESS else Diagnostics.Level.ERROR,
            "diag",
            "Trợ năng: ${if (snapshot.accessibility) "đã bật" else "chưa bật"}",
        )
        if (active.target.shellKeyevent != null) {
            Diagnostics.info(
                "diag",
                "Lớp phủ nổi: ${when {
                    !snapshot.assistantDefault -> "tắt (Google chưa là trợ lý mặc định) · dùng app"
                    !snapshot.shizukuGranted -> "tắt (chưa có Shizuku) · dùng app"
                    else -> "bật"
                }}",
            )
        }
        Diagnostics.info(
            "diag",
            "Nút cứng: chế độ ${if (settings.value.hardwareMode == HardwareMode.LOGCAT) "B (event log)" else "A (cửa sổ)"}" +
                " · READ_LOGS ${if (snapshot.readLogs) "đã cấp" else "chưa cấp"}",
        )
        Diagnostics.log(
            if (snapshot.nativeAssistantInstalled || active.profile.isGeneric) Diagnostics.Level.INFO else Diagnostics.Level.WARN,
            "diag",
            "Trợ lý gốc (${active.profile.assistantName}): ${if (snapshot.nativeAssistantInstalled) "có trên máy" else "không thấy gói"}",
        )
        Diagnostics.log(
            if (snapshot.batteryUnrestricted) Diagnostics.Level.SUCCESS else Diagnostics.Level.WARN,
            "diag",
            "Pin: ${if (snapshot.batteryUnrestricted) "không bị tối ưu" else "đang bị tối ưu"}",
        )
        Diagnostics.log(
            if (snapshot.shizukuGranted) Diagnostics.Level.SUCCESS else Diagnostics.Level.INFO,
            "diag",
            "Shizuku: ${when {
                snapshot.shizukuGranted -> "đã cấp quyền"
                snapshot.shizukuRunning -> "đang chạy, chưa cấp quyền"
                snapshot.shizukuInstalled -> "đã cài, chưa chạy"
                else -> "chưa cài"
            }}",
        )
        Diagnostics.log(
            if (snapshot.targetInstalled) Diagnostics.Level.SUCCESS else Diagnostics.Level.ERROR,
            "diag",
            "${active.target.displayName}: ${if (snapshot.targetInstalled) "đã cài" else "chưa cài"}",
        )
        if (announce) _message.value = "Đã chạy chẩn đoán và ghi vào nhật ký."
    }

    fun exportLogs() {
        if (exporting) return
        exporting = true
        refreshPermissions()
        val snapshot = _permissions.value
        _message.value = if (snapshot.shizukuGranted) {
            "Đang gom log hệ thống qua Shizuku…"
        } else {
            "Đang đóng gói log chẩn đoán…"
        }
        viewModelScope.launch {
            try {
                val report = if (snapshot.shizukuGranted) {
                    runCatching { collectShellReport() }.getOrNull()
                } else {
                    null
                }
                val file = withContext(Dispatchers.IO) {
                    Diagnostics.export(
                        context = app,
                        device = device,
                        config = config.value,
                        settings = settings.value,
                        permissions = snapshot,
                        shellReport = report,
                    )
                }
                _exportFile.value = file
            } catch (throwable: Throwable) {
                Diagnostics.error("export", "Xuất log lỗi: ${throwable.message ?: throwable}")
                _message.value = "Không tạo được file log: ${throwable.message ?: throwable.javaClass.simpleName}"
            } finally {
                exporting = false
            }
        }
    }

    /** Trạng thái hệ thống và logcat toàn máy, đọc bằng quyền shell của Shizuku. */
    private suspend fun collectShellReport(): Diagnostics.ShellReport {
        val probe = shell.exec("id")
        if (probe.exitCode == -1) {
            Diagnostics.warn("export", "Bỏ qua log hệ thống vì Shizuku lỗi: ${probe.output}")
            return Diagnostics.ShellReport(
                sections = listOf("Shizuku shell" to "Không chạy được lệnh qua Shizuku: ${probe.output}"),
                logcatGz = null,
                logcatText = null,
            )
        }
        val pkg = app.packageName
        val active = config.value
        val commands = buildList {
            add("Trợ năng" to "settings get secure accessibility_enabled; settings get secure enabled_accessibility_services")
            add("Trợ lý mặc định" to "settings get secure assistant; settings get secure voice_interaction_service; cmd role get-role-holders android.app.role.ASSISTANT")
            add("Gói $pkg" to "dumpsys package $pkg | grep -E 'versionName|lastUpdateTime|stopped=|enabled=|READ_LOGS|WRITE_SECURE'")
            add("Appops $pkg" to "cmd appops get $pkg")
            add("Whitelist pin" to "dumpsys deviceidle whitelist | grep -iE '$pkg|vivo.agent|copilot|googlequicksearchbox|bard'")
            add("Tiến trình liên quan" to "ps -A -o PID,USER,NAME | grep -iE 'aikeybridge|shizuku|vivo.agent|copilot|bard|googlequicksearch'")
            add(
                "Gỡ lỗi" to "echo dev=\$(settings get global development_settings_enabled) " +
                    "adb=\$(settings get global adb_enabled) adb_wifi=\$(settings get global adb_wifi_enabled) " +
                    "adbd=\$(getprop init.svc.adbd)",
            )
            // Tiến trình còn trong nhóm uid_X/pid_Y của adbd sẽ chết khi tắt Gỡ lỗi.
            add(
                "Cgroup script nền / Shizuku" to "ps -A -o PID,ARGS | grep -E '[a]kb-gemini.sh|[s]hizuku_server' | " +
                    "while read pid rest; do echo \"== \$pid \$rest\"; cat /proc/\$pid/cgroup; done; " +
                    "ls -l ${WatchScript.ESCAPE_CGROUPS.split(' ').joinToString(" ") { "$it/cgroup.procs" }}",
            )
            add("Shell & adbd" to "ps -A -o PID,PPID,USER,LABEL,ARGS | grep -E '^ *[0-9]+ +[0-9]+ +shell |[a]dbd'; " +
                "for p in \$(pidof adbd); do echo \"== adbd \$p\"; cat /proc/\$p/cgroup 2>&1; done")
            add("Hệ thống shell" to "id; getenforce; uname -a; toybox --version; echo '-- cgroup của shell service'; cat /proc/self/cgroup")
            add("Cây cgroup" to "mount | grep cgroup; ls -ld /sys/fs/cgroup/uid_0 /sys/fs/cgroup/uid_2000 2>&1")
            add("File script" to "ls -l /data/local/tmp; echo '-- ${WatchScript.PATH}'; cat ${WatchScript.PATH}")
            add("dumpsys adb" to "dumpsys adb")
            add("Nguồn / màn hình" to "dumpsys power | grep -E 'mWakefulness=|mIsPowered=|mBatteryLevel=|mDeviceIdleMode='")
            add("Cửa sổ trợ lý đang mở" to "dumpsys window windows | grep -iE 'Window\\{.*(copilot|vivo.agent|bard|googlequicksearchbox)'")
            add("Exit-info Shizuku" to "dumpsys activity exit-info moe.shizuku.privileged.api | head -80")
            active.profile.assistantPackages.forEach { native ->
                add("Exit-info $native" to "dumpsys activity exit-info $native | head -60")
            }
            add("Deviceidle whitelist" to "dumpsys deviceidle whitelist")
            active.provisioning.forEach { add("Kiểm tra: ${it.title}" to it.verify) }
            add("dumpsys accessibility" to "dumpsys accessibility")
            add("getprop" to "getprop")
            // Bỏ các khoá định danh (android_id, tên máy, địa chỉ Bluetooth, token, tài khoản).
            listOf("global", "secure", "system").forEach { ns ->
                add("settings $ns" to "settings list $ns | grep -viE '$SETTINGS_PRIVATE'")
            }
        }
        val sections = mutableListOf<Pair<String, String>>()
        for ((title, command) in commands) {
            val result = shell.exec(command)
            sections += title to "$ $command\n${result.output.ifBlank { "(trống, exit ${result.exitCode})" }}"
            if (result.exitCode == -1) break
        }
        // Log toàn máy ~2MB vượt giới hạn binder, nên nén gzip + base64 bên shell rồi giải nén ở đây.
        val buffers = "-b main -b system -b crash -b events"
        val gz = shell.exec("logcat -d -v threadtime $buffers | gzip -c | base64 -w 0")
        val logcatGz = if (gz.ok) runCatching { android.util.Base64.decode(gz.stdout.trim(), android.util.Base64.DEFAULT) }.getOrNull()?.takeIf { it.isNotEmpty() } else null
        val logcatText = if (logcatGz == null && gz.exitCode != -1) {
            shell.exec("logcat -d -v threadtime $buffers -t 3000").takeIf { it.ok }?.stdout
        } else {
            null
        }
        return Diagnostics.ShellReport(sections, logcatGz, logcatText)
    }

    fun consumeExport() {
        _exportFile.value = null
    }

    fun clearLogs() {
        Diagnostics.clear()
        _message.value = "Đã xoá nhật ký và lịch sử lượt chạy trên máy."
    }

    fun showMessage(text: String) {
        _message.value = text
    }

    fun consumeMessage() {
        _message.value = null
    }

    override fun onCleared() {
        EngineBinderProvider.removeListener(engineListener)
        runCatching { Shizuku.removeBinderReceivedListener(binderReceived) }
        runCatching { Shizuku.removeBinderDeadListener(binderDead) }
        Sniffer.stop()
        LogSniffer.stop()
        shell.close()
        super.onCleared()
    }

    private fun StepPhase.toStatus(): StepStatus = when (this) {
        StepPhase.RUNNING -> StepStatus.RUNNING
        StepPhase.OK -> StepStatus.OK
        StepPhase.FAILED -> StepStatus.FAILED
    }

    companion object {
        const val SHIZUKU_REQUEST_CODE = 2311
        const val ALIVE_GRACE_S = 15

        /** Ngưỡng tối đa cho file nhịp sống `script-alive` (chu kỳ 30s, chịu Doze tới 75s). */
        const val SCRIPT_ALIVE_MAX_AGE_MS = 75_000L

        internal fun isScriptHeartbeatFresh(
            modifiedMs: Long,
            nowMs: Long,
            bootAtMs: Long,
            maxAgeMs: Long = SCRIPT_ALIVE_MAX_AGE_MS,
        ): Boolean = modifiedMs >= bootAtMs && (nowMs - modifiedMs) <= maxAgeMs
        const val SNIFF_WINDOW_MS = 8_000L
        /**
         * KEYCODE_ASSIST, như giữ nút nguồn: lớp phủ Gemini kèm ảnh chụp màn hình nên khoanh tròn để hỏi được.
         * 231 (VOICE_ASSIST) bật Micro ngay nhưng không khoanh được, chạm màn hình là lớp phủ tắt.
         */
        const val GEMINI_ASSIST_KEY = 219

        /** Ước lượng thời gian script gọi trợ lý (không đo được từ trong script). */
        const val SCRIPT_FLOW_MS = 600L

        /** Khoá settings mang định danh người dùng/máy — không đưa vào log xuất. */
        const val SETTINGS_PRIVATE = "android_id|bluetooth_address|bluetooth_name|device_name|token|account|ssid|password|email|phone|imei|serial"
    }
}
