package dev.stefan.heckler.engine

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.provider.Settings
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import java.io.File

/** Collects device telemetry from public APIs and world-readable proc/sys files. Never root. */
class TelemetryCollector(private val ctx: Context) {

    private val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val batteryManager = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val keyguardManager = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val connectivityManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private var prevCpuTotal: LongArray? = null
    private var prevCpuIdle: LongArray? = null
    private var prevSelfTicks: Long = -1L
    private var prevSelfAt: Long = 0L
    private val coreCount: Int = Runtime.getRuntime().availableProcessors()

    private val thermalTempFiles: List<File> = try {
        val dir = File("/sys/class/thermal")
        (dir.listFiles { f -> f.name.startsWith("thermal_zone") } ?: emptyArray())
            .map { File(it, "temp") }
            .filter { it.canRead() }
    } catch (_: Exception) {
        emptyList()
    }

    private val coreMaxFreqKhz: LongArray = LongArray(coreCount) { i ->
        try {
            File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    fun peakCoreFreqKhz(): LongArray = coreMaxFreqKhz.copyOf()

    fun coreCount(): Int = coreCount

    fun coreMaxFreqsMhz(): List<Int> = coreMaxFreqKhz.map { (it / 1000L).toInt() }

    fun sample(
        seq: Int,
        tMs: Long,
        intensities: Map<String, Float>,
        captureState: String,
        audioGap: Boolean,
        dbfs: Float?
    ): TelemetrySample {
        val wall = System.currentTimeMillis()
        val monoNanos = SystemClock.elapsedRealtimeNanos()

        // --- CPU -------------------------------------------------------------------------
        val (rawCpuPct, rawPerCore) = readCpuUsage()
        val freqs = readCoreFreqsMhz()
        val freqLoad = freqLoadPct(freqs)
        val freqCore = perCoreFreqLoad(freqs)
        val cpuSource: String
        val cpuPct: Float
        val perCorePct: List<Float>
        if (rawCpuPct >= 0f && rawPerCore.isNotEmpty()) {
            cpuSource = "procstat"
            cpuPct = rawCpuPct
            perCorePct = rawPerCore
        } else {
            // /proc/stat is blocked for apps on newer Android builds: fall back to the readable
            // scaling_cur_freq ratio as an explicitly labelled approximation.
            cpuSource = "freq_estimate"
            cpuPct = -1f
            perCorePct = freqCore
        }
        val appCpuPct = readSelfCpuPct(wall)

        // --- memory ----------------------------------------------------------------------
        val mem = readMeminfo()
        val memInfo = ActivityManager.MemoryInfo()
        try {
            activityManager.getMemoryInfo(memInfo)
        } catch (_: Exception) {
        }
        val memTotal = mem["MemTotal"] ?: 0
        val memAvail = mem["MemAvailable"] ?: (memInfo.availMem / (1024 * 1024)).toInt()
        val swapTotal = mem["SwapTotal"] ?: 0
        val swapFree = mem["SwapFree"] ?: 0
        val swapUsed = (swapTotal - swapFree).coerceAtLeast(0)
        val memUsedPct = if (memTotal > 0) 100f * (memTotal - memAvail) / memTotal else 0f

        // --- storage ---------------------------------------------------------------------
        val storageFreeMb = try {
            val sf = StatFs(Paths.root(ctx).absolutePath)
            (sf.availableBytes / (1024 * 1024)).toInt()
        } catch (_: Exception) {
            -1
        }

        // --- battery / thermal -----------------------------------------------------------
        var tempC: Float? = null
        var batteryPct = -1
        var charging = false
        try {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null) {
                val t = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (t != Int.MIN_VALUE) tempC = t / 10f
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (level >= 0 && scale > 0) batteryPct = (level * 100) / scale
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            }
        } catch (_: Exception) {
        }
        if (batteryPct < 0) {
            try {
                batteryPct = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            } catch (_: Exception) {
            }
        }
        val thermalZoneMax = readThermalZones()
        val thermalStatus = try {
            powerManager.currentThermalStatus
        } catch (_: Exception) {
            0
        }

        // --- audio / screen --------------------------------------------------------------
        val musicActive = try {
            audioManager.isMusicActive
        } catch (_: Exception) {
            false
        }
        val route = readAudioRoute()
        val volume = try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            -1
        }
        val volumeMax = try {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Exception) {
            -1
        }
        val screenOn = try {
            powerManager.isInteractive
        } catch (_: Exception) {
            true
        }
        val keyguardLocked = try {
            keyguardManager.isKeyguardLocked
        } catch (_: Exception) {
            false
        }
        var wifiConnected = false
        var mobileConnected = false
        try {
            for (n in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(n) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifiConnected = true
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mobileConnected = true
            }
        } catch (_: Exception) {
        }
        val wifiActive = try {
            wifiManager.isWifiEnabled || wifiConnected
        } catch (_: Exception) {
            wifiConnected
        }
        val mobileDataActive = try {
            Settings.Global.getInt(ctx.contentResolver, "mobile_data", 0) != 0 || mobileConnected
        } catch (_: Exception) {
            mobileConnected
        }

        return TelemetrySample(
            seq = seq,
            tMs = tMs,
            wallMs = wall,
            monoNanos = monoNanos,
            cpuPct = cpuPct,
            perCorePct = perCorePct,
            coreFreqsMhz = freqs,
            appCpuPct = appCpuPct,
            freqLoadPct = freqLoad,
            cpuSource = cpuSource,
            memAvailableMb = memAvail,
            memTotalMb = memTotal,
            swapUsedMb = swapUsed,
            swapTotalMb = swapTotal,
            memUsedPct = memUsedPct,
            memLowMemory = memInfo.lowMemory,
            storageFreeMb = storageFreeMb,
            batteryTempC = tempC,
            batteryPct = batteryPct,
            batteryCharging = charging,
            thermalZoneMaxC = thermalZoneMax,
            thermalStatus = thermalStatus,
            audioMusicActive = musicActive,
            audioRoute = route,
            volumeMusic = volume,
            volumeMax = volumeMax,
            screenOn = screenOn,
            keyguardLocked = keyguardLocked,
            wifiActive = wifiActive,
            mobileDataActive = mobileDataActive,
            dbfs = dbfs,
            audioGap = audioGap,
            captureState = captureState,
            intensities = intensities,
            gpuGl = false,
            workers = 0,
            ioWriteMb = 0f,
            ioReadMb = 0f,
            netBytes = 0L,
            netErrors = 0,
            notifPosted = 0
        )
    }

