package com.groundzero.app.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.groundzero.app.render.CompassReading
import kotlin.math.atan2

/** GPS via Google Play fused location, falling back to the platform LocationManager. */
class LocationTracker(private val context: Context, private val onFix: (Location) -> Unit) {
    private var fusedCallback: LocationCallback? = null
    private var platformListener: LocationListener? = null
    var last: Location? = null; private set

    @SuppressLint("MissingPermission")
    fun start() {
        stop()
        val gms = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        if (gms) {
            val client = LocationServices.getFusedLocationProviderClient(context)
            val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
                .setMinUpdateIntervalMillis(500L)
                .setWaitForAccurateLocation(false)
                .build()
            val cb = object : LocationCallback() {
                override fun onLocationResult(r: LocationResult) {
                    r.lastLocation?.let { deliver(it) }
                }
            }
            fusedCallback = cb
            client.requestLocationUpdates(req, cb, Looper.getMainLooper())
            client.lastLocation.addOnSuccessListener { it?.let(::deliver) }
        } else {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val l = LocationListener { deliver(it) }
            platformListener = l
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 1000L, 0.5f, l, Looper.getMainLooper())
                    lm.getLastKnownLocation(p)?.let(::deliver)
                }
            }
        }
    }

    private fun deliver(l: Location) {
        // Ignore stale/worse fixes from a different provider.
        val prev = last
        if (prev != null && l.time < prev.time - 2000) return
        last = l
        onFix(l)
    }

    fun stop() {
        fusedCallback?.let { LocationServices.getFusedLocationProviderClient(context).removeLocationUpdates(it) }
        fusedCallback = null
        platformListener?.let {
            (context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(it)
        }
        platformListener = null
    }
}

/**
 * Rotation-vector compass giving true-north azimuths of both the camera axis (-Z of the device)
 * and the device top (+Y). The renderer picks whichever matches the AR camera's tilt.
 */
class CompassTracker(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        ?: sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
    private val rot = FloatArray(9)
    @Volatile private var reading: CompassReading? = null
    @Volatile private var accuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
    @Volatile var declinationRad = 0.0

    val available get() = sensor != null
    val needsCalibration get() = accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW

    fun start() { sensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } }
    fun stop() = sm.unregisterListener(this)

    fun current(): CompassReading? = reading

    fun updateDeclination(l: Location) {
        val f = GeomagneticField(l.latitude.toFloat(), l.longitude.toFloat(), l.altitude.toFloat(), System.currentTimeMillis())
        declinationRad = Math.toRadians(f.declination.toDouble())
    }

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        // rot maps device -> world (X east, Y north, Z up), row-major.
        val fwdE = -rot[2]; val fwdN = -rot[5]
        val topE = rot[1]; val topN = rot[4]
        val fwd = atan2(fwdE.toDouble(), fwdN.toDouble()) + declinationRad
        val top = atan2(topE.toDouble(), topN.toDouble()) + declinationRad
        // values[4] (when present) is the estimated heading accuracy in radians.
        val reliable = if (e.values.size > 4 && e.values[4] > 0f) e.values[4] < 0.35f
        else accuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
        reading = CompassReading(fwd, top, reliable)
    }

    override fun onAccuracyChanged(s: Sensor?, acc: Int) { accuracy = acc }
}
