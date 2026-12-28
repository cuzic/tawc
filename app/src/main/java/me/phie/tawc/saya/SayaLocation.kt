package me.phie.tawc.saya

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject

/**
 * Android's position for a page's navigator.geolocation (`geo.get` from the bridge extension's geo.js,
 * once Chrome has the page's permission). Chrome 159's own route to it, the portal's Location
 * (LocationProviderManager PlatformOnly), crashes Chrome. Asks for Saya's permission the first time.
 */
object SayaLocation {
    private val PERMS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    // under the extension's 5 s wait for an answer
    private const val WAIT_MS = 4000L
    private val main = Handler(Looper.getMainLooper())

    /** `{exact, maxAge}` (ms) → `{latitude, longitude, accuracy, altitude?, speed?, heading?, time}`, or "denied" / "unavailable". Main thread; [done] runs once, on it. */
    fun get(context: Context, args: JSONObject, done: (Result<JSONObject>) -> Unit) =
        permitted(context, { done(Result.failure(Exception("denied"))) }) { locate(it, args, done) }

    private fun permitted(context: Context, denied: () -> Unit, go: (Context) -> Unit) {
        val app = context.applicationContext
        fun granted() = PERMS.any { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (granted()) return go(app)
        SayaPickActivity.permit(app, PERMS) { if (granted()) go(app) else denied() }
    }

    private var watching: Pair<LocationManager, LocationListener>? = null

    /**
     * `geo.watch {exact}`: follow Android's updates for the pages' watchPosition, each sent to the bridge
     * as `geo.position`, the last known one first. One watch for all pages (the extension keeps the list
     * and asks again with the strictest `exact`); replaces the one before. Main thread.
     */
    @Suppress("MissingPermission")
    fun watch(context: Context, args: JSONObject, done: (Result<JSONObject>) -> Unit) =
        permitted(context, { done(Result.failure(Exception("denied"))) }) { app ->
            unwatch()
            val lm = app.getSystemService(LocationManager::class.java)
            val enabled = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
            val provider = pick(args.optBoolean("exact")).firstOrNull { it in enabled }
                ?: return@permitted done(Result.failure(Exception("unavailable")))
            val listener = LocationListener { SayaBridge.send("geo.position", json(it)) }
            try {
                lm.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
            } catch (e: SecurityException) {
                return@permitted done(Result.failure(Exception("denied")))
            }
            watching = lm to listener
            done(Result.success(JSONObject()))
            enabled.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.elapsedRealtimeNanos }
                ?.let { SayaBridge.send("geo.position", json(it)) }
        }

    /** `geo.unwatch`, and when the bridge goes away. Main thread. */
    fun unwatch() {
        watching?.let { (lm, l) -> lm.removeUpdates(l) }
        watching = null
    }

    private fun pick(exact: Boolean) = listOfNotNull(
        if (Build.VERSION.SDK_INT >= 31) LocationManager.FUSED_PROVIDER else null,
        if (exact) LocationManager.GPS_PROVIDER else null,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.GPS_PROVIDER,
    )

    @Suppress("MissingPermission")
    private fun locate(app: Context, args: JSONObject, done: (Result<JSONObject>) -> Unit) {
        val lm = app.getSystemService(LocationManager::class.java)
        val enabled = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
        val last = enabled.mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.elapsedRealtimeNanos }
        val age = last?.let { (SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos) / 1_000_000 }
        if (last != null && age!! <= args.optLong("maxAge", 0)) return done(Result.success(json(last)))
        val provider = pick(args.optBoolean("exact")).firstOrNull { it in enabled }
        var answered = false
        val cancel = CancellationSignal()
        fun answer(l: Location?) {
            if (answered) return
            answered = true
            cancel.cancel()
            // no fresh fix in time: the last one known is better than nothing
            val use = l ?: last
            done(if (use != null) Result.success(json(use)) else Result.failure(Exception("unavailable")))
        }
        if (provider == null) return answer(null)
        main.postDelayed({ answer(null) }, WAIT_MS)
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(provider, cancel, app.mainExecutor) { answer(it) }
            } else {
                val listener = LocationListener { answer(it) }
                cancel.setOnCancelListener { lm.removeUpdates(listener) }
                @Suppress("DEPRECATION") lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            }
        } catch (e: SecurityException) {
            answer(null)
        }
    }

    private fun json(l: Location) = JSONObject()
        .put("latitude", l.latitude).put("longitude", l.longitude)
        .put("accuracy", if (l.hasAccuracy()) l.accuracy.toDouble() else 0.0)
        .put("time", l.time)
        .also {
            if (l.hasAltitude()) it.put("altitude", l.altitude)
            if (l.hasSpeed()) it.put("speed", l.speed.toDouble())
            if (l.hasBearing()) it.put("heading", l.bearing.toDouble())
        }
}
