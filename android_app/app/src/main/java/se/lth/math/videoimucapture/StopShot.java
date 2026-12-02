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
 * EpochRift Pocket's door (0.26): opened with {@link #ACTION}, the app goes straight to OBJECT's
 * one press -- focus stack, RAW exposure bracket, full RAW, the lens pairs, with GNSS on the
 * clock -- but only once the phone is resting. It says so, waits for the gyro to go quiet, fires
 * the composite, and hands back to Pocket when the session is written.
 *
 * Why wait instead of firing on arrival: the composite is fifteen seconds or more of one fixed
 * viewpoint (the focus stack and the bracket only merge if nothing moved), and the person
 * holding the phone has just walked somewhere. Josh, 2026-12-02: "it should recommend finding a
 * place to stabilize the phone".
 *
 * The door opens the camera and nothing else: it reads nothing, returns no data, and the session
 * lands on the film roll like any other press.
 */
final class StopShot implements SensorEventListener {
    private static final String TAG = "StopShot";

    /** The action Pocket opens this app with. */
    static final String ACTION = "se.lth.math.videoimucapture.action.STOP_SHOT";

    /** What the status line says while it waits. */
    static final String REST_LINE = "Rest the phone on something steady";

    /** Said once the phone is still, as the composite starts. */
    static final String STILL_LINE = "Hold on, taking the set";

    /**
     * Still enough, as a rate the gyro reads: a phone set down on a wall or a rock reads a few
     * thousandths of a radian a second, a hand trying hard to hold still a few hundredths.
     */
    static final float STILL_RAD_PER_S = 0.02f;

    /** How long it has to stay that still before the set fires. */
    static final long STILL_FOR_NS = 1_500_000_000L;

    /**
     * The waiting, without Android in it, so a test can feed it readings. Quiet means every
     * reading under {@link #STILL_RAD_PER_S} for {@link #STILL_FOR_NS} straight; one reading over
     * starts the count again.
     */
    static final class Steadiness {
        private long quietSince = -1L;
        private boolean done = false;

        /** One gyro reading; true exactly once, on the reading that ends the wait. */
        boolean feed(long timestampNs, float x, float y, float z) {
            if (done) {
                return false;
            }
            float omega = (float) Math.sqrt(x * x + y * y + z * z);
            if (omega >= STILL_RAD_PER_S) {
                quietSince = -1L;
                return false;
            }
            if (quietSince < 0) {
                quietSince = timestampNs;
                return false;
            }
            if (timestampNs - quietSince >= STILL_FOR_NS) {
                done = true;
                return true;
            }
            return false;
        }
    }

    private final SensorManager mSensors;
    private final Runnable mOnSteady;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private Steadiness mSteadiness;
    private boolean mListening = false;

    StopShot(Context context, Runnable onSteady) {
        mSensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        mOnSteady = onSteady;
    }

    /** Start waiting for the phone to rest. With no gyro to ask, it fires straight away. */
    void begin() {
        Sensor gyro = mSensors == null ? null : mSensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (gyro == null) {
            Log.w(TAG, "no gyroscope; firing without waiting for stillness");
            mMain.post(mOnSteady);
            return;
        }
        mSteadiness = new Steadiness();
        mListening = mSensors.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        if (!mListening) {
            mMain.post(mOnSteady);
        }
    }

    /** Stop waiting (the person left, or the set already fired). */
    void cancel() {
        if (mListening) {
            mSensors.unregisterListener(this);
            mListening = false;
        }
    }

    boolean isWaiting() {
        return mListening;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (mSteadiness != null
                && mSteadiness.feed(event.timestamp, event.values[0], event.values[1], event.values[2])) {
            cancel();
            mMain.post(mOnSteady);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
