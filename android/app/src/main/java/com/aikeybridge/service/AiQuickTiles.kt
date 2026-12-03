package com.aikeybridge.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.aikeybridge.LaunchActivity
import com.aikeybridge.R
import com.aikeybridge.data.ActionMode
import com.aikeybridge.data.SettingsRepository

/**
 * 2 nút nhanh (Quick Settings Tile) trên thanh Trung tâm điều khiển (Control Center):
 * Gemini và Google · Tìm kiếm màn hình (Circle to Search), tách biệt độc lập hoàn toàn.
 */
data class QuickTileSpec(
    val id: String,
    val label: String,
    val subtitle: String,
    val iconRes: Int,
    val serviceClass: Class<out TileService>,
)

object AiQuickTiles {

    val all: List<QuickTileSpec> = listOf(
        QuickTileSpec(
            id = "gemini",
            label = "Gemini",
            subtitle = "Mở nhanh lớp phủ Google Gemini",
            iconRes = R.drawable.lc_sparkles,
            serviceClass = GeminiTileService::class.java,
        ),
        QuickTileSpec(
            id = "google_cts",
            label = "Tìm kiếm màn hình",
            subtitle = "Google · Circle to Search (khoanh tròn & dịch màn hình)",
            iconRes = R.drawable.lc_scan_search,
            serviceClass = CtsTileService::class.java,
        ),
    )

    /** Luôn bật component để nút đã ghim trên Control Center không bao giờ bị biến thành nút chết. */
    fun ensureEnabled(context: Context) {
        val pm = context.packageManager
        for (spec in all) {
            val cn = ComponentName(context, spec.serviceClass)
            if (pm.getComponentEnabledSetting(cn) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                runCatching {
                    pm.setComponentEnabledSetting(
                        cn,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                }
            }
        }
    }

    /** Gọi hộp thoại hệ thống Android 13+ thêm thẳng nút lên Trung tâm điều khiển trong 1 chạm. */
    fun requestAddToControlCenter(context: Context, spec: QuickTileSpec) {
        ensureEnabled(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sbm = context.getSystemService(StatusBarManager::class.java)
            if (sbm != null) {
                runCatching {
                    sbm.requestAddTileService(
                        ComponentName(context, spec.serviceClass),
                        spec.label,
                        Icon.createWithResource(context, spec.iconRes),
                        context.mainExecutor,
                    ) { result ->
                        val msg = when (result) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                "Đã thêm nút “${spec.label}” lên Trung tâm điều khiển."
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                "Nút “${spec.label}” đã có sẵn trên Trung tâm điều khiển rồi."
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> null
                            else -> "Hãy kéo Trung tâm điều khiển xuống → bấm Sửa để thêm nút “${spec.label}”."
                        }
                        if (msg != null) {
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                    return
                }
            }
        }
        Toast.makeText(
            context,
            "Kéo Trung tâm điều khiển xuống → bấm Sửa để kéo nút “${spec.label}” lên.",
            Toast.LENGTH_LONG,
        ).show()
    }
}

abstract class BaseAiTileService : TileService() {

    protected abstract fun buildLaunchIntent(): Intent
    protected abstract val requestCode: Int

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.let { tile ->
            tile.state = Tile.STATE_INACTIVE
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = buildLaunchIntent().apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pi)
        } else {
            startActivityAndCollapseLegacy(intent)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }
}

class GeminiTileService : BaseAiTileService() {
    override val requestCode = 4101
    override fun buildLaunchIntent(): Intent {
        val autoMic = runCatching { SettingsRepository(this).state.value.autoMic }.getOrDefault(true)
        val mode = if (autoMic) ActionMode.GEMINI_VOICE else ActionMode.GEMINI_SCREEN
        return Intent(this, LaunchActivity::class.java)
            .putExtra(LaunchActivity.EXTRA_ACTION_MODE, mode.name)
            .putExtra(LaunchActivity.EXTRA_DELAY_MS, 250L)
    }
}

class CtsTileService : BaseAiTileService() {
    override val requestCode = 4102
    override fun buildLaunchIntent(): Intent =
        Intent(this, LaunchActivity::class.java)
            .setAction(LaunchActivity.ACTION_CTS)
            .putExtra(LaunchActivity.EXTRA_ACTION_MODE, ActionMode.GOOGLE_CTS.name)
            // Chờ Control Center trượt đóng xong hẳn để Google chụp đúng màn hình ứng dụng bên dưới.
            .putExtra(LaunchActivity.EXTRA_DELAY_MS, 420L)
}
