package com.aikeybridge.shell

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.aikeybridge.data.ActionMode
import com.aikeybridge.data.ConfigSource
import com.aikeybridge.data.PermissionsReader
import com.aikeybridge.data.SettingsRepository
import com.aikeybridge.data.ShellBackend
import com.aikeybridge.data.UsageMode
import com.aikeybridge.diagnostics.Diagnostics
import com.aikeybridge.model.AssistantTarget
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class PendingWatchMode {
    WAIT_WIFI,
    WAIT_CELLULAR,
    DEFER_WAIT_CELLULAR,
}

/**
 * Tự động kết nối lại Engine nội bộ & khởi chạy Script nền ngay khi máy bắt lại Wi-Fi
 * (đi từ công ty về nhà qua 4G/5G rồi bắt Wi-Fi nhà, tắt/bật Wi-Fi, hoặc sau khi khởi động lại máy).
 *
 * Kiến trúc 3 tầng vượt bộ hãm nhiệt `vpt_thermal` của OriginOS 6 & lỗi tự hủy sau 5s của `PendingIntent`:
 * 1. **Tầng 1 (khi tiến trình app đang sống trong RAM)**: Một `ConnectivityManager.NetworkCallback`
 *    duy nhất trong tiến trình — Android KHÔNG BAO GIỜ tự hủy, bắt tức thì mọi sự kiện `onLost` /
 *    `onAvailable` của Wi-Fi (kể cả tắt/bật Wi-Fi không có 4G hay đổi SSID).
 * 2. **Tầng 2 (khi tiến trình bị ROM giết nền — Ping-Pong `PendingIntent` trên `ConnectivityService`)**:
 *    Android tự hủy `PendingIntent` network callback đúng 5s sau khi bắn (`onSendFinished`), nên TUYỆT ĐỐI
 *    không đăng ký `TRANSPORT_WIFI` khi đang có Wi-Fi. Thay vào đó:
 *    - Đang ở Wi-Fi (và 4G không còn linger) → gài `ACTION_CELLULAR_INTERNET` (chờ lúc rớt sang 4G/5G).
 *    - Vừa sang 4G/5G (hoặc đang không có Wi-Fi) → gài `ACTION_WIFI_CONNECTED` (chờ lúc bắt lại Wi-Fi).
 *    - Vừa bắt lại Wi-Fi → nối Engine + chạy Script nền, rồi hẹn `AlarmManager.setAndAllowWhileIdle` (+45s,
 *      qua ngưỡng 30s linger của 4G) để gài lại `ACTION_CELLULAR_INTERNET` cho chuyến đi tiếp theo.
 * 3. **Tầng 3 (sau reboot / dự phòng)**: `BootReconnectReceiver` + `JOB_ID_WIFI_PERIODIC`.
 */
class WifiAutoReconnectJob : JobService() {

    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val appCtx = applicationContext
        if (!shouldAutoReconnect(appCtx)) {
            cancelAll(appCtx)
            return false
        }
        registerProcessWifiCallback(appCtx)
        armPendingIntentForCurrentState(appCtx)

