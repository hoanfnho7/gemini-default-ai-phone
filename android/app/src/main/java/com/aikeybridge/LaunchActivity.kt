package com.aikeybridge

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.aikeybridge.data.ActionMode
import com.aikeybridge.data.ConfigSource
import com.aikeybridge.data.PermissionsReader
import com.aikeybridge.diagnostics.Attempt
import com.aikeybridge.diagnostics.AttemptLog
import com.aikeybridge.diagnostics.Diagnostics
import com.aikeybridge.model.AssistantTarget
import com.aikeybridge.service.AssistOverlay
import com.aikeybridge.service.AssistantLauncher

/**
 * Lối tắt "Gọi AI" / "Circle to Search" & các nút nhanh trên Trung tâm điều khiển (Control Center).
 */
class LaunchActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingRun = Runnable {
        if (!isFinishing && !isDestroyed) {
            executeAndFinish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)
        scheduleExecution(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        scheduleExecution(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(pendingRun)
        super.onDestroy()
    }

    private fun scheduleExecution(currentIntent: android.content.Intent?) {
        mainHandler.removeCallbacks(pendingRun)
        // Tránh gọi SearchManager.launchAssist + finish() ngay trong onCreate() khi cửa sổ vừa khởi tạo:
        // trên Android 16 OriginOS sẽ làm AssistDataRequester treo đúng 3000ms chờ AssistStructure từ Activity đang tắt.
        val requestedDelay = currentIntent?.getLongExtra(EXTRA_DELAY_MS, 0L)?.coerceIn(0L, 1500L) ?: 0L
        val effectiveDelay = if (requestedDelay > 0L) requestedDelay else 80L
        mainHandler.postDelayed(pendingRun, effectiveDelay)
    }

    private fun executeAndFinish() {
        val extraCustomApp = intent?.getBooleanExtra(EXTRA_CUSTOM_APP, false) == true
        val extraTargetId = intent?.getStringExtra(EXTRA_TARGET_ID)
        val extraMode = intent?.getStringExtra(EXTRA_ACTION_MODE)
            ?.let { name -> ActionMode.entries.firstOrNull { it.name == name } }
            ?: if (intent?.action == ACTION_CTS) ActionMode.GOOGLE_CTS else null
        val fromScript = intent?.getBooleanExtra(EXTRA_FROM_SCRIPT, false) == true
        val source = runCatching { ConfigSource(this) }.getOrNull()
        val config = runCatching { source?.current() }.getOrNull()
        val explicitTarget = extraTargetId?.let { id -> source?.catalog?.target(id) }
        val mode = extraMode ?: config?.shortcutAction ?: ActionMode.DEFAULT

        Diagnostics.init(this)
        AttemptLog.init(this)
        val startedAt = SystemClock.elapsedRealtime()
        val autoMic = source?.settings?.state?.value?.autoMic ?: true
        val (outcome, flowName) = if (extraCustomApp) {
            val settings = source?.settings?.state?.value
            val customPkg = settings?.customTargetPackage?.takeIf { it.isNotBlank() }
            val customLabel = settings?.customTargetLabel?.takeIf { it.isNotBlank() } ?: customPkg ?: "Ứng dụng khác"
            if (customPkg != null) {
                val res = AssistantLauncher.launchPackage(this, customPkg, customLabel)
                res to customLabel
            } else if (config != null && !config.target.overlayNeedsDefaultAssistant) {
                val res = AssistantLauncher.launch(this, config.target)
                res to config.target.displayName
            } else {
                val assist = AssistOverlay.launchGemini(this, wantMic = autoMic)
                assist to "Ứng dụng khác"
            }
        } else if (explicitTarget != null) {
            val res = if (explicitTarget.overlayNeedsDefaultAssistant) {
                if (explicitTarget.id == AssistantTarget.GOOGLE_CTS) {
                    AssistOverlay.launchCircleToSearch(this)
                } else {
                    AssistOverlay.launchGemini(this, wantMic = autoMic)
                }
            } else {
                AssistantLauncher.launch(this, explicitTarget)
            }
            res to explicitTarget.displayName
        } else {
            when (mode) {
                ActionMode.GOOGLE_CTS -> {
                    PermissionsReader.applyAssistantSecureSettingsFromApp(this, "google_cts")
                    val cts = AssistOverlay.launchCircleToSearch(this)
                    val res = if (cts.ok) cts else AssistOverlay.launchGemini(this, wantMic = false)
                    res to "Google · Circle to Search"
                }
                ActionMode.GOOGLE_APP -> {
                    val appRes = AssistantLauncher.launchPackage(this, AssistantLauncher.GOOGLE_PACKAGE, "Google")
                    appRes to "Google"
                }
                ActionMode.GEMINI_SCREEN -> {
                    PermissionsReader.applyAssistantSecureSettingsFromApp(this, "gemini")
                    val assist = AssistOverlay.launchGemini(this, wantMic = false)
                    assist to "Gemini · Hỏi màn hình"
                }
                ActionMode.GEMINI_VOICE -> {
                    // Luôn mở đúng lớp phủ Gemini, không fallback mở app toàn màn hình.
                    PermissionsReader.applyAssistantSecureSettingsFromApp(this, "gemini")
                    val assist = AssistOverlay.launchGemini(this, wantMic = true)
                    assist to "Gemini"
                }
                ActionMode.DEFAULT -> {
                    val targetId = config?.target?.id ?: "gemini"
                    PermissionsReader.applyAssistantSecureSettingsFromApp(this, targetId)
                    if (config == null) {
                        val assist = AssistOverlay.launchGemini(this, wantMic = autoMic)
                        assist to "Gemini"
                    } else if (config.target.id == AssistantTarget.GOOGLE_CTS) {
                        val cts = AssistOverlay.launchCircleToSearch(this)
                        val res = if (cts.ok) cts else AssistOverlay.launchGemini(this, wantMic = false)
                        res to config.target.displayName
                    } else if (!config.target.overlayNeedsDefaultAssistant) {
                        val res = AssistantLauncher.launch(this, config.target)
                        res to config.target.displayName
                    } else {
                        val assist = AssistOverlay.launchGemini(this, wantMic = autoMic)
                        assist to config.target.displayName
                    }
                }
            }
        }
        Diagnostics.log(
            if (outcome.ok) Diagnostics.Level.SUCCESS else Diagnostics.Level.ERROR,
            "shortcut",
            "Gọi AI ($flowName): ${outcome.detail}",
        )
        if (!outcome.ok && !fromScript) {
            Toast.makeText(
                applicationContext,
                "Không mở được lớp phủ $flowName (${outcome.detail})",
                Toast.LENGTH_SHORT,
            ).show()
        }
        if (!fromScript) {
            AttemptLog.record(
                Attempt(
                    at = System.currentTimeMillis(),
                    flow = "Lối tắt → $flowName",
                    ok = outcome.ok,
                    durationMs = SystemClock.elapsedRealtime() - startedAt,
                    detail = outcome.detail,
                ),
            )
        }
        finish()
        disableTransitions()
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_ACTION_MODE = "action_mode"
        const val EXTRA_TARGET_ID = "target_id"
        const val EXTRA_CUSTOM_APP = "custom_app"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_FROM_SCRIPT = "from_script"
        const val ACTION_CTS = "com.aikeybridge.action.CTS"
    }
}
