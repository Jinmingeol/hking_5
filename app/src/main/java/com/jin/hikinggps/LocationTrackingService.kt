package com.jin.hikinggps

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
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class LocationTrackingService : Service(), LocationListener {

    companion object {
        const val CHANNEL_ID = "hiking_gps_channel"
        const val NOTIF_ID = 1001
        const val ACTION_START = "com.jin.hikinggps.ACTION_START"
        const val ACTION_STOP = "com.jin.hikinggps.ACTION_STOP"
        const val ACTION_CLEAR = "com.jin.hikinggps.ACTION_CLEAR"
        const val PREFS_NAME = "hiking_gps_native_store"
        const val KEY_POINTS = "points_json"
        const val KEY_TRACKING = "is_tracking"

        @Volatile
        var isServiceRunning: Boolean = false

        @Volatile
        var liveCallback: ((String) -> Unit)? = null

        private val lock = Any()
        private val pointsList = mutableListOf<JSONObject>()

        fun loadFromPrefs(context: Context) {
            synchronized(lock) {
                if (pointsList.isNotEmpty()) return
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val raw = prefs.getString(KEY_POINTS, "[]") ?: "[]"
                try {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        pointsList.add(arr.getJSONObject(i))
                    }
                } catch (_: Exception) {
                }
            }
        }

        fun getPointsJson(context: Context): String {
            loadFromPrefs(context)
            synchronized(lock) {
                val arr = JSONArray()
                for (obj in pointsList) {
                    arr.put(obj)
                }
                return arr.toString()
            }
        }

        fun clearPoints(context: Context) {
            synchronized(lock) {
                pointsList.clear()
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_POINTS, "[]")
                    .apply()
            }
        }
    }

    private var locationManager: LocationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var totalDistanceMeters: Double = 0.0
    private var lastLocation: Location? = null

    override fun onCreate() {
        super.onCreate()
        loadFromPrefs(this)
        createNotificationChannel()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HikingGPS::BackgroundTrackWakeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTracking()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CLEAR -> {
                clearPoints(this)
                totalDistanceMeters = 0.0
                lastLocation = null
                updateNotification(0, 0.0)
                return START_STICKY
            }
            else -> {
                startTracking()
            }
        }
        return START_STICKY
    }

    private fun startTracking() {
        if (isServiceRunning) return
        isServiceRunning = true
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TRACKING, true)
            .apply()

        recalculateDistanceFromExisting()

        val notif = buildNotification("GPS 위성 수신 대기 중...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        try {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }

        requestLocationUpdatesSafe()
    }

    private fun recalculateDistanceFromExisting() {
        synchronized(lock) {
            totalDistanceMeters = 0.0
            lastLocation = null
            for (obj in pointsList) {
                val loc = Location("stored").apply {
                    latitude = obj.optDouble("lat", 0.0)
                    longitude = obj.optDouble("lng", 0.0)
                }
                lastLocation?.let { prev ->
                    totalDistanceMeters += prev.distanceTo(loc)
                }
                lastLocation = loc
            }
        }
    }

    private fun requestLocationUpdatesSafe() {
        val fineGranted = ActivityCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ActivityCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineGranted && !coarseGranted) return

        try {
            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    2000L,
                    2.0f,
                    this,
                    Looper.getMainLooper()
                )
            }
        } catch (_: Exception) {
        }

        try {
            if (locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    5000L,
                    10.0f,
                    this,
                    Looper.getMainLooper()
                )
            }
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(location: Location) {
        if (!isServiceRunning) return
        if (location.hasAccuracy() && location.accuracy > 45f && location.provider != LocationManager.GPS_PROVIDER) {
            return
        }

        var count = 0
        val jsonObj = JSONObject().apply {
            put("lat", location.latitude)
            put("lng", location.longitude)
            put("alt", if (location.hasAltitude()) location.altitude else 0.0)
            put("acc", if (location.hasAccuracy()) location.accuracy.toDouble() else 0.0)
            put("spd", if (location.hasSpeed()) location.speed.toDouble() else 0.0)
            put("brg", if (location.hasBearing()) location.bearing.toDouble() else -1.0)
            put("ts", location.time)
        }

        synchronized(lock) {
            val prev = lastLocation
            if (prev != null) {
                val dist = prev.distanceTo(location)
                if (dist < 1.5f) return
                totalDistanceMeters += dist
            }
            lastLocation = location
            pointsList.add(jsonObj)
            count = pointsList.size

            val arr = JSONArray()
            for (item in pointsList) arr.put(item)
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_POINTS, arr.toString())
                .apply()
        }

        updateNotification(count, totalDistanceMeters)
        liveCallback?.invoke(jsonObj.toString())
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun stopTracking() {
        isServiceRunning = false
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TRACKING, false)
            .apply()
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {
        }
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification(pointCount: Int, distMeters: Double) {
        val km = distMeters / 1000.0
        val text = String.format(Locale.KOREA, "이동거리 %.2f km · 기록 지점 %d개 (화면 꺼짐 기록 중)", km, pointCount)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Hiking GPS 경로 기록 중")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Hiking GPS 백그라운드 기록",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "화면이 꺼진 상태에서도 등산 GPS 경로를 기록합니다."
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        stopTracking()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