        activeJob?.cancel()
        activeJob = sharedScope.launch {
            try {
                handleWifiAvailable(appCtx, explicitNetHandle = 0L)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        return false
    }

    companion object {
        const val ACTION_WIFI_CONNECTED = "com.aikeybridge.action.WIFI_CONNECTED"
        const val ACTION_CELLULAR_INTERNET = "com.aikeybridge.action.CELLULAR_INTERNET"
        const val ACTION_ARM_CELLULAR_WATCH = "com.aikeybridge.action.ARM_CELLULAR_WATCH"

        private const val WIFI_CALLBACK_REQ_CODE = 21040
        private const val CELLULAR_CALLBACK_REQ_CODE = 21044
        private const val ARM_CELLULAR_ALARM_REQ_CODE = 21045

        private const val JOB_ID_ON_WIFI = 21041
        private const val JOB_ID_WAIT_CELLULAR_LEGACY = 21042
        private const val JOB_ID_WIFI_PERIODIC = 21043

        private const val PREFS_NAME = "akb_wifi_auto_reconnect"
        private const val KEY_LAST_NET_HANDLE = "last_attempt_net_handle"
        private const val KEY_LAST_ATTEMPT_MS = "last_attempt_ms"
        private const val KEY_AUTO_RECONNECT_ELIGIBLE = "auto_reconnect_eligible"
        private const val SAME_NET_COOLDOWN_MS = 12L * 60L * 60L * 1000L
        private const val CELLULAR_LINGER_DELAY_MS = 45_000L
        private const val GEMINI_ASSIST_KEY = 219

        internal val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val reconnectMutex = Mutex()
        private val processCallbackRegistered = AtomicBoolean(false)

        @Volatile
        private var armedPendingMode: PendingWatchMode? = null

        @Volatile
        private var sawWifiDisconnect = false

        @Volatile
        private var lastObservedWifiHandle = 0L

        @Volatile
        private var processCallbackAppCtx: Context? = null

        private val processWifiCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val appCtx = processCallbackAppCtx ?: return
                val handle = network.networkHandle
                if (handle == 0L) return
                val prevHandle = lastObservedWifiHandle
                lastObservedWifiHandle = handle
                val disconnectedBefore = sawWifiDisconnect
                sawWifiDisconnect = false

                // Nếu đây là Wi-Fi mới / vừa mất Wi-Fi trước đó / hoặc Engine đang chết -> tự nối lại ngay.
                val needsReconnect = disconnectedBefore ||
                    (prevHandle != 0L && prevHandle != handle) ||
                    !EngineBinderProvider.isAlive(appCtx)

                if (needsReconnect && shouldAutoReconnect(appCtx)) {
                    sharedScope.launch {
                        delay(900)
                        handleWifiAvailable(appCtx, explicitNetHandle = handle)
                        scheduleArmCellularWatch(appCtx, CELLULAR_LINGER_DELAY_MS)
                    }
                } else if (shouldAutoReconnect(appCtx)) {
                    armPendingIntentForCurrentState(appCtx)
                }
            }

            override fun onLost(network: Network) {
                val appCtx = processCallbackAppCtx ?: return
                sawWifiDisconnect = true
                if (network.networkHandle == lastObservedWifiHandle) {
                    lastObservedWifiHandle = 0L
                }
                resetAttemptGuard(appCtx)
                EngineBinderProvider.clearStaleAliveIfAdbdStopped(appCtx)
                if (shouldAutoReconnect(appCtx)) {
                    // Dự phòng trường hợp ROM giết tiến trình khi đang dùng 4G/tắt Wi-Fi.
                    armPendingIntentForCurrentState(appCtx, force = true)
                }
            }
        }

        internal fun isUserUnlocked(context: Context): Boolean = runCatching {
            context.applicationContext.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
        }.getOrDefault(true)

        private fun devicePrefs(context: Context): android.content.SharedPreferences {
            val deCtx = context.applicationContext.createDeviceProtectedStorageContext()
            return deCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }

        fun shouldAutoReconnect(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (!PermissionsReader.hasWriteSecureSettings(appCtx)) return false
            if (!isUserUnlocked(appCtx)) {
                // Direct Boot (BFU): chỉ đọc từ Device Protected Storage, không chạm CE storage tránh crash.
                return devicePrefs(appCtx).getBoolean(KEY_AUTO_RECONNECT_ELIGIBLE, false)
            }
            val settings = SettingsRepository(appCtx).state.value
            val eligible = settings.usageMode == UsageMode.SCRIPT &&
                settings.redirectEnabled &&
                settings.shellBackend != ShellBackend.SHIZUKU &&
                BuiltInWirelessAdb.isPaired(appCtx)
            devicePrefs(appCtx).edit().putBoolean(KEY_AUTO_RECONNECT_ELIGIBLE, eligible).apply()
            return eligible
        }

