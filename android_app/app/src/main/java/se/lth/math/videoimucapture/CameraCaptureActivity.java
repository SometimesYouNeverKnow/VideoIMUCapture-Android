/*
 * Copyright 2013 Google Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package se.lth.math.videoimucapture;

import android.content.Context;
import android.content.Intent;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.util.Log;
import android.util.Size;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;

import com.google.android.material.appbar.MaterialToolbar;

import se.lth.math.videoimucapture.probe.StereoProbe;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Shows the camera preview on screen while simultaneously recording it to a .mp4 file.
 * <p>
 * Every time we receive a frame from the camera, we need to:
 * <ul>
 * <li>Render the frame to the SurfaceView, on GLSurfaceView's renderer thread.
 * <li>Render the frame to the mediacodec's input surface, on the encoder thread, if
 * recording is enabled.
 * </ul>
 * <p>
 * At any given time there are four things in motion:
 * <ol>
 * <li>The UI thread, embodied by this Activity.  We must respect -- or work around -- the
 * app lifecycle changes.  In particular, we need to release and reacquire the Camera
 * so that, if the user switches away from us, we're not preventing another app from
 * using the camera.
 * <li>The Camera, which will busily generate preview frames once we hand it a
 * SurfaceTexture.  We'll get notifications on the main UI thread unless we define a
 * Looper on the thread where the SurfaceTexture is created (the GLSurfaceView renderer
 * thread).
 * <li>The video encoder thread, embodied by TextureMovieEncoder.  This needs to share
 * the Camera preview external texture with the GLSurfaceView renderer, which means the
 * EGLContext in this thread must be created with a reference to the renderer thread's
 * context in hand.
 * <li>The GLSurfaceView renderer thread, embodied by CameraSurfaceRenderer.  The thread
 * is created for us by GLSurfaceView.  We don't get callbacks for pause/resume or
 * thread startup/shutdown, though we could generate messages from the Activity for most
 * of these things.  The EGLContext created on this thread must be shared with the
 * video encoder, and must be used to create a SurfaceTexture that is used by the
 * Camera.  As the creator of the SurfaceTexture, it must also be the one to call
 * updateTexImage().  The renderer thread is thus at the center of a multi-thread nexus,
 * which is a bit awkward since it's the thread we have the least control over.
 * </ol>
 * <p>
 * GLSurfaceView is fairly painful here.  Ideally we'd create the video encoder, create
 * an EGLContext for it, and pass that into GLSurfaceView to share.  The API doesn't allow
 * this, so we have to do it the other way around.  When GLSurfaceView gets torn down
 * (say, because we rotated the device), the EGLContext gets tossed, which means that when
 * it comes back we have to re-create the EGLContext used by the video encoder.  (And, no,
 * the "preserve EGLContext on pause" feature doesn't help.)
 * <p>
 * We could simplify this quite a bit by using TextureView instead of GLSurfaceView, but that
 * comes with a performance hit.  We could also have the renderer thread drive the video
 * encoder directly, allowing them to work from a single EGLContext, but it's useful to
 * decouple the operations, and it's generally unwise to perform disk I/O on the thread that
 * renders your UI.
 * <p>
 * We want to access Camera from the UI thread (setup, teardown) and the renderer thread
 * (configure SurfaceTexture, start preview), but the API says you can only access the object
 * from a single thread.  So we need to pick one thread to own it, and the other thread has to
 * access it remotely.  Some things are simpler if we let the renderer thread manage it,
 * but we'd really like to be sure that Camera is released before we leave onPause(), which
 * means we need to make a synchronous call from the UI thread into the renderer thread, which
 * we don't really have full control over.  It's less scary to have the UI thread own Camera
 * and have the renderer call back into the UI thread through the standard Handler mechanism.
 * <p>
 * (The <a href="http://developer.android.com/training/camera/cameradirect.html#TaskOpenCamera">
 * camera docs</a> recommend accessing the camera from a non-UI thread to avoid bogging the
 * UI thread down.  Since the GLSurfaceView-managed renderer thread isn't a great choice,
 * we might want to create a dedicated camera thread.  Not doing that here.)
 * <p>
 * With three threads working simultaneously (plus Camera causing periodic events as frames
 * arrive) we have to be very careful when communicating state changes.  In general we want
 * to send a message to the thread, rather than directly accessing state in the object.
 * <p>
 * &nbsp;
 * <p>
 * To exercise the API a bit, the video encoder is required to survive Activity restarts.  In the
 * current implementation it stops recording but doesn't stop time from advancing, so you'll
 * see a pause in the video.  (We could adjust the timer to make it seamless, or output a
 * "paused" message and hold on that in the recording, or leave the Camera running so it
 * continues to generate preview frames while the Activity is paused.)  The video encoder object
 * is managed as a static property of the Activity.
 */
