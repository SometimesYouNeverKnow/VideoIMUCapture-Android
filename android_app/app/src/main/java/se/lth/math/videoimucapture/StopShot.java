package se.lth.math.videoimucapture;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * EpochRift Pocket's door (0.26; 0.27 hands the press back to the person): opened with
 * {@link #ACTION}, the app comes up in OBJECT, asks for the phone to be rested on something, says
 * when it is steady, and the person presses the shutter for OBJECT's one press -- focus stack, RAW
 * exposure bracket, full RAW, the lens pairs, with GNSS on the clock. When that session is written
 * it hands back to Pocket.
 *
 * Josh, 2026-12-02: "it should recommend finding a place to stabilize the phone"; 2026-12-03:
 * "the person should trigger the shot, not auto on that". So the gyro only advises: the line
 * says steady or not, and the press is always theirs.
 *
 * The door opens the camera and nothing else: it reads nothing, returns no data, and the session
 * lands on the film roll like any other press.
 */
final class StopShot implements SensorEventListener {
    private static final String TAG = "StopShot";

    /** The action Pocket opens this app with. */
    static final String ACTION = "se.lth.math.videoimucapture.action.STOP_SHOT";

    /** What the status line says while the phone is moving. */
    static final String REST_LINE = "Rest the phone on something steady";

    /** What it says once the phone has been still a moment. */
    static final String STEADY_LINE = "Steady. Press the shutter for the set";

    /**
     * Still enough, as a rate the gyro reads: a phone set down on a wall or a rock reads a few
     * thousandths of a radian a second, a hand trying hard to hold still a few hundredths.
     */
    static final float STILL_RAD_PER_S = 0.02f;

    /** How long it has to stay that still before the line says steady. */
    static final long STILL_FOR_NS = 1_500_000_000L;

    /** Told on the main thread each time the phone goes from moving to steady, or back. */
    interface Listener {
        void onSteady(boolean steady);
    }

    /**
     * The judging, without Android in it, so a test can feed it readings. Steady means every
     * reading under {@link #STILL_RAD_PER_S} for {@link #STILL_FOR_NS} straight; one reading over
     * makes it unsteady again and starts the count afresh.
     */
    static final class Steadiness {
        private long quietSince = -1L;
        private boolean steady = false;

        /** One gyro reading; returns whether the phone is steady after it. */
        boolean feed(long timestampNs, float x, float y, float z) {
            float omega = (float) Math.sqrt(x * x + y * y + z * z);
            if (omega >= STILL_RAD_PER_S) {
                quietSince = -1L;
                steady = false;
            } else if (quietSince < 0) {
                quietSince = timestampNs;
            } else if (timestampNs - quietSince >= STILL_FOR_NS) {
                steady = true;
            }
            return steady;
        }
    }

    private final SensorManager mSensors;
    private final Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Steadiness mSteadiness = new Steadiness();
    private boolean mSaidSteady = false;
    private boolean mListening = false;

    StopShot(Context context, Listener listener) {
        mSensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        mListener = listener;
    }

    /** Start advising. With no gyro to ask, it says nothing more and the press is theirs anyway. */
    void begin() {
        Sensor gyro = mSensors == null ? null : mSensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (gyro == null) {
            Log.w(TAG, "no gyroscope; the rest line stays up");
            return;
        }
        mListening = mSensors.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
    }

    /** Stop advising (the shot was pressed, or the person left). */
    void cancel() {
        if (mListening) {
            mSensors.unregisterListener(this);
            mListening = false;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        boolean steady = mSteadiness.feed(event.timestamp,
                event.values[0], event.values[1], event.values[2]);
        if (steady != mSaidSteady) {
            mSaidSteady = steady;
            mMain.post(() -> mListener.onSteady(steady));
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