    private fun readCpuUsage(): Pair<Float, List<Float>> {
        val lines = try {
            File("/proc/stat").readLines()
        } catch (_: Exception) {
            return Pair(-1f, emptyList())
        }
        val totals = ArrayList<Long>()
        val idles = ArrayList<Long>()
        for (line in lines) {
            if (!line.startsWith("cpu")) continue
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 5) continue
            if (parts[0] == "cpu") {
                // aggregate first
                var total = 0L
                var idle = 0L
                for (i in 1 until parts.size) {
                    val v = parts[i].toLongOrNull() ?: 0L
                    total += v
                    if (i == 4 || i == 5) idle += v // idle + iowait
                }
                totals.add(0, total)
                idles.add(0, idle)
            } else {
                var total = 0L
                var idle = 0L
                for (i in 1 until parts.size) {
                    val v = parts[i].toLongOrNull() ?: 0L
                    total += v
                    if (i == 4 || i == 5) idle += v
                }
                totals.add(total)
                idles.add(idle)
            }
        }
        if (totals.isEmpty()) return Pair(-1f, emptyList())
        val prevT = prevCpuTotal
        val prevI = prevCpuIdle
        prevCpuTotal = totals.toLongArray()
        prevCpuIdle = idles.toLongArray()
        if (prevT == null || prevI == null) {
            return Pair(0f, List(totals.size - 1) { 0f })
        }
        fun pct(idx: Int): Float {
            if (idx >= prevT.size || idx >= totals.size) return -1f
            val dt = totals[idx] - prevT[idx]
            val di = idles[idx] - prevI[idx]
            if (dt <= 0) return 0f
            return (100f * (dt - di) / dt).coerceIn(0f, 100f)
        }
        val perCore = (1 until totals.size).map { pct(it) }
        return Pair(pct(0), perCore)
    }

    private fun freqLoadPct(freqs: List<Int>): Float {
        var sum = 0f
        var n = 0
        for (i in freqs.indices) {
            if (i < coreMaxFreqKhz.size && coreMaxFreqKhz[i] > 0 && freqs[i] > 0) {
                sum += (100f * freqs[i] * 1000L / coreMaxFreqKhz[i]).coerceIn(0f, 100f)
                n++
            }
        }
        return if (n > 0) sum / n else 0f
    }

    private fun perCoreFreqLoad(freqs: List<Int>): List<Float> = freqs.mapIndexed { i, f ->
        if (i < coreMaxFreqKhz.size && coreMaxFreqKhz[i] > 0 && f > 0) (100f * f * 1000L / coreMaxFreqKhz[i]).coerceIn(0f, 100f) else 0f
    }

    /** heckler's own process cpu usage in % of one core (sum over all process threads) from /proc/self/stat. */
    private fun readSelfCpuPct(nowMs: Long): Float {
        return try {
            val stat = File("/proc/self/stat").readText()
            val close = stat.lastIndexOf(')')
            if (close < 0) return 0f
            val rest = stat.substring(close + 2).trim().split(Regex("\\s+"))
            if (rest.size < 13) return 0f
            val ticks = (rest[11].toLongOrNull() ?: 0L) + (rest[12].toLongOrNull() ?: 0L)
            val prevTicks = prevSelfTicks
            val prevAt = prevSelfAt
            prevSelfTicks = ticks
            prevSelfAt = nowMs
            if (prevTicks < 0L || prevAt <= 0L) return 0f
            val dt = nowMs - prevAt
            if (dt <= 0L) return 0f
            val dTicks = (ticks - prevTicks).coerceAtLeast(0L)
            // Android userspace clock ticks are 100 Hz
            (100f * dTicks / (dt / 1000f) / 100f).coerceIn(0f, 1600f)
        } catch (_: Exception) {
            0f
        }
    }

    private fun readCoreFreqsMhz(): List<Int> {
        val out = ArrayList<Int>(coreCount)
        for (i in 0 until coreCount) {
            val v = try {
                File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq").readText().trim().toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            }
            out.add((v / 1000L).toInt())
        }
        return out
    }

    private fun readMeminfo(): Map<String, Int> {
        val out = HashMap<String, Int>()
        try {
            File("/proc/meminfo").forEachLine { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx)
                    if (key == "MemTotal" || key == "MemAvailable" || key == "SwapTotal" || key == "SwapFree" || key == "MemFree" || key == "Cached") {
                        val kb = line.substring(idx + 1).trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L
                        out[key] = (kb / 1024L).toInt()
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (!out.containsKey("MemAvailable") && out.containsKey("MemFree")) {
            out["MemAvailable"] = (out["MemFree"] ?: 0) + (out["Cached"] ?: 0)
        }
        return out
    }

    private fun readThermalZones(): Float? {
        var max = Float.NaN
        for (f in thermalTempFiles) {
            try {
                val raw = f.readText().trim().toLongOrNull() ?: continue
                val c = if (raw > 1000L) raw / 1000f else raw.toFloat()
                if (c in 5f..150f) {
                    if (max.isNaN() || c > max) max = c
                }
            } catch (_: Exception) {
            }
        }
        return if (max.isNaN()) null else max
    }

    private fun readAudioRoute(): String {
        val names = LinkedHashSet<String>()
        try {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (d in devices) {
                val n = when (d.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "speaker"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired headphones"
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth a2dp"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth sco"
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth le headset"
                    AudioDeviceInfo.TYPE_BLE_SPEAKER -> "bluetooth le speaker"
                    AudioDeviceInfo.TYPE_USB_HEADSET -> "usb headset"
                    AudioDeviceInfo.TYPE_USB_DEVICE -> "usb audio"
                    AudioDeviceInfo.TYPE_HEARING_AID -> "hearing aid"
                    AudioDeviceInfo.TYPE_LINE_ANALOG -> "line out"
                    AudioDeviceInfo.TYPE_AUX_LINE -> "aux"
                    AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "hdmi"
                    else -> null
                }
                if (n != null) names.add(n)
            }
        } catch (_: Exception) {
        }
        if (names.isEmpty()) return "unknown"
        return names.joinToString("+")
    }
}