public class CameraCaptureActivity extends AppCompatActivity {
    public static final String TAG = "VIMUC-Main";
    public static final String FRAGMENT_TOOLBAR_TAG = "CaptureToolbar";
    public static final String FRAGMENT_MAIN_TAG = "CaptureWindow";
    private static final boolean VERBOSE = false;

    private Camera2Proxy mCamera2Proxy = null;
    // Diagnostics-only launch: no preview is created, so the probe has the camera to itself.
    private boolean mProbeMode = false;
    private CameraHandler mCameraHandler;
    private CameraCaptureFragment mCameraCaptureFragment = null;
    private PermissionRationaleFragment mPermissionFragment = null;
    private CameraSettingsManager mCameraSettingsManager;

    // this is static so it survives activity restarts
    private static TextureMovieEncoder sVideoEncoder = new TextureMovieEncoder();
    private static IMUManager mImuManager;
    private static GnssLogger mGnssLogger;
    private static ThermalLogger mThermalLogger;
    // Whether the last volume-key press was used for exposure compensation (#28).
    private boolean mVolumeKeysConsumed = false;
    private static RecordingWriter sRecordingWriter = new RecordingWriter();
    private StorageGuard mStorageGuard;
    private BatteryGuard mBatteryGuard;
    private CaptureModeManager mCaptureModeManager;

    public CameraSettingsManager getmCameraSettingsManager() {
        return mCameraSettingsManager;
    }
    public CameraCaptureFragment getmCameraCaptureFragment() {
        return mCameraCaptureFragment;
    }
    public TextureMovieEncoder getsVideoEncoder() {
        return sVideoEncoder;
    }
    public RecordingWriter getsRecordingWriter() {
        return sRecordingWriter;
    }
    public CameraHandler getmCameraHandler() {
        return mCameraHandler;
    }
    public IMUManager getmImuManager() {
        return mImuManager;
    }
    public GnssLogger getmGnssLogger() {
        return mGnssLogger;
    }
    public ThermalLogger getmThermalLogger() {
        return mThermalLogger;
    }

    /**
     * Everything that is recorded ALONGSIDE the pictures, onto one writer and therefore one
     * clock: IMU, GNSS, thermal.
     *
     * One place, because there were four -- the record button, a stills run, the OBJECT
     * composite and their three stops -- each a hand-copied list, and the lists had already
     * drifted once: thermal was added to the video path in v0.14 and not to the others, so
     * every stills run recorded an empty thermal column (the 2026-09-03 WALK run was graded
     * ABSENT) until someone looked. A fourth stream is added here.
     */
    public void startSensorStreams(RecordingWriter writer) {
        mImuManager.startRecording(writer);
        mGnssLogger.startRecording(writer);
        mThermalLogger.startRecording(writer);
    }

    public void stopSensorStreams() {
        mImuManager.stopRecording();
        mGnssLogger.stopRecording();
        mThermalLogger.stopRecording();
    }
    public CaptureModeManager getmCaptureModeManager() {
        return mCaptureModeManager;
    }
    public Camera2Proxy getmCamera2Proxy() {
        return mCamera2Proxy;
    }

    /** The TESTS menu item (android:onClick in menu/camera.xml). See {@link TestPlanRunner}. */
    public void showTestPlan(@SuppressWarnings("unused") MenuItem unused) {
        new TestPlanRunner(this).show();
    }

