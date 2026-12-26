package com.qroadscan.nazacam

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import org.json.JSONObject
import java.time.OffsetDateTime
import java.time.LocalDate
import java.util.Locale
import java.util.UUID

internal object Mileage {
    val worker = Handler(HandlerThread("NazaMileage").apply { start() }.looper)
    @Volatile var live: MileageService? = null
    @Volatile var session: String? = null
    @Volatile var snapshot: Map<String, Any?> = emptyMap()
    private var database: MileageStore? = null

    @Synchronized
    fun store(context: Context): MileageStore = database ?: MileageStore(context.applicationContext)
        .also { database = it }

    fun status(): Map<String, Any?> {
        val current = snapshot
        val last = current["lastFix"] as? Long ?: -1L
        val fresh = last >= 0 && SystemClock.elapsedRealtime() - last <= 10000
        return current + mapOf("signal" to fresh, "paired" to (session != null))
    }

    fun begin(context: Context, platform: String, vehicle: String, camera: String? = null) {
        if (camera != null) session = camera
        if (live != null) return
        snapshot = mapOf("starting" to true)
        val intent = Intent(context, MileageService::class.java).apply {
            action = "begin"
            putExtra("platform", platform.take(40))
            putExtra("vehicle", vehicle.take(60))
            putExtra("camera", camera)
        }
        try {
            context.startForegroundService(intent)
        } catch (_: Exception) {
            snapshot = mapOf("error" to "GPS could not start. Open Naza Cam and check location permission.")
        }
    }

    fun endCamera(id: String) {
        if (session != id) return
        session = null
        worker.post { live?.endCamera(id) }
    }
}

