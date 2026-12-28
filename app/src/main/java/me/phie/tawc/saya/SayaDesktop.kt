package me.phie.tawc.saya

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.DBusMessage
import me.phie.tawc.notify.Variant
import me.phie.tawc.install.InstallationStore
import java.io.File
import java.util.concurrent.Executors

/**
 * What Chrome reads about the desktop, answered from Android on [SayaPortal]'s bus connection:
 * - UPower's DisplayDevice, the page's navigator.getBattery(), and the portal's PowerProfileMonitor,
 *   Android's battery saver as Chrome's (saya-chrome points Chrome's system bus at this bus);
 * - login1's PrepareForSleep, after [SayaPower] kept Chrome stopped a long time.
 * Not over D-Bus: Android's dark theme. Chrome takes the portal's color-scheme only through GTK,
 * which the rootfs leaves out (slim-rootfs.sh), so [DARK] tells saya-chrome to start it dark.
 */
internal object SayaDesktop {
    private const val TAG = "saya"
    private const val PATH = "/org/freedesktop/portal/desktop"
    private const val POWER_PROFILE = "org.freedesktop.portal.PowerProfileMonitor"
    private const val UPOWER = "org.freedesktop.UPower"
    private const val DEVICE = "org.freedesktop.UPower.Device"
    private const val DISPLAY_DEVICE = "/org/freedesktop/UPower/devices/DisplayDevice"
    private const val PROPERTIES = "org.freedesktop.DBus.Properties"
    private const val LOGIN1 = "org.freedesktop.login1"
    // in the rootfs; there while Android is dark
    private const val DARK = "tmp/saya-dark"

    private lateinit var app: Context
    @Volatile private var conn: DBusConnection? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "saya-desktop") }
    @Volatile private var battery = emptyMap<String, Variant>()
    private var saver = false

    fun init(context: Context) {
        app = context.applicationContext
        app.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(config: Configuration) = executor.execute { darkChanged(config) }
            @Deprecated("not used") override fun onLowMemory() {}
        })
        // sticky: the current state comes at once
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                    val now = battery(intent)
                    executor.execute { batteryChanged(now) }
                } else {
                    executor.execute { saverChanged() }
                }
            }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply { addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) })
        executor.execute { darkChanged(app.resources.configuration) }
    }

    /** Chrome's bus is up and this connection answers for it. */
    fun attach(c: DBusConnection) = executor.execute {
        conn = c
        saver = powerSaver()
        // DO_NOT_QUEUE: Chrome's system bus is this one; a real service would win
        for (name in listOf(UPOWER, LOGIN1)) {
            val r = runCatching { c.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(name, 4L))[0] }
            if (r.getOrNull() != 1L && r.getOrNull() != 4L) Log.w(TAG, "desktop: no $name: ${r.exceptionOrNull()?.message ?: r.getOrNull()}")
        }
    }

    /**
     * Chrome was stopped a long time and runs again: a suspend and a resume at once. Not while it is
     * stopped: on suspend Chrome closes every TCP connection, web push's too, until the resume.
     */
    fun slept() = executor.execute {
        val c = conn?.takeIf { it.isOpen } ?: return@execute
        runCatching {
            for (start in listOf(true, false)) c.signal("/org/freedesktop/login1", "$LOGIN1.Manager", "PrepareForSleep", "b", listOf(start))
            Log.i(TAG, "desktop: told Chrome the system slept")
        }.onFailure { Log.w(TAG, "desktop: PrepareForSleep failed", it) }
    }

    /** Properties of the portal interfaces served here; null for any other. */
    fun portalProperties(iface: Any?): Map<String, Variant>? = when (iface) {
        POWER_PROFILE -> mapOf("version" to Variant("u", 1L), "power-saver-enabled" to Variant("b", powerSaver()))
        else -> null
    }

    /** A call for this object: answers it and is true. */
    fun handle(c: DBusConnection, msg: DBusMessage): Boolean {
        if (msg.type == DBusMessage.METHOD_CALL && msg.path == DISPLAY_DEVICE && msg.iface == PROPERTIES) {
            if (msg.body.getOrNull(0) != DEVICE) return true.also { c.error(msg, "org.freedesktop.DBus.Error.UnknownInterface", "no such interface") }
            val all = battery
            when (msg.member) {
                "GetAll" -> c.reply(msg, "a{sv}", listOf(all))
                "Get" -> all[msg.body.getOrNull(1)]?.let { c.reply(msg, "v", listOf(it)) }
                    ?: c.error(msg, "org.freedesktop.DBus.Error.UnknownProperty", "no property ${msg.body.getOrNull(1)}")
                else -> c.error(msg, "org.freedesktop.DBus.Error.PropertyReadOnly", "read-only")
            }
            return true
        }
        return false
    }

    /** For Chrome's next start: one already running stays as it is. */
    private fun darkChanged(config: Configuration) {
        val dark = config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val file = File(InstallationStore(app).rootfsDir(SayaWelcomeActivity.INSTALL_ID), DARK)
        runCatching { if (dark) file.createNewFile() else file.delete() }.onFailure { Log.w(TAG, "desktop: $DARK", it) }
    }

    private fun batteryChanged(now: Map<String, Variant>) {
        val changed = now.filter { (k, v) -> battery[k] != v }
        battery = now
        val c = conn?.takeIf { it.isOpen } ?: return
        if (changed.isEmpty()) return
        runCatching { c.signal(DISPLAY_DEVICE, PROPERTIES, "PropertiesChanged", "sa{sv}as", listOf(DEVICE, changed, emptyList<String>())) }
            .onFailure { Log.w(TAG, "desktop: battery PropertiesChanged failed", it) }
    }

    private fun saverChanged() {
        val now = powerSaver()
        if (now == saver) return
        saver = now
        val c = conn?.takeIf { it.isOpen } ?: return
        runCatching { c.signal(PATH, PROPERTIES, "PropertiesChanged", "sa{sv}as", listOf(POWER_PROFILE, mapOf("power-saver-enabled" to Variant("b", now)), emptyList<String>())) }
            .onFailure { Log.w(TAG, "desktop: power saver PropertiesChanged failed", it) }
    }

    private fun powerSaver() = app.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    /** UPower's view of ACTION_BATTERY_CHANGED. State: 1 charging, 2 discharging, 4 full, 5 plugged but not charging. */
    private fun battery(intent: Intent): Map<String, Variant> {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).takeIf { it > 0 } ?: 100
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val state = when {
            !plugged -> 2L
            status == BatteryManager.BATTERY_STATUS_CHARGING -> 1L
            status == BatteryManager.BATTERY_STATUS_FULL -> 4L
            else -> 5L
        }
        // seconds; 0 is unknown
        val toFull = if (state == 1L) app.getSystemService(BatteryManager::class.java)?.computeChargeTimeRemaining()?.takeIf { it > 0 }?.div(1000) ?: 0L else 0L
        return mapOf(
            "Type" to Variant("u", 2L),
            "IsPresent" to Variant("b", intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) && level >= 0),
            "Percentage" to Variant("d", if (level < 0) 0.0 else level * 100.0 / scale),
            "State" to Variant("u", state),
            "TimeToEmpty" to Variant("x", 0L),
            "TimeToFull" to Variant("x", toFull),
        )
    }
}