    /**
     * The volume keys step exposure compensation, during a recording, without ending it (#28).
     *
     * A hardware key rather than an on-screen control on purpose: the moment this is for is
     * walking into sun with the phone held out, and that is exactly the moment the operator
     * cannot look at the screen or find a slider. Each press is one device unit; the applied
     * value shows in the readout as EV and is recorded on every frame, so the step is legible
     * afterwards rather than being an unexplained jump in brightness.
     *
     * The keys keep their normal meaning when there is no camera to compensate.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int steps = 0;
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            steps = 1;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            steps = -1;
        }
        if (steps != 0 && mCamera2Proxy != null) {
            float stops = mCamera2Proxy.nudgeExposureCompensation(steps);
            if (!Float.isNaN(stops)) {
                Log.i(TAG, String.format(Locale.US,
                        "exposure compensation now %+.2f stops", stops));
                mVolumeKeysConsumed = true;
                return true;   // swallow it: no volume change, no system slider over the preview
            }
        }
        mVolumeKeysConsumed = false;
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        // Swallow the matching UP too, or the system still shows its volume panel on release.
        // Only when the DOWN was actually used for exposure: on a device that declines to be
        // compensated the keys must keep changing the volume, not do nothing at all.
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                && mVolumeKeysConsumed) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main_activity);

        // Decided before any fragment exists: in probe mode nothing else may hold the camera.
        mProbeMode = getIntent().getBooleanExtra(StereoProbe.EXTRA_RUN, false);

        // Define a handler that receives camera-control messages from other threads.  All calls
        // to Camera must be made on the same thread.  Note we create this before the renderer
        // thread, so we know the fully-constructed object will be visible.
        mCameraHandler = new CameraHandler(this);
        mCameraSettingsManager = new CameraSettingsManager(this);

        mImuManager = new IMUManager(this);
        mGnssLogger = new GnssLogger(this);
        mThermalLogger = new ThermalLogger(this);
        mCaptureModeManager = new CaptureModeManager(this);
        mStorageGuard = new StorageGuard(new File(getResultRoot()));
        mStorageGuard.setListener(this::onStorageCritical);
        mThermalLogger.setListener(this::onThermalCritical);
        mBatteryGuard = new BatteryGuard(this);
        mBatteryGuard.setListener(this::onBatteryCritical);

        if (savedInstanceState == null) {
            ToolBarFragment fragment = new ToolBarFragment();
            getSupportFragmentManager()
                    .beginTransaction()
                    .add(R.id.main_content, fragment, FRAGMENT_TOOLBAR_TAG)
                    .commit();
            if (PermissionHelper.hasCameraPermission(this) && !mProbeMode) {
                createCameraCaptureFragment();
            }
        }
        Log.d(TAG, "onCreate complete: " + this);
    }

    public static class ToolBarFragment extends Fragment {
        @Override
        public View onCreateView(LayoutInflater inflater, ViewGroup container,
                                 Bundle savedInstanceState) {
            return inflater.inflate(R.layout.capture_toolbar_fragment, container, false);
        }
    }

    public static class PermissionRationaleFragment extends Fragment {
        @Override
        public View onCreateView(LayoutInflater inflater, ViewGroup container,
                                 Bundle savedInstanceState) {
            View rootView = inflater.inflate(R.layout.permission_fragment, container, false);

            rootView.findViewById(R.id.grant_permission_button).setOnClickListener(this::onGrantClick);
            rootView.findViewById(R.id.exit_permission_button).setOnClickListener(this::onExitClick);
            return rootView;
        }

        private void onGrantClick(View unused) {
            PermissionHelper.requestCameraPermission(getActivity());
        }

        private void onExitClick(View unused) {
            getActivity().finish();
        }
    }

    private void setSettingsEnabled(Boolean enable) {
        MaterialToolbar bar = findViewById(R.id.topAppBar);
        bar.getMenu().findItem(R.id.settings).setEnabled(enable);
    }

    private void  createCameraCaptureFragment() {
        CameraCaptureFragment fragment = new CameraCaptureFragment();
        getSupportFragmentManager()
                .beginTransaction()
                .add(R.id.main_content, fragment, FRAGMENT_MAIN_TAG)
                .commit();
    }

    private void  createPermissionFragment() {
        PermissionRationaleFragment fragment = new PermissionRationaleFragment();
        getSupportFragmentManager()
                .beginTransaction()
                .add(R.id.main_content, fragment, FRAGMENT_MAIN_TAG)
                .commit();
    }

    @Override
    protected void onResume() {
        super.onResume();

        /*This block is only used if we did not have camera permission in onCreate
        If we don't have permission and haven't asked the user before, simply ask.
        If we asked previously but got denied, show permission fragment with information.
        If user accepts, the onResume will be called again (app pause during prompt)
        and we need to create the capture fragment.
         */
        if (!PermissionHelper.hasCameraPermission(this)) {
            // We don't have permission to use camera
            if (PermissionHelper.mustShowRationale(this)) {
                setSettingsEnabled(false);
                createPermissionFragment();
            }
            else {
                PermissionHelper.requestCameraPermission(this);
            }
        } else if (mCameraCaptureFragment == null && !mProbeMode) {
            // We now have permission, but have no capture fragment yet.
            if (mPermissionFragment != null) {
                getSupportFragmentManager().beginTransaction().remove(mPermissionFragment).commit();
            }
            setSettingsEnabled(true);
            createCameraCaptureFragment();
        }