class MileageService : Service(), LocationListener {
    private val meter = TripMeter()
    private var anchor: Location? = null
    private var trip: JSONObject? = null
    private var owner: String? = null
    private var paused = false
    private var lastSaved = 0L
    private var lastNotice = 0L
    private var speed: Double? = null
    private val daily = JSONObject()
    private val manager by lazy { getSystemService(Context.LOCATION_SERVICE) as LocationManager }
    private val notices by lazy { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    private val channel = "naza_mileage"
    private val notificationId = 7410

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notices.createNotificationChannel(
            NotificationChannel(channel, "Mileage tracking", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notification(status: String): Notification {
        fun action(command: String, label: String): Notification.Action {
            val pending = PendingIntent.getService(this, 7411,
                Intent(this, MileageService::class.java).setAction(command),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Action.Builder(null, label, pending).build()
        }
        val open = PendingIntent.getActivity(this, 7412, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Naza Cam mileage")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(if (paused) action("resume", "Resume") else action("pause", "Pause"))
            .addAction(action("stop", "Finish trip"))
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != "begin") {
            if (Mileage.live === this) {
                Mileage.worker.post { command(intent?.action.orEmpty()) }
            } else stopSelf(startId)
            return START_NOT_STICKY
        }
        if (Mileage.live === this) return START_NOT_STICKY
        val camera = intent.getStringExtra("camera")
        if (camera != null && camera != Mileage.session) {
            Mileage.snapshot = emptyMap()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            check(checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            check(manager.isProviderEnabled(LocationManager.GPS_PROVIDER))
            val notice = notification("Waiting for GPS")
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(notificationId, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else startForeground(notificationId, notice)
        } catch (_: Exception) {
            Mileage.snapshot = mapOf("error" to "Enable GPS and grant precise location while using Naza Cam.")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Mileage.live = this
        Mileage.worker.post {
            if (camera != null && camera != Mileage.session) {
                finishTrip()
                return@post
            }
            owner = camera
            val now = OffsetDateTime.now().toString()
            trip = JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("start", now).put("end", now)
                .put("daily", daily.put(now.take(10), 0.0))
                .put("platform", intent.getStringExtra("platform").orEmpty())
                .put("vehicle", intent.getStringExtra("vehicle").orEmpty())
                .put("category", "Review").put("pauses", 0)
                .put("source", if (owner == null) "Standalone" else "Camera")
            command("resume")
        }
        return START_NOT_STICKY
    }

    private fun listen() {
        check(manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) { "Turn on GPS to resume." }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            error("Precise location permission is required.")
        }
        anchor = null
        meter.resume(SystemClock.elapsedRealtime())
        try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Mileage.worker.looper)
        } catch (_: SecurityException) {
            error("Precise location permission was revoked.")
        }
        paused = false
    }

    private fun unlisten() {
        try { manager.removeUpdates(this) } catch (_: SecurityException) {}
        meter.pause()
        anchor = null
        speed = null
    }

    // All state changes and location callbacks run on the mileage worker.
    internal fun command(action: String) {
        val row = trip ?: return
        try {
            when (action) {
                "pause" -> if (!paused) {
                    unlisten()
                    paused = true
                    row.put("pauses", row.optInt("pauses") + 1)
                }
                "resume" -> if (paused || !row.has("meters")) listen()
                "stop" -> { finishTrip(); return }
                else -> return
            }
            persist()
            publish(force = true)
        } catch (exception: Exception) {
            finishTrip(exception.message ?: "GPS tracking interrupted")
        }
    }

    internal fun endCamera(id: String) {
        if (owner == id) finishTrip()
    }

    override fun onLocationChanged(location: Location) {
        if (paused || trip == null || !location.hasAccuracy()) return
        val now = SystemClock.elapsedRealtime()
        val velocity = if (location.hasSpeed()) location.speed.toDouble() else -1.0
        val distance = anchor?.distanceTo(location)?.toDouble() ?: 0.0
        val decision = meter.accept(now, location.elapsedRealtimeNanos / 1_000_000,
            location.accuracy.toDouble(), velocity, distance)
        if (decision == TripMeter.REJECT) return
        if (decision == TripMeter.ADVANCE) {
            val date = LocalDate.now().toString()
            daily.put(date, daily.optDouble(date, 0.0) + distance)
        }
        if (decision != TripMeter.HOLD) anchor = Location(location)
        speed = velocity.takeIf { it >= 0 }?.times(2.236936292)
        try {
            val session = Mileage.session
            if (session != null || now - lastSaved >= 10000L || meter.fixes == 1) {
                val point = if (session == null) null else JSONObject()
                    .put("time", location.time)
                    .put("lat", location.latitude).put("lon", location.longitude)
                    .put("accuracy", location.accuracy.toDouble())
                    .put("mph", speed)
                persist(session, point)
            }
            publish()
        } catch (_: Exception) {
            finishTrip("Mileage storage failed. Check free space and review the latest trip.")
        }
    }

    override fun onProviderDisabled(provider: String) {
        if (!paused) command("pause")
    }
    override fun onProviderEnabled(provider: String) {}
    @Deprecated("Legacy LocationListener callback")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    private fun persist(session: String? = null, point: JSONObject? = null) {
        val row = trip ?: return
        row.put("end", OffsetDateTime.now().toString()).put("meters", meter.meters)
            .put("fixes", meter.fixes).put("gaps", meter.gaps)
        Mileage.store(this).save(row, session, point)
        lastSaved = SystemClock.elapsedRealtime()
    }

    private fun publish(force: Boolean = false) {
        val row = trip ?: return
        Mileage.snapshot = mapOf("active" to true, "paused" to paused,
            "daily" to daily.fields(),
            "id" to row.getString("id"), "meters" to meter.meters, "mph" to speed,
            "platform" to row.optString("platform"), "lastFix" to meter.lastFix,
            "gaps" to meter.gaps, "cameraOwned" to (owner != null))
        val now = SystemClock.elapsedRealtime()
        if (force || now - lastNotice >= 5000) {
            lastNotice = now
            val status = when {
                paused -> "Paused"
                meter.lastFix < 0 -> "Waiting for GPS"
                else -> "Tracking"
            }
            val miles = String.format(Locale.US, "%.2f mi", meter.meters / TripMeter.METERS_PER_MILE)
            notices.notify(notificationId, notification("$status · $miles"))
        }
    }

    private fun finishTrip(reason: String? = null) {
        unlisten()
        var issue = reason
        try {
            trip?.put("closed", reason == null)
            persist()
        } catch (_: Exception) {
            issue = "Could not save the last GPS update. Review the last saved checkpoint."
        }
        trip = null
        if (Mileage.live === this) {
            Mileage.live = null
            Mileage.snapshot = mapOf("error" to issue)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        Mileage.worker.post {
            if (trip != null) finishTrip("GPS service stopped. Review the interrupted trip.")
        }
        super.onDestroy()
    }
}