        /**
         * Đăng ký bộ theo dõi Wi-Fi 3 tầng (không spam `ConnectivityService` khi gọi lặp từ UI).
         */
        fun ensureScheduled(context: Context, forceArmOnWifi: Boolean = false) {
            val appCtx = context.applicationContext
            cancelLegacyJobs(appCtx)
            if (!shouldAutoReconnect(appCtx)) {
                cancelAll(appCtx)
                return
            }
            registerProcessWifiCallback(appCtx)
            armPendingIntentForCurrentState(appCtx, force = forceArmOnWifi)
            schedulePeriodicWifi(appCtx)
            if (forceArmOnWifi) {
                scheduleOnWifi(appCtx, minLatencyMs = 3_500L, replaceExisting = true)
            }
        }

        fun cancelAll(context: Context) {
            val appCtx = context.applicationContext
            unregisterProcessWifiCallback(appCtx)
            unregisterPendingNetworkCallbacks(appCtx)
            cancelArmCellularAlarm(appCtx)
            armedPendingMode = null
            val scheduler = appCtx.getSystemService(JobScheduler::class.java) ?: return
            runCatching {
                scheduler.cancel(JOB_ID_ON_WIFI)
                scheduler.cancel(JOB_ID_WAIT_CELLULAR_LEGACY)
                scheduler.cancel(JOB_ID_WIFI_PERIODIC)
            }
        }

        private fun cancelLegacyJobs(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            runCatching { scheduler.cancel(JOB_ID_WAIT_CELLULAR_LEGACY) }
        }

        /** Xóa dấu đã thử khi mất Wi-Fi, người dùng chủ động bật lại script hoặc kết nối thủ công. */
        fun resetAttemptGuard(context: Context) {
            devicePrefs(context)
                .edit()
                .remove(KEY_LAST_NET_HANDLE)
                .remove(KEY_LAST_ATTEMPT_MS)
                .apply()
        }