        mImuManager.register();
        mGnssLogger.register(this);

        // Census AFTER the camera permission exists, not in onCreate. Without the
        // permission the framework returns a REDUCED CameraCharacteristics set —
        // LENS_INTRINSIC_CALIBRATION, LENS_DISTORTION and LENS_POSE_TRANSLATION are all
        // absent — and a census written then reports "device does not publish factory
        // calibration" when in fact it does. Measured on SM-S928U 2026-07-31.
        if (PermissionHelper.hasCameraPermission(this)) {
            final Context appContext = getApplicationContext();
            new Thread(() -> CameraCensus.writeCensus(appContext), "CameraCensus").start();
            maybeRunStereoProbe();
            maybeCaptureStillsFromIntent();
            maybeStopShotFromIntent();
        }
        Log.d(TAG, "onResume complete: " + this);
    }

    /**
     * Diagnostics entry point driven by an intent extra rather than UI, so it can be run
     * over adb. The probe needs exclusive access to the logical camera, so the preview
     * camera is released first and reacquired afterwards.
     */
    private void maybeRunStereoProbe() {
        if (!mProbeMode) {
            return;
        }
        mProbeMode = false;
        getIntent().removeExtra(StereoProbe.EXTRA_RUN);
        Log.i(TAG, "running stereo probe (no preview created this launch)");
        releaseCamera();
        // Keep the screen on for the duration. On 2026-09-20 the phone dozed and locked
        // twenty seconds into a probe; a locked device revokes the camera from an ordinary
        // app ("disabled by policy"), every open for the next stage was refused, and the
        // result file said nothing about why. The capture path already holds this flag while
        // recording, for the same reason.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final Context appContext = getApplicationContext();
        new Thread(() -> {
            StereoProbe.run(appContext);
            runOnUiThread(() -> getWindow().clearFlags(
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        }, "StereoProbe").start();
    }

    public void initializeCamera() {
        Log.d(TAG, "acquiring camera");
        if (mCamera2Proxy == null) {
            mCamera2Proxy = new Camera2Proxy(this, mCameraSettingsManager);
            mCamera2Proxy.setDeviceErrorListener(this::onCameraDeviceError);
            Size previewSize =
                    mCamera2Proxy.configureCamera();
            mCameraCaptureFragment.setLayoutAspectRatio(previewSize);
        }
    }

    public void releaseCamera() {
        Log.d(TAG, "releasing camera");
        if (mCamera2Proxy != null) {
            mCamera2Proxy.releaseCamera();
            mCamera2Proxy = null;
        }
    }

    protected void onPause() {
        Log.d(TAG, "onPause");
        super.onPause();
        // no more frame metadata will be saved during pause

        mImuManager.unregister();
        mGnssLogger.unregister();
        // Left while waiting for the phone to rest: stop waiting. Back again, it is a plain
        // camera; Pocket's button opens the door afresh.
        if (mStopShot != null) {
            mStopShot.cancel();
            mStopShot = null;
            // Not pressed yet: a later press, after coming back by hand, is an ordinary one.
            if (mCaptureModeManager != null && !mCaptureModeManager.isCompositeActive()) {
                mCaptureModeManager.setAfterNextComposite(null);
            }
        }
        Log.d(TAG, "onPause complete");
    }

    @Override
    protected void onDestroy() {
        Log.d(TAG, "onDestroy");
        super.onDestroy();
        mCameraHandler.invalidateHandler();     // paranoia
    }

    @Override
    public void onAttachFragment(Fragment fragment) {
        if (fragment instanceof CameraCaptureFragment) {
            mCameraCaptureFragment = (CameraCaptureFragment) fragment;
        } else if (fragment instanceof PermissionRationaleFragment) {
            mPermissionFragment = (PermissionRationaleFragment) fragment;
        }
    }

    public void navigateToSettings(MenuItem unused) {
        Fragment fragment = new CaptureSettings();

        getSupportFragmentManager().beginTransaction()
                .addToBackStack(CaptureSettings.TAG)
                .replace(R.id.main_content, fragment, CaptureSettings.TAG)
                .commit();
    }

    /** The film roll (ReconStab #15): every session on the phone, grouped by mode. */
    public void showRoll(@SuppressWarnings("unused") MenuItem unused) {
        if (mCaptureModeManager != null && mCaptureModeManager.isRunning()) {
            Toast.makeText(this, "stop the run first", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        startActivity(new Intent(this, RollActivity.class));
    }

    public void displayInfo(MenuItem unused) {
        Bundle args = new Bundle();
        args.putInt("title", R.string.info_dialog_title);
        args.putString("message", String.format(
                getResources().getString(R.string.info_dialog_message),
                getResultRoot()
        ));

        InfoDialogFragment newFragment = new InfoDialogFragment();
        newFragment.setArguments(args);
        newFragment.show(getSupportFragmentManager(), "info");
    }

    public String getResultRoot() {
        return getExternalFilesDir(null).getAbsolutePath();
    }

    public StorageGuard getStorageGuard() {
        return mStorageGuard;
    }

    public BatteryGuard getBatteryGuard() {
        return mBatteryGuard;
    }

    /**
     * The battery is down to the reserve. Same argument as the other two guards: a process
     * killed by an empty battery writes no mp4 trailer, no closing RAW, no frame accounting
     * and no receipt, so the session is ended while ending it still works.
     *
     * This is the failure with the least warning of the three -- a full card and a hot phone
     * both announce themselves on the readout for a while first, and a flat battery is a black
     * screen mid-stride.
     */
    private void onBatteryCritical(BatteryGuard.Status status) {
        Log.e(TAG, "battery critical at " + status.percent + "%: ending the capture");
        if (mCaptureModeManager != null) {
            mCaptureModeManager.noteStoppedForBattery();
        }
        stopEverything();
        new AlertDialog.Builder(this)
                .setTitle("Battery low — capture stopped")
                .setMessage(status.percent + "% left, so the session was ended while it could "
                        + "still be closed properly. Everything recorded up to that point is "
                        + "intact.\n\nCharge, or plug into a power bank — a capture that is "
                        + "charging is never stopped by this.")
                .setPositiveButton("OK", null)
                .show();
    }

    /**
     * The card is down to the reserve. End the capture NOW, while ending it is still
     * possible -- the muxer's trailer, the closing RAW, the frame accounting and the manifest
     * all have to be written, and none of them can be written onto a full card.
     *
     * Both controls are stopped, in that order, because either or both may be running and
     * stopping only one would leave the other writing into the reserve this is protecting.
     */
    /**
     * The phone is at THERMAL_STATUS_CRITICAL. End the capture for the same reason the
     * storage guard does: the platform is entitled to take the camera at this point, and a
     * session taken from is one that never got its trailer, its closing RAW or its receipt.
     *
     * The session is NOT deleted and nothing is undone -- what was captured before the heat
     * is as good as it ever was, and a hot phone does not retroactively spoil it.
     */
    private void onThermalCritical(int status, float batteryC) {
        Log.e(TAG, "thermal critical (status " + status + ", " + batteryC + " C): stopping");
        if (mCaptureModeManager != null) {
            mCaptureModeManager.noteStoppedForHeat();
        }
        stopEverything();
        new AlertDialog.Builder(this)
                .setTitle("Too hot — capture stopped")
                .setMessage(String.format(Locale.US,
                        "The phone reached thermal status %d at %.1f C, where the system can "
                                + "take the camera away mid-clip. The session was ended while "
                                + "it could still be closed properly, and everything recorded "
                                + "up to that point is intact.\n\nLet it cool before the next "
                                + "run.", status, batteryC))
                .setPositiveButton("OK", null)
                .show();
    }

    /** Stop whichever controls are live, video first. Used by both self-stopping guards. */
    private void stopEverything() {
        CameraCaptureFragment frag = getmCameraCaptureFragment();
        if (frag != null && frag.isRecording()) {
            frag.clickToggleRecording(null);
        }
        if (mCaptureModeManager != null && mCaptureModeManager.isRunning()) {
            mCaptureModeManager.onCaptureButton();
        }
    }

    /**
     * The camera device failed under a live session.
     *
     * Same shape as space, heat and charge: note the reason first, because stopping is what
     * seals the receipt and the receipt has to carry it; then stop everything, because a
     * session with no camera can only accumulate missing pictures. Before this, 2026-09-20,
     * a run whose device died at 2 s went on for its full 20 s deciding shots at nothing.
     *
     * The device is NOT reopened here. The operator gets told, the receipt names the error,
     * and the next capture opens the camera the ordinary way; reopening under a session that
     * has just lost its streams would resume a run under a different configuration than it
     * started with, which is the one thing the receipt exists to prevent.
     */
    private void onCameraDeviceError(int error) {
        Log.e(TAG, "camera device error " + error + " during a session: ending the capture");
        if (mCaptureModeManager != null) {
            mCaptureModeManager.noteCameraError(error);
        }
        stopEverything();
        new AlertDialog.Builder(this)
                .setTitle("Camera failed — capture stopped")
                .setMessage("The camera device reported error " + error
                        + " and had to be released, so the session was ended and its receipt "
                        + "names the failure. What was recorded before it is intact.\n\n"
                        + "Error 3 is the device itself; on this phone it is what asking more "
                        + "than two lenses to stream at once produces.")
                .setPositiveButton("Open the roll",
                        (d, w) -> startActivity(new Intent(this, RollActivity.class)))
                .setNegativeButton("OK", null)
                .show();
    }

    private void onStorageCritical(StorageGuard.Status status) {
        Log.e(TAG, "storage critical with " + StorageGuard.describe(status.freeBytes)
                + " free: ending the capture");
        // Marked BEFORE the stop, because stopping is what seals the manifest and the receipt
        // has to carry the reason. A session that is short because the card ran out and one the
        // operator ended early look identical otherwise, and only one of them is a data problem.
        if (mCaptureModeManager != null) {
            mCaptureModeManager.noteStoppedForSpace();
        }
        stopEverything();
        new AlertDialog.Builder(this)
                .setTitle("Storage full — capture stopped")
                .setMessage("Only " + StorageGuard.describe(status.freeBytes) + " left, so the "
                        + "session was ended while it could still be closed properly. What was "
                        + "recorded up to that point is intact.\n\nFree some space before the "
                        + "next run.")
                .setPositiveButton("Open the roll",
                        (d, w) -> startActivity(new Intent(this, RollActivity.class)))
                .setNegativeButton("OK", null)
                .show();
    }

    /**
     * Fire a still burst. Stills land in their own timestamped directory alongside video
     * recordings, with a video_meta.pb3 carrying one StillMetaData row per shot, so a
     * tripod session is described exactly like a video session.
     *
     * Exposed as an intent extra so it can be driven over adb without UI:
     *   adb shell am start -n quest.epochrift.capture/se.lth.math.videoimucapture.CameraCaptureActivity \
     *       --es still_mode exposure --ei still_shots 5 --ef still_stops 2.0 --ez still_raw true
     */
    public File newCaptureDir(String prefix) {
        // THE PRE-FLIGHT CHECK, and it lives here because every session start in the app --
        // video, stills run, OBJECT composite, manual burst -- comes through this one method,
        // and every one of them already handles a null. Nothing has ever asked how much room
        // was left: a WALK is hundreds of full-resolution JPEGs on top of a ~94 Mbit/s video
        // stream, and the first anyone knew of a full card was at a desk afterwards.
        // Charge, before space, because it is the cheaper check and the ruder failure: a card
        // that fills stops a walk, a battery that empties takes the session with it.
        if (!BatteryGuard.enoughToStart(this)) {
            int pct = BatteryGuard.percent(this);
            String msg = "Battery at " + pct + "%. A capture is one of the heaviest things "
                    + "this phone can do — camera, encoder, IMU and GNSS all at once — and a "
                    + "session that dies mid-walk loses the whole recording, not just the end "
                    + "of it.\n\nCharge, or plug into a power bank; a charging phone is never "
                    + "refused.";
            Log.e(TAG, "refusing to start a session: battery " + pct + "%");
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Not enough charge")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .show());
            return null;
        }
        File root = new File(getResultRoot());
        if (!StorageGuard.enoughToStart(root)) {
            long free = StorageGuard.freeBytes(root);
            String msg = "Not enough room: " + StorageGuard.describe(free) + " free. "
                    + "Free some space or delete sessions from the roll.";
            Log.e(TAG, "refusing to start a session: " + msg);
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("No room to record")
                    .setMessage(msg)
                    .setPositiveButton("Open the roll",
                            (d, w) -> startActivity(new Intent(this, RollActivity.class)))
                    .setNegativeButton("Not now", null)
                    .show());
            return null;
        }
        SimpleDateFormat fmt =
                new SimpleDateFormat("yyyy_MM_dd_HH_mm_ss", Locale.US);
        File dir = new File(getResultRoot(), prefix + "_" + fmt.format(new Date()));
        if (!dir.mkdirs() && !dir.isDirectory()) {
            Log.e(TAG, "could not create " + dir);
            return null;
        }
        return dir;
    }

    public void captureStills(StillCaptureManager.Mode mode, int shots, float stops,
                              boolean writeRaw) {
        if (mCamera2Proxy == null) {
            Log.w(TAG, "captureStills with no camera");
            return;
        }
        File dir = newCaptureDir("stills");
        if (dir == null) {
            return;
        }
        RecordingWriter writer = sRecordingWriter;
        boolean startedForStills = false;
        if (!writer.isRecording()) {
            try {
                writer.startRecording(new File(dir, "video_meta.pb3").getAbsolutePath());
                startedForStills = true;
            } catch (IOException e) {
                Log.e(TAG, "could not open still metadata file: " + e);
                return;
            }
        }
        mCamera2Proxy.captureStills(mode, shots, stops, writeRaw, dir, writer);

        if (startedForStills) {
            // Close the metadata file once the burst has drained. The delay is generous:
            // a RAW burst writes tens of MB per shot.
            final RecordingWriter w = writer;
            new Handler(getMainLooper()).postDelayed(w::stopRecording, 2000L + 1500L * shots);
        }
        Log.i(TAG, "still burst " + mode + " x" + shots + " -> " + dir);
    }

    /** Pocket's door, while it waits for the phone to rest; null otherwise. */
    private StopShot mStopShot;

    /**
     * Opened by EpochRift Pocket with {@link StopShot#ACTION}: OBJECT, a line that says when the
     * phone is steady, the person's own press, then back to Pocket. Once per opening; the camera has to exist first, so it
     * waits for it the way the still-burst extra does.
     */
    private void maybeStopShotFromIntent() {
        if (!StopShot.ACTION.equals(getIntent().getAction())) {
            return;
        }
        getIntent().setAction(null);
        final Handler handler = new Handler(getMainLooper());
        final int[] attempts = {0};
        handler.post(new Runnable() {
            @Override
            public void run() {
                CameraCaptureFragment frag = getmCameraCaptureFragment();
                if (mCamera2Proxy == null || frag == null || frag.getView() == null) {
                    if (++attempts[0] < 40) {
                        handler.postDelayed(this, 500L);
                    } else {
                        Log.w(TAG, "gave up waiting for the camera for Pocket's stop shot");
                    }
                    return;
                }
                mCaptureModeManager.setMode(CaptureModeManager.Mode.OBJECT);
                frag.refreshModeHighlight();
                frag.keepAwake();
                frag.showStatus(StopShot.REST_LINE);
                // The press is the person's (Josh, 2026-12-03): the gyro only says when it's
                // steady. Their next OBJECT press hands back to Pocket once it's written.
                mCaptureModeManager.setAfterNextComposite(() -> {
                    setResult(RESULT_OK);
                    finish();
                });
                mStopShot = new StopShot(CameraCaptureActivity.this, steady -> {
                    CameraCaptureFragment f = getmCameraCaptureFragment();
                    if (f == null || mCaptureModeManager.getMode() != CaptureModeManager.Mode.OBJECT
                            || mCaptureModeManager.isCompositeActive()) {
                        return;
                    }
                    f.keepAwake();
                    f.showStatus(steady ? StopShot.STEADY_LINE : StopShot.REST_LINE);
                });
                mStopShot.begin();
            }
        });
    }

    private void maybeCaptureStillsFromIntent() {
        String mode = getIntent().getStringExtra("still_mode");
        if (mode == null) {
            return;
        }
        getIntent().removeExtra("still_mode");
        final StillCaptureManager.Mode m;
        switch (mode) {
            case "exposure":
                m = StillCaptureManager.Mode.EXPOSURE_BRACKET;
                break;
            case "focus":
                m = StillCaptureManager.Mode.FOCUS_STACK;
                break;
            default:
                m = StillCaptureManager.Mode.SINGLE;
                break;
        }
        final int shots = getIntent().getIntExtra("still_shots", 1);
        final float stops = getIntent().getFloatExtra("still_stops", 2.0f);
        final boolean raw = getIntent().getBooleanExtra("still_raw", true);
        final int jpegQuality = getIntent().getIntExtra("still_jpeg_quality", 0);

        // Wait for the camera to actually exist rather than guessing a delay: an adb-driven
        // launch onto a sleeping screen pauses the activity and releases the camera, so a
        // fixed timer fires into nothing. Poll, with a ceiling.
        final Handler handler = new Handler(getMainLooper());
        final int[] attempts = {0};
        final Runnable tryCapture = new Runnable() {
            @Override
            public void run() {
                if (mCamera2Proxy != null) {
                    if (jpegQuality > 0 && mCamera2Proxy.getStillCaptureManager() != null) {
                        mCamera2Proxy.getStillCaptureManager().setJpegQuality(jpegQuality);
                    }
                    captureStills(m, shots, stops, raw);
                } else if (++attempts[0] < 40) {
                    handler.postDelayed(this, 500L);
                } else {
                    Log.w(TAG, "gave up waiting for the camera to fire a still burst");
                }
            }
        };
        // Initial delay lets AE/AWB converge before the first frame of the bracket.
        handler.postDelayed(tryCapture, 2500L);
    }

    /**
     * Handles camera operation requests from other threads.  Necessary because the Camera
     * must only be accessed from one thread.
     * <p>
     * The object is created on the UI thread, and all handlers run there.  Messages are
     * sent from other threads, using sendMessage().
     */
    static class CameraHandler extends Handler {
        public static final int MSG_SET_SURFACE_TEXTURE = 0;
        public static final int MSG_DISABLE_SURFACE_TEXTURE = 1;
        public static final int MSG_MANUAL_FOCUS = 2;
        //Not camera control, but camera related  and need to run on UI thread.
        public static final int MSG_UPDATE_WARNING = 3;

        private int viewWidth = 0;
        private int viewHeight = 0;
        private float eventX = 0;
        private float eventY = 0;

        // Weak reference to the Activity; only access this from the UI thread.
        private WeakReference<CameraCaptureActivity> mWeakActivity;

        public CameraHandler(CameraCaptureActivity activity) {
            mWeakActivity = new WeakReference<CameraCaptureActivity>(activity);
        }

        /**
         * Drop the reference to the activity.  Useful as a paranoid measure to ensure that
         * attempts to access a stale Activity through a handler are caught.
         */
        public void invalidateHandler() {
            mWeakActivity.clear();
        }

        void changeManualFocusPoint(float eventX, float eventY, int viewWidth, int viewHeight) {
            this.viewWidth = viewWidth;
            this.viewHeight = viewHeight;
            this.eventX = eventX;
            this.eventY = eventY;
            Log.d(TAG, "manual focus " + eventX + " " + eventY + " " + viewWidth + " " + viewHeight);
            sendMessage(obtainMessage(MSG_MANUAL_FOCUS));
        }

        @Override  // runs on UI thread
        public void handleMessage(Message inputMessage) {
            int what = inputMessage.what;
            Log.d(TAG, "CameraHandler [" + this + "]: what=" + what);

            CameraCaptureActivity activity = mWeakActivity.get();
            if (activity == null) {
                Log.w(TAG, "CameraHandler.handleMessage: activity is null");
                return;
            }
            Camera2Proxy camera2proxy = activity.getmCamera2Proxy();
            switch (what) {
                case MSG_SET_SURFACE_TEXTURE:
                    if (camera2proxy == null) {
                        //Wait for camera to be up, push back message
                        this.sendMessageDelayed(Message.obtain(inputMessage), 100);
                        return;
                    }
                    activity.getmCameraCaptureFragment().handleSetSurfaceTexture((SurfaceTexture) inputMessage.obj);
                    break;
                case MSG_DISABLE_SURFACE_TEXTURE:
                    activity.getmCameraCaptureFragment().handleDisableSurfaceTexture((SurfaceTexture) inputMessage.obj);
                    break;
                case MSG_MANUAL_FOCUS:
                    if (camera2proxy != null) {
                        // make sure it won't cause sync issues with other Camera2Proxy methods
                        camera2proxy.changeManualFocusPoint(
                                eventX, eventY, viewWidth, viewHeight);
                    }
                    break;
                case MSG_UPDATE_WARNING:
                    activity.getmCameraCaptureFragment().updateControls();
                    break;
                default:
                    throw new RuntimeException("unknown msg " + what);
            }
        }
    }
}

