package com.tradeos.ai.core.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs

/**
 * Runtime Tablet Hardware & OS Compatibility Inspector (Section 3 & Section 4).
 * Inspects actual Android version/API, processor ABIs, available memory, storage,
 * tablet display class, and OS battery/background optimization restrictions honestly.
 */
object DeviceCompatibilityInspector {

    data class TabletReport(
        val manufacturerAndModel: String,
        val androidRelease: String,
        val sdkInt: Int,
        val supportedAbis: List<String>,
        val totalRamMb: Long,
        val availableRamMb: Long,
        val freeStorageMb: Long,
        val smallestScreenWidthDp: Int,
        val isTabletLayoutClass: Boolean,
        val ignoringBatteryOptimizations: Boolean,
        val backgroundLimitationNote: String
    )

    fun inspect(context: Context): TabletReport {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val stat = StatFs(Environment.getDataDirectory().path)
        val freeBytes = stat.availableBlocksLong * stat.blockSizeLong

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val ignoringDoze = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        } else {
            true
        }

        val swDp = context.resources.configuration.smallestScreenWidthDp
        val note = if (ignoringDoze) {
            "Foreground service active; battery optimization exempted. Note: Device power-off, OS force-stop, or network outage will still pause monitoring."
        } else {
            "Android Doze/Battery Optimization is ACTIVE for TradeOS AI. While the visible Foreground Service runs during active sessions, OEM battery savers on older tablets may throttle background wakeups when unplugged."
        }

        return TabletReport(
            manufacturerAndModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidRelease = Build.VERSION.RELEASE ?: "Unknown",
            sdkInt = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS?.toList() ?: emptyList(),
            totalRamMb = memInfo.totalMem / (1024L * 1024L),
            availableRamMb = memInfo.availMem / (1024L * 1024L),
            freeStorageMb = freeBytes / (1024L * 1024L),
            smallestScreenWidthDp = swDp,
            isTabletLayoutClass = swDp >= 600,
            ignoringBatteryOptimizations = ignoringDoze,
            backgroundLimitationNote = note
        )
    }
}