        internal suspend fun handleWifiAvailable(appCtx: Context, explicitNetHandle: Long) {
            reconnectMutex.withLock {
                if (!isUserUnlocked(appCtx)) return@withLock
                if (!shouldAutoReconnect(appCtx)) return@withLock
                if (!BuiltInWirelessAdb.canAutoEnableWifiAdb(appCtx)) return@withLock

                val netHandle = if (explicitNetHandle != 0L) explicitNetHandle else currentWifiNetworkHandle(appCtx)
                if (!shouldAttemptForNetwork(appCtx, netHandle)) return@withLock

                // Kiểm tra daemon có thật sự đang sống hay không (không tin mù file engine-alive cũ < 45s):
                // nếu cả adb_wifi_enabled lẫn adb_enabled đều bằng 0 trên Android 15/16 thì adbd chắc chắn đã tắt.
                val adbWifiOn = runCatching {
                    Settings.Global.getInt(appCtx.contentResolver, "adb_wifi_enabled", 0) == 1
                }.getOrDefault(false)
                val adbUsbOn = runCatching {
                    Settings.Global.getInt(appCtx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
                }.getOrDefault(false)

                val actuallyAlive = if (!adbWifiOn && !adbUsbOn) {
                    EngineBinderProvider.clearStaleAliveIfAdbdStopped(appCtx)
                    false
                } else {
                    EngineBinderProvider.probeDaemonAlive(appCtx, timeoutMs = 2_400L)
                }

                if (actuallyAlive) {
                    // Engine sống thật, nhưng vẫn kiểm tra xem akb-gemini.sh có đang chạy hay không.
                    val shell = ShizukuShell(appCtx)
                    val st = shell.exec(WatchScript.statusCommand())
                    if (st.stdout.isNotBlank()) {
                        recordAttemptForNetwork(appCtx, netHandle)
                        return@withLock
                    }
                    recordAttemptForNetwork(appCtx, netHandle)
                    Diagnostics.init(appCtx)
                    startWatchScriptFromBackground(appCtx)
                    EngineBinderProvider.notifyStateChanged()
                    return@withLock
                }

                recordAttemptForNetwork(appCtx, netHandle)
                Diagnostics.init(appCtx)
                Diagnostics.info("adb", "Phát hiện mạng Wi-Fi mới (handle=$netHandle) · đang tự kết nối lại Engine…")

                val connected = BuiltInWirelessAdb.connectAndBootstrapDaemon(
                    context = appCtx,
                    allowAutoEnableWifiAdb = true,
                    forceReconnect = true,
                )
                if (connected) {
                    startWatchScriptFromBackground(appCtx)
                    EngineBinderProvider.notifyStateChanged()
                } else {
                    Diagnostics.warn("adb", "Tự kết nối lại trên Wi-Fi mới chưa thành công (có thể mạng chưa được tin cậy).")
                }
            }
        }

        private suspend fun startWatchScriptFromBackground(appCtx: Context) {
            WatchScript.lifecycleMutex.withLock {
                val settingsRepo = SettingsRepository(appCtx)
                val settings = settingsRepo.state.value
                if (settings.usageMode != UsageMode.SCRIPT || !settings.redirectEnabled) return@withLock

                val source = ConfigSource(appCtx, settingsRepo)
                val script = buildScriptForContext(appCtx, source, settingsRepo) ?: return@withLock
                val active = source.current()
                val shell = ShizukuShell(appCtx)

                PermissionsReader.applyAssistantSecureSettingsFromApp(appCtx, active.target.id)
                EngineBinderProvider.ensureSharedFilesOwnedByApp(appCtx)
                shell.exec(EngineDaemonMain.bootstrapCommand(appCtx))

                val statusBefore = shell.exec(WatchScript.statusCommand())
                if (statusBefore.stdout.isNotBlank()) {
                    Diagnostics.info("adb", "Tự nối lại Engine khi vào Wi-Fi (Script nền vẫn đang chạy).")
                    return@withLock
                }

                val install = shell.exec(WatchScript.installCommand(script))
                if (!install.ok) {
                    Diagnostics.warn("adb", "Tự nối Wi-Fi xong nhưng ghi Script nền lỗi: ${install.output}")
                    return@withLock
                }
                shell.exec(WatchScript.stopCommand())
                shell.exec(WatchScript.startCommand())
                delay(500)
                val statusAfter = shell.exec(WatchScript.statusCommand())
                if (statusAfter.stdout.isNotBlank()) {
                    settingsRepo.setScriptStartedAt(System.currentTimeMillis())
                    Diagnostics.success("adb", "Đã tự động kết nối lại Engine & bật Script nền khi vào Wi-Fi.")
                }
            }
        }

        internal fun registerProcessWifiCallback(context: Context) {
            val appCtx = context.applicationContext
            processCallbackAppCtx = appCtx
            if (!processCallbackRegistered.compareAndSet(false, true)) return
            val cm = appCtx.getSystemService(ConnectivityManager::class.java) ?: run {
                processCallbackRegistered.set(false)
                return
            }
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            runCatching {
                cm.registerNetworkCallback(wifiReq, processWifiCallback)
            }.onFailure {
                processCallbackRegistered.set(false)
            }
        }

        private fun unregisterProcessWifiCallback(context: Context) {
            if (!processCallbackRegistered.compareAndSet(true, false)) return
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            runCatching { cm.unregisterNetworkCallback(processWifiCallback) }
        }

        internal fun decidePendingWatchMode(
            hasWifiInternet: Boolean,
            hasCellularInternet: Boolean,
        ): PendingWatchMode = when {
            !hasWifiInternet -> PendingWatchMode.WAIT_WIFI
            !hasCellularInternet -> PendingWatchMode.WAIT_CELLULAR
            else -> PendingWatchMode.DEFER_WAIT_CELLULAR
        }

        /**
         * Gài đúng 1 `PendingIntent` ngược với trạng thái mạng hiện tại để `ConnectivityService`
         * KHÔNG bắn ngay lập tức rồi tự hủy sau 5s.
         */
        internal fun armPendingIntentForCurrentState(context: Context, force: Boolean = false) {
            val appCtx = context.applicationContext
            if (!shouldAutoReconnect(appCtx)) {
                unregisterPendingNetworkCallbacks(appCtx)
                cancelArmCellularAlarm(appCtx)
                armedPendingMode = null
                return
            }
            val cm = appCtx.getSystemService(ConnectivityManager::class.java) ?: return
            val desired = decidePendingWatchMode(
                hasWifiInternet = hasActiveTransportWithInternet(cm, NetworkCapabilities.TRANSPORT_WIFI),
                hasCellularInternet = hasActiveTransportWithInternet(cm, NetworkCapabilities.TRANSPORT_CELLULAR),
            )
            if (!force && armedPendingMode == desired) return
            when (desired) {
                PendingWatchMode.WAIT_WIFI -> {
                    cancelArmCellularAlarm(appCtx)
                    unregisterCellularPendingCallback(appCtx)
                    val wifiReq = NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    runCatching { cm.registerNetworkCallback(wifiReq, wifiCallbackPendingIntent(appCtx)) }
                    armedPendingMode = PendingWatchMode.WAIT_WIFI
                }
                PendingWatchMode.WAIT_CELLULAR -> {
                    cancelArmCellularAlarm(appCtx)
                    unregisterWifiPendingCallback(appCtx)
                    val cellReq = NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    runCatching { cm.registerNetworkCallback(cellReq, cellularCallbackPendingIntent(appCtx)) }
                    armedPendingMode = PendingWatchMode.WAIT_CELLULAR
                }
                PendingWatchMode.DEFER_WAIT_CELLULAR -> {
                    // Cả Wi-Fi lẫn 4G đều đang tồn tại (thường do 4G đang linger 30s sau khi vừa bắt Wi-Fi).
                    // Chờ 45s rồi gài lại WAIT_CELLULAR để tránh kích hoạt giả ngay lập tức.
                    unregisterPendingNetworkCallbacks(appCtx)
                    scheduleArmCellularWatch(appCtx, CELLULAR_LINGER_DELAY_MS)
                    armedPendingMode = PendingWatchMode.DEFER_WAIT_CELLULAR
                }
            }
        }

        private fun hasActiveTransportWithInternet(cm: ConnectivityManager, transport: Int): Boolean =
            runCatching {
                @Suppress("DEPRECATION")
                val networks = cm.allNetworks
                networks.any { net ->
                    val caps = cm.getNetworkCapabilities(net) ?: return@any false
                    caps.hasTransport(transport) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
            }.getOrDefault(false)

        private fun wifiCallbackPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, WifiNetworkReceiver::class.java).setAction(ACTION_WIFI_CONNECTED)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            return PendingIntent.getBroadcast(context, WIFI_CALLBACK_REQ_CODE, intent, flags)
        }

