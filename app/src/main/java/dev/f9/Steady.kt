package dev.f9

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock
import kotlin.math.sqrt

/** How much the phone shakes, from the accelerometer alone (the thor2 has no gyroscope): gravity
 *  is followed by a slow low-pass, and what is left over is the hand. Kept free of Android so it
 *  can be tested; [ShakeMeter] feeds it.
 *
 *  Times are in nanoseconds, as SensorEvent gives them; shake is in m/s². */
class ShakeMath {

    private val gravity = FloatArray(3)
    private var gravityKnown = false
    private var lastNs = 0L

    // The leftover acceleration, squared, of the last [HISTORY_NS].
    private val times = LongArray(CAPACITY)
    private val squares = FloatArray(CAPACITY)
    private var head = 0
    private var count = 0

    fun reset() {
        gravityKnown = false
        count = 0
        head = 0
    }

    fun add(x: Float, y: Float, z: Float, ns: Long) {
        if (!gravityKnown) {
            gravity[0] = x; gravity[1] = y; gravity[2] = z
            gravityKnown = true
            lastNs = ns
            return
        }
        val dt = ((ns - lastNs).coerceAtLeast(0L) / 1e9f).coerceAtMost(0.1f)
        lastNs = ns
        val a = dt / (GRAVITY_TIME_S + dt)
        gravity[0] += a * (x - gravity[0])
        gravity[1] += a * (y - gravity[1])
        gravity[2] += a * (z - gravity[2])
        val dx = x - gravity[0]
        val dy = y - gravity[1]
        val dz = z - gravity[2]
        times[head] = ns
        squares[head] = dx * dx + dy * dy + dz * dz
        head = (head + 1) % CAPACITY
        if (count < CAPACITY) count++
    }

    /** The root mean square of the shake over the [windowNs] before [nowNs]; null with too few
     *  samples to say. */
    fun rms(nowNs: Long, windowNs: Long): Float? {
        var sum = 0.0
        var n = 0
        for (i in 0 until count) {
            val k = (head - 1 - i + CAPACITY) % CAPACITY
            val age = nowNs - times[k]
            if (age > windowNs) break
            if (age < 0) continue
            sum += squares[k]
            n++
        }
        return if (n < MIN_SAMPLES) null else sqrt(sum / n).toFloat()
    }

    /** How still the hand usually is: the calmer end of the short windows of the last second and
     *  a half, so the jolt of a key press doesn't count. Null before there is enough to say. */
    fun baseline(nowNs: Long): Float? {
        val values = ArrayList<Float>()
        var t = nowNs
        while (nowNs - t < HISTORY_NS - WINDOW_NS) {
            rms(t, WINDOW_NS)?.let(values::add)
            t -= WINDOW_NS / 2
        }
        if (values.size < 4) return null
        values.sort()
        return values[values.size / 4]
    }

    companion object {
        const val WINDOW_NS = 100_000_000L
        const val HISTORY_NS = 1_600_000_000L
        private const val GRAVITY_TIME_S = 0.3f
        private const val CAPACITY = 512 // 2.5 s at 200 Hz
        private const val MIN_SAMPLES = 4
    }
}

/** The steady-shot rules: when to fire after the shutter key, and how long the exposure may be
 *  for the shake there is. Plain functions of the numbers, tested in SteadyTest. */
object SteadyRules {

    /** Below this the phone lies on something: the sensor's own noise is about 0.01–0.02. */
    const val RESTING = 0.035f

    /** The key press itself shakes a keypad phone: the shot waits at least this long. */
    const val MIN_WAIT_NS = 120_000_000L

    /** And never longer than this: a hand that doesn't calm down still gets its photo. */
    const val MAX_WAIT_NS = 900_000_000L

    /** Whether the shake [now] (a [ShakeMath.WINDOW_NS] window) is back to the hand's usual
     *  [baseline] (or below [RESTING]). */
    fun calm(now: Float?, baseline: Float?): Boolean {
        if (now == null) return true
        if (now <= RESTING) return true
        val usual = baseline ?: return now <= RESTING * 3
        return now <= maxOf(usual * 1.35f, RESTING)
    }

    /** Whether to fire [waitedNs] after the key with the shake [now] and the [baseline]. */
    fun fire(waitedNs: Long, now: Float?, baseline: Float?): Boolean = when {
        waitedNs >= MAX_WAIT_NS -> true
        waitedNs < MIN_WAIT_NS -> false
        else -> calm(now, baseline)
    }

    /** The longest exposure, in ns, that stays sharp with [shake]: 1/4 s on a table, and between
     *  1/40 and 1/15 s in the hand (the lens is about 27 mm in 35 mm terms, so 1/30 s is the
     *  usual rule; a calm moment buys a little more). */
    fun exposureLimitNs(shake: Float?): Long {
        val s = shake ?: return 1_000_000_000L / 30
        if (s <= RESTING) return 250_000_000L
        val ms = (2.6f / s).coerceIn(25f, 66f)
        return Math.round(ms).toLong() * 1_000_000
    }
}

/** The accelerometer while the camera is open: [shake] says how steady the phone is now, and
 *  [whenSteady] fires a callback at the first calm moment after the shutter key. Runs on the
 *  [handler]'s thread. */
class ShakeMeter(context: Context, private val handler: Handler) : SensorEventListener {

    private val sensors = context.getSystemService(SensorManager::class.java)
    private val accelerometer: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val math = ShakeMath()
    private var running = false

    private var waitingSince = 0L
    private var waitingBaseline: Float? = null
    private var onSteady: ((Float?) -> Unit)? = null

    val available: Boolean get() = accelerometer != null

    fun start() {
        if (running || accelerometer == null) return
        math.reset()
        running = sensors.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_FASTEST, handler)
    }

    fun stop() {
        if (!running) return
        sensors.unregisterListener(this)
        running = false
        onSteady = null
    }

    /** The shake of the last moment, in m/s² RMS; null when unknown. */
    fun shake(): Float? = if (running) math.rms(SystemClock.elapsedRealtimeNanos(), ShakeMath.WINDOW_NS) else null

    /** Calls [then] with the shake at the first calm moment (or at once without a sensor). */
    fun whenSteady(then: (Float?) -> Unit) {
        if (!running) {
            then(null)
            return
        }
        val now = SystemClock.elapsedRealtimeNanos()
        waitingSince = now
        waitingBaseline = math.baseline(now)
        onSteady = then
        // Without samples (a stalled sensor) the time limit still fires it.
        handler.postDelayed({ check(SystemClock.elapsedRealtimeNanos()) }, SteadyRules.MAX_WAIT_NS / 1_000_000)
    }

    fun cancelWait() {
        onSteady = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        math.add(event.values[0], event.values[1], event.values[2], event.timestamp)
        if (onSteady != null) check(event.timestamp)
    }

    private fun check(nowNs: Long) {
        val then = onSteady ?: return
        val shake = math.rms(nowNs, ShakeMath.WINDOW_NS)
        if (SteadyRules.fire(nowNs - waitingSince, shake, waitingBaseline)) {
            onSteady = null
            then(shake)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