        private fun cellularCallbackPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, WifiNetworkReceiver::class.java).setAction(ACTION_CELLULAR_INTERNET)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            return PendingIntent.getBroadcast(context, CELLULAR_CALLBACK_REQ_CODE, intent, flags)
        }

        private fun armCellularAlarmPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, WifiNetworkReceiver::class.java).setAction(ACTION_ARM_CELLULAR_WATCH)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, ARM_CELLULAR_ALARM_REQ_CODE, intent, flags)
        }

        internal fun scheduleArmCellularWatch(context: Context, delayMs: Long) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            val pi = armCellularAlarmPendingIntent(appCtx)
            runCatching {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }

        private fun cancelArmCellularAlarm(context: Context) {
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(AlarmManager::class.java) ?: return
            runCatching { am.cancel(armCellularAlarmPendingIntent(appCtx)) }
        }

        private fun unregisterWifiPendingCallback(context: Context) {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            runCatching { cm.unregisterNetworkCallback(wifiCallbackPendingIntent(context.applicationContext)) }
        }

        private fun unregisterCellularPendingCallback(context: Context) {
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            runCatching { cm.unregisterNetworkCallback(cellularCallbackPendingIntent(context.applicationContext)) }
        }

        private fun unregisterPendingNetworkCallbacks(context: Context) {
            unregisterWifiPendingCallback(context)
            unregisterCellularPendingCallback(context)
        }

        private fun scheduleOnWifi(context: Context, minLatencyMs: Long, replaceExisting: Boolean = false) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (!replaceExisting && scheduler.getPendingJob(JOB_ID_ON_WIFI) != null) return
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val info = JobInfo.Builder(JOB_ID_ON_WIFI, ComponentName(context, WifiAutoReconnectJob::class.java))
                .setRequiredNetwork(wifiReq)
                .setMinimumLatency(minLatencyMs)
                .setPersisted(true)
                .build()
            runCatching { scheduler.schedule(info) }
        }

        private fun schedulePeriodicWifi(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID_WIFI_PERIODIC) != null) return
            val wifiReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val info = JobInfo.Builder(JOB_ID_WIFI_PERIODIC, ComponentName(context, WifiAutoReconnectJob::class.java))
                .setRequiredNetwork(wifiReq)
                .setPeriodic(15L * 60L * 1000L)
                .setPersisted(true)
                .build()
            runCatching { scheduler.schedule(info) }
        }

        private fun currentWifiNetworkHandle(context: Context): Long = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return 0L
            val net = cm.activeNetwork
            if (net != null) {
                val caps = cm.getNetworkCapabilities(net)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    return net.networkHandle
                }
            }
            @Suppress("DEPRECATION")
            val wifiNet = cm.allNetworks.firstOrNull { candidate ->
                val caps = cm.getNetworkCapabilities(candidate) ?: return@firstOrNull false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
            wifiNet?.networkHandle ?: 0L
        }.getOrDefault(0L)

        internal fun shouldAttemptForHandle(
            currentHandle: Long,
            lastHandle: Long,
            lastAttemptMs: Long,
            nowMs: Long,
        ): Boolean {
            if (currentHandle == 0L) return false
            if (currentHandle != lastHandle) return true
            return nowMs - lastAttemptMs >= SAME_NET_COOLDOWN_MS
        }

        private fun shouldAttemptForNetwork(context: Context, currentHandle: Long): Boolean {
            val prefs = devicePrefs(context)
            val lastHandle = prefs.getLong(KEY_LAST_NET_HANDLE, 0L)
            val lastMs = prefs.getLong(KEY_LAST_ATTEMPT_MS, 0L)
            return shouldAttemptForHandle(currentHandle, lastHandle, lastMs, System.currentTimeMillis())
        }

        private fun recordAttemptForNetwork(context: Context, currentHandle: Long) {
            devicePrefs(context)
                .edit()
                .putLong(KEY_LAST_NET_HANDLE, currentHandle)
                .putLong(KEY_LAST_ATTEMPT_MS, System.currentTimeMillis())
                .apply()
        }

        /**
         * Dựng nội dung `WatchScript` giống hệt `AppViewModel.scriptContent()` để cả UI và job nền
         * luôn tạo ra cùng một script nhất quán.
         */
        fun buildScriptForContext(
            context: Context,
            source: ConfigSource = ConfigSource(context),
            settingsRepository: SettingsRepository = SettingsRepository(context),
        ): String? {
            val active = source.current()
            val watch = active.shellWatch ?: return null
            val log = context.getExternalFilesDir(null)?.let { File(it, "script-events.log").absolutePath } ?: "/dev/null"
            val isGeminiDefault = active.target.id == AssistantTarget.GEMINI
            val defaultCommand = when {
                isGeminiDefault || active.target.id == AssistantTarget.GOOGLE_CTS -> null
                active.target.id == AssistantTarget.CUSTOM -> {
                    val pkg = active.target.packages.firstOrNull()?.takeIf { it.matches(Regex("[a-zA-Z0-9_.]+")) }
                    if (pkg != null) "monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1" else null
                }
                else ->
                    "am start --user 0 -n com.aikeybridge/.LaunchActivity --es target_id ${active.target.id} --ez from_script true >/dev/null 2>&1"
            }
            val autoMic = settingsRepository.state.value.autoMic
            val needsMicCoord = autoMic ||
                active.voiceAction == ActionMode.GEMINI_VOICE ||
                active.buttonAction == ActionMode.GEMINI_VOICE
            val mic = if (needsMicCoord) {
                active.target.overlayMic ?: source.catalog.target(AssistantTarget.GEMINI)?.overlayMic
            } else {
                null
            }
            val overlayOwner = if (isGeminiDefault || active.target.id == AssistantTarget.GOOGLE_CTS) {
                "com.google.android.googlequicksearchbox"
            } else {
                mic?.owner
            }
            return WatchScript.content(
                watch = watch,
                keyevent = active.target.shellKeyevent ?: GEMINI_ASSIST_KEY,
                eventLog = log,
                dismissDelayMs = active.dismissDelayMs,
                mic = mic,
                voiceAction = active.voiceAction,
                buttonAction = active.buttonAction,
                defaultCommand = defaultCommand,
                defaultNeedsOverlayMic = isGeminiDefault && autoMic,
                overlayOwner = overlayOwner,
            )
        }
    }
}

/**
 * Nhận sự kiện Ping-Pong Wi-Fi / 4G từ `ConnectivityService` (vượt `vpt_thermal` của OriginOS 6)
 * để tự bật lại Gỡ lỗi không dây & khởi chạy lại Script nền ngay cả khi tiến trình app đã bị ROM giết nền.
 */
class WifiNetworkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        when (action) {
            WifiAutoReconnectJob.ACTION_CELLULAR_INTERNET -> {
                WifiAutoReconnectJob.registerProcessWifiCallback(appCtx)
                WifiAutoReconnectJob.resetAttemptGuard(appCtx)
                EngineBinderProvider.clearStaleAliveIfAdbdStopped(appCtx)
                // Máy vừa chuyển sang 4G/5G -> gài sẵn PendingIntent chờ Wi-Fi quay lại.
                WifiAutoReconnectJob.armPendingIntentForCurrentState(appCtx, force = true)
            }
            WifiAutoReconnectJob.ACTION_ARM_CELLULAR_WATCH -> {
                WifiAutoReconnectJob.registerProcessWifiCallback(appCtx)
                WifiAutoReconnectJob.armPendingIntentForCurrentState(appCtx, force = true)
            }
            WifiAutoReconnectJob.ACTION_WIFI_CONNECTED -> {
                WifiAutoReconnectJob.registerProcessWifiCallback(appCtx)
                val net: Network? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK, Network::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK)
                }
                val netHandle = net?.networkHandle ?: 0L
                val pendingResult = goAsync()
                WifiAutoReconnectJob.sharedScope.launch {
                    try {
                        // Chờ ngắn để interface Wi-Fi ổn định IP/mDNS sau khi hệ thống vừa báo có mạng.
                        delay(900)
                        WifiAutoReconnectJob.handleWifiAvailable(appCtx, explicitNetHandle = netHandle)
                        WifiAutoReconnectJob.scheduleArmCellularWatch(appCtx, 45_000L)
                    } finally {
                        runCatching { pendingResult.finish() }
                    }
                }
            }
        }
    }
}

/**
 * Lên lịch & đăng ký lại [WifiAutoReconnectJob] ngay sau khi khởi động lại máy (hỗ trợ Direct Boot / BFU)
 * hoặc cài đè bản APK mới.
 */
class BootReconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext
        when (action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                WifiAutoReconnectJob.resetAttemptGuard(appCtx)
                WifiAutoReconnectJob.ensureScheduled(appCtx, forceArmOnWifi = true)
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                WifiAutoReconnectJob.resetAttemptGuard(appCtx)
                WifiAutoReconnectJob.ensureScheduled(appCtx, forceArmOnWifi = true)
                if (WifiAutoReconnectJob.isUserUnlocked(appCtx) && WifiAutoReconnectJob.shouldAutoReconnect(appCtx)) {
                    val pendingResult = goAsync()
                    WifiAutoReconnectJob.sharedScope.launch {
                        try {
                            delay(1_200)
                            WifiAutoReconnectJob.handleWifiAvailable(appCtx, explicitNetHandle = 0L)
                        } finally {
                            runCatching { pendingResult.finish() }
                        }
                    }
                }
            }
        }
    }
}
