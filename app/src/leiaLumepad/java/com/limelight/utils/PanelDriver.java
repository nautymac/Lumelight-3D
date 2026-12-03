package com.limelight.utils;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.util.Log;
import android.view.Surface;
import android.view.View;

import com.leia.core.LogLevel;
import com.leia.sdk.LeiaSDK;
import com.leia.sdk.views.InputViewsAsset;
import com.leia.sdk.views.InterlacedSurfaceView;
import com.leia.sdk.views.InterlacedSurfaceViewConfigAccessor;
import com.leia.sdk.views.ReconvergenceZoomType;
import com.leia.sdk.views.ScaleType;


/**
 * Leia build of the panel driver, for lightfield panels such as the Lume Pad 2.
 *
 * These panels do not weave the two eyes into fixed screen columns the way a bonded
 * lenticular lens does. The backlight is a diffractive grating that steers its views, and
 * where each view lands depends on where the viewer's face is, tracked by the front cameras.
 * No static shader can follow that, so the weave belongs to Leia's CNSDK: this class stands
 * up an {@link InterlacedSurfaceView}, hands the stream a surface to decode into, and keeps
 * the backlight and the face tracker in step with the app's lifecycle.
 *
 * The lenticular flavour has a do-nothing version of this class with the same shape. Only
 * this one links against CNSDK, which keeps Leia's proprietary code out of a shareable build.
 */
public final class PanelDriver {

    private static final String TAG = "PanelDriver";

    /** Receives the surface the stream should be decoded into, once the panel has one. */
    public interface SurfaceListener {
        void onPanelSurfaceReady(Surface surface);
    }

    /** Told where to draw once the converter has somewhere to take a single view. */
    public interface ConversionListener {
        void onConversionInputReady(Surface input, int width, int height);
    }

    // CNSDK is a process-wide singleton, and both Game and StreamContainer want a driver, so
    // hand out one wrapper rather than initialising the SDK twice.
    private static PanelDriver instance;
    private static boolean initFailed;

    // What became of the attempt to bring CNSDK up, kept as state and not only written to
    // the log. By the time anyone notices there is no 3D and presses the report button, the
    // init lines have long been pushed out of the log buffer by the stream's own chatter:
    // the first report back from a Lume Pad 2 panel carried the last fifty seconds and not
    // one of them. These say the same thing, and they survive.
    private static volatile String initNote = "not attempted (no stream has started yet)";
    private static volatile String trackerNote = "not started";
    private static volatile String cameraNote = "not looked at";

    private final LeiaSDK sdk;
    private InterlacedSurfaceView view;
    // Held weakly: the driver outlives nothing, but it is reached from SDK callbacks that do
    // not say which activity they belong to, and brightness is a property of a window.
    private java.lang.ref.WeakReference<Activity> activityRef;
    // Whether this driver is currently holding the window at full brightness, so the release
    // can tell a real change from a repeat.
    private boolean brightnessPinned;

    // The application, not an activity: the brightness rewrite runs a second after the
    // activity may already be gone.
    private static Context appContext;
    private static final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final String PREF_ASKED_BRIGHTNESS = "leia_asked_brightness_permission";
    private static final int CAMERA_REQUEST = 0x1EA;
    private Object conversionEngine;
    private Surface conversionInput;
    private boolean ready;
    private boolean enabled;
    private boolean hasFocus = true;
    private boolean sideBySide;
    private int sourceWidth;
    private int sourceHeight;
    // The 3D Convergence setting, 0 to 1, with 0.5 meaning "leave the stream as it came".
    private float convergence = 0.5f;
    // Whether the two halves of the frame are being read the other way round.
    private boolean eyeSwap;
    // What the panel was last told about the shape of the frame. Static, and written down
    // rather than left to the log, because the driver is let go at the end of a stream and
    // the log is gone long before a report is made.
    private static volatile String tilingNote = "not set (no stream has been woven yet)";
    // The same, but only written while 3D was on. The line above is nearly always the
    // teardown: leaving 3D and ending the stream both set the shape again, so by the time
    // a report is made it describes a panel that stopped weaving. The first report to
    // carry it at all carried that, and so said nothing about the 3D it was sent to explain.
    private static volatile String tilingNote3D = "not set (3D has not been on yet)";
    // What the face tracker has actually seen, as against whether it started. "Started" was
    // taken for "working" once already; it means only that the tracker is running.
    private static volatile String faceNote = "not watched yet";
    // What was asked of the slide and what the panel kept of it. A connector that drops it
    // looks, from the sofa and from a photograph, exactly like a panel that ignores it.
    private static volatile String slideNote = "not set yet";

    // The tracker is a shared service, and asking for it does not always get it at once: it
    // can still be letting go of its last client. So once 3D is on, the ask is repeated a
    // few times until the SDK says the tracker is running, and from then on the viewer's
    // position is written to the log now and then. Whether the weave is following a face
    // can be read there rather than judged by eye.
    private static final int TRACKER_ATTEMPTS = 5;
    private static final long TRACKER_RETRY_MS = 400;
    private static final int FACE_SAMPLES_FAST = 10;
    private int trackerAttempt;
    private int faceSamples;
    private int facesSeen;
    private String lastFace = "none";
    private boolean viewerAnnounced;
    private boolean trackerReasked;
    private String remedies = "";
    private boolean noFaceModeOff;
    // The first-generation panel's backlight switch, held only once it has been needed.
    private com.leia.android.lights.LeiaDisplayManager legacyLights;
    private boolean legacyLightsOn;

    // The tracker runs in a system service of its own, and Android only lets a service use
    // the camera while something in front lends it the right: a service CNSDK brings up
    // from here is bound without that (BIND_AUTO_CREATE | BIND_IMPORTANT only), so whether
    // its camera opens depends on the state the service happened to be in when it went
    // foreground. On the device that came out as the camera refused ("disabled by policy")
    // whenever the service process was young, and fine once it had been up a while. So for
    // as long as 3D is on, this app holds a binding of its own that passes its foreground
    // camera right along (BIND_INCLUDE_CAPABILITIES). The binder itself is not used.
    private static final String TRACKER_PACKAGE = "com.leia.headtrackingservice";
    private static final String TRACKER_SERVICE = "com.leia.headtrackingservice.HeadTrackingService";
    private static final int FACE_SAMPLES_BEFORE_REASK = 4;
    private static final int FACE_SAMPLES_BEFORE_NO_FACE = 8;
    private static final int FACE_SAMPLES_BEFORE_LEGACY_LIGHTS = 12;
    // Counted in looks, not seconds: the first ten are a second apart and the rest ten
    // seconds, so this lands around two minutes in. Late on purpose -- see the ladder.
    private static final int FACE_SAMPLES_BEFORE_RUNTIME = 18;
    private android.content.ServiceConnection trackerLease;

    private PanelDriver(LeiaSDK sdk) {
        this.sdk = sdk;
    }

    /**
     * @return the driver for this device's panel, or null when CNSDK will not come up, in
     *         which case the caller falls back to the shader weave.
     */
    public static synchronized PanelDriver get(Context context) {
        if (instance != null || initFailed) {
            return instance;
        }

        Log.i(TAG, "Bringing up CNSDK for the panel");
        initNote = "started, nothing back from CNSDK yet";
        askForCamera(context);
        reportConversionEngine(context);
        try {
            LeiaSDK sdk = LeiaSDK.getInstance();
            if (sdk == null) {
                LeiaSDK.InitArgs initArgs = new LeiaSDK.InitArgs();

                // All four of these matter. Passing only the application, as an earlier
                // version did, made createSDK hand back null without so much as an
                // exception, and without even loading its native library.
                initArgs.platform.app = (Application) context.getApplicationContext();
                initArgs.platform.context = context;
                if (context instanceof Activity) {
                    initArgs.platform.activity = (Activity) context;
                }
                initArgs.platform.logLevel = LogLevel.Default;

                // The panel steers its views from the viewer's face, so tracking is the
                // whole point here. Leaving the permission check on lets CNSDK put up its
                // own camera prompt rather than failing silently when the grant is missing.
                initArgs.enableFaceTracking = true;
                initArgs.requiresFaceTrackingPermissionCheck = true;
                initArgs.faceTrackingServerLogLevel = LogLevel.Default;

                // Initialisation runs on: reading the panel's calibration and binding to
                // the backlight service both take a moment. The SDK comes back before any
                // of that has finished, so the driver waits for this callback rather than
                // asking isInitialized() and concluding the panel is not a Leia one.
                initArgs.delegate = new LeiaSDK.Delegate() {
                    @Override
                    public void didInitialize(LeiaSDK initialised) {
                        Log.i(TAG, "Leia lightfield panel ready");
                        initNote = "panel ready (CNSDK initialised)";
                        onInitialised(initialised);
                    }

                    // CNSDK 0.8 added a licence check. It is off unless InitArgs asks for it,
                    // which this does not, but if it ever refuses the panel will simply stay
                    // flat, so say so where it can be seen.
                    // No @Override: 0.6's delegate has no such method, and this file is
                    // built against both lines. It is still the override on 0.8 and 0.10.
                    public void invalidLicense(LeiaSDK sdk, String reason) {
                        Log.e(TAG, "CNSDK refused its licence: " + reason);
                        initNote = "licence refused: " + reason;
                    }

                    @Override
                    public void onFaceTrackingStarted(LeiaSDK sdk) {
                        Log.i(TAG, "Face tracking started");
                        trackerNote = "started";
                    }

                    @Override
                    public void onFaceTrackingStopped(LeiaSDK sdk) {
                        Log.i(TAG, "Face tracking stopped");
                        trackerNote = "stopped";
                    }

                    @Override
                    public void onFaceTrackingFatalError(LeiaSDK sdk) {
                        Log.w(TAG, "Face tracking hit a fatal error; depth will not follow the viewer");
                        trackerNote = "fatal error -- the weave cannot follow the viewer";
                    }
                };

                sdk = LeiaSDK.createSDK(initArgs);
            }

            if (sdk == null) {
                Log.w(TAG, "createSDK returned null; this is probably not a Leia panel");
                initNote = "createSDK returned null -- CNSDK did not take this device for a"
                        + " panel it can drive. On the 0.8 and 0.10 lines the core is loaded"
                        + " from the device's own com.leialoft.display.config, so a device"
                        + " carrying an older line has nothing for this build to load.";
                initFailed = true;
                return null;
            }

            // The panel is a Leia one, so this driver owns the weave from here even while
            // the SDK is still starting up. Anything asked of it before didInitialize
            // arrives is held back by pendingState().
            instance = new PanelDriver(sdk);
            if (initNote.startsWith("started")) {
                initNote = "CNSDK created, waiting for the panel to report ready";
            }
            appContext = context.getApplicationContext();
            if (context instanceof Activity) {
                instance.activityRef = new java.lang.ref.WeakReference<>((Activity) context);
            }
            return instance;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to bring up CNSDK", t);
            initNote = "init failed: " + t;
            initFailed = true;
            return null;
        }
    }

    /** Applies whatever was asked for while the SDK was still coming up. */
    private static synchronized void onInitialised(LeiaSDK sdk) {
        try {
            // Left to itself the panel drops out of 3D the moment the tracker loses the
            // face, and comes back when it finds it again. Turning your head, or a change
            // in the light, is enough. What that looks like from the sofa is 3D that works
            // sometimes and not others.
            sdk.enableNoFaceMode(false);

            // A session that ended without putting the panel back leaves it in 3D. Clear it
            // here and let applyState turn it on again if this stream actually wants it.
            sdk.enableBacklight(false);
        } catch (Throwable t) {
            Log.w(TAG, "Could not settle the panel's initial state: " + t);
        }

        if (instance != null) {
            instance.ready = true;
            instance.applyState();
        }
    }

    /**
     * Says whether the panel's own 2D-to-3D conversion can be reached from here.
     *
     * The engine is not part of CNSDK: it lives in a separate system package and is loaded
     * into this process at runtime, so its absence is a normal outcome rather than a fault.
     * Nothing depends on the answer yet -- it is logged so the next step has ground to
     * stand on.
     */
    private static void reportConversionEngine(Context context) {
        try {
            com.leiainc.leiamediasdk.LeiaMediaSDK media =
                    com.leiainc.leiamediasdk.LeiaMediaSDK.getInstance(context);
            if (media == null) {
                Log.i(TAG, "No Leia conversion engine on this device");
                return;
            }
            android.content.Context service =
                    com.leiainc.leiamediasdk.LeiaMediaSDK.serviceContext(context);
            Log.i(TAG, "Leia conversion engine available, service context "
                    + (service == null ? "missing" : "ready"));
        } catch (Throwable t) {
            Log.w(TAG, "Could not look for the Leia conversion engine: " + t);
        }
    }

    /**
     * The panel's per-eye resolution, or null when it will not say. Read without naming the
     * type: CNSDK 0.6 hands this out as the field {@code Config.viewResolution} and 0.8
     * renamed it to {@code getViewResolution()}, and this file is built against both lines.
     */
    private static int[] perEyeResolution(Object config) {
        if (config == null) {
            return null;
        }
        Object vector = null;
        try {
            vector = config.getClass().getMethod("getViewResolution").invoke(config);
        } catch (Throwable ignored) {
            try {
                vector = config.getClass().getField("viewResolution").get(config);
            } catch (Throwable alsoIgnored) {
                return null;
            }
        }
        if (vector == null) {
            return null;
        }
        try {
            int x = ((Number) vector.getClass().getField("x").get(vector)).intValue();
            int y = ((Number) vector.getClass().getField("y").get(vector)).intValue();
            return x > 0 && y > 0 ? new int[]{x, y} : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * CNSDK is asked to check the camera grant for itself ({@code
     * requiresFaceTrackingPermissionCheck}), and on the panel this was written against its
     * own prompt appeared and that was enough. It is not enough everywhere: where the prompt
     * never comes up, face tracking has no camera and the panel can stay flat with nothing
     * said on screen. So the grant is read here too -- the report carries the answer -- and
     * asked for plainly when it is missing.
     */
    private static void askForCamera(Context context) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) {
                cameraNote = "granted at install time (Android 5)";
                return;
            }
            boolean granted = context.checkSelfPermission(android.Manifest.permission.CAMERA)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (granted) {
                cameraNote = "granted";
                return;
            }
            cameraNote = "NOT granted -- face tracking has no camera";
            if (context instanceof Activity) {
                Log.w(TAG, "The camera grant is missing; asking for it before CNSDK starts");
                ((Activity) context).requestPermissions(
                        new String[]{android.Manifest.permission.CAMERA}, CAMERA_REQUEST);
                cameraNote = "NOT granted -- just asked for it, so 3D needs another go";
            }
        } catch (Throwable t) {
            cameraNote = "could not be read: " + t;
        }
    }

    /**
     * A few lines for the debug report. The first one answers the only question that
     * matters: is this app driving the panel, or weaving for itself with the panel's 3D
     * backlight switched off.
     */
    public static String status() {
        PanelDriver driver = instance;
        StringBuilder out = new StringBuilder();
        out.append("  driver       : ").append(driver == null
                ? "not held -- it is taken when a stream starts and let go when one ends,"
                        + " so this only says anything during a stream"
                : "live").append('\n');
        out.append("  cnsdk init   : ").append(initNote).append('\n');
        out.append("  camera grant : ").append(cameraNote).append('\n');
        out.append("  face tracker : ").append(trackerNote).append('\n');
        out.append("  faces seen   : ").append(faceNote).append('\n');
        if (driver != null) {
            String light;
            try {
                light = driver.sdk.getBacklight() ? "3D (on)" : "2D (off)";
            } catch (Throwable t) {
                light = "could not be read: " + t;
            }
            out.append("  backlight    : ").append(light)
                    .append(driver.legacyLightsOn
                            ? " -- held on by the first-generation switch" : "")
                    .append('\n');
        }
        out.append("  tiling in 3D : ").append(tilingNote3D).append('\n');
        out.append("  tiling now   : ").append(tilingNote).append('\n');
        out.append("  view slide   : ").append(slideNote).append('\n');
        if (driver != null) {
            out.append("  panel ready  : ").append(driver.ready).append('\n');
            out.append("  3d enabled   : ").append(driver.enabled).append('\n');
            out.append("  stream frame : ").append(driver.sourceWidth).append('x')
                    .append(driver.sourceHeight)
                    .append(driver.sideBySide ? " (two eyes side by side)" : " (one view)")
                    .append('\n');
            out.append("  weave view   : ")
                    .append(driver.view == null ? "not created" : "created").append('\n');
            out.append("  converter    : ")
                    .append(driver.conversionEngine == null ? "not in use" : "running")
                    .append('\n');
        }
        return out.toString();
    }

    /**
     * Trims a single view down to what the panel can resolve per eye.
     *
     * The converter's cost follows the size it is handed, and this panel reports 1920x1200 as
     * what one eye actually sees. Anything past that is detail computed and then thrown away,
     * at the price of frames: handed the stream's full 2560 width it managed about fifteen a
     * second. The stream itself is untouched -- the host still renders at full size, so text
     * arrives sharp and is scaled down here rather than drawn small there, which is what made
     * lowering the stream resolution look broken.
     */
    private int[] limitToViewResolution(int width, int height) {
        try {
            if (sdk != null) {
                int[] perEye = perEyeResolution(sdk.getConfig());
                if (perEye != null && width > perEye[0]) {
                    int limited = (int) Math.round(height * (double) perEye[0] / width);
                    return new int[]{perEye[0], limited};
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the panel's view resolution: " + t);
        }
        return new int[]{width, height};
    }

    /**
     * Hands the panel's surface to its own converter, and asks for somewhere to put a single
     * view in return.
     *
     * The converter is built on a thread of its own because the call blocks while its
     * rendering thread comes up -- around a second, and on the main thread that is a frozen
     * screen. It also has to be the only thing holding the surface: an EGL window surface
     * cannot be made twice over the same one, so nothing else may be drawing there.
     *
     * Returns false when there is no converter to use, which is the ordinary outcome on any
     * device but this one, and leaves the caller to draw the eyes itself.
     */
    public boolean startConversion(Context context, Surface out, int eyeWidth, int eyeHeight,
                                   float strength, ConversionListener listener) {
        final com.leiainc.leiamediasdk.LeiaMediaSDK media =
                com.leiainc.leiamediasdk.LeiaMediaSDK.getInstance(context);
        if (media == null) {
            return false;
        }
        final Context service = com.leiainc.leiamediasdk.LeiaMediaSDK.serviceContext(context);
        if (service == null) {
            return false;
        }

        final int[] size = limitToViewResolution(eyeWidth, eyeHeight);
        final int inputWidth = size[0];
        final int inputHeight = size[1];

        new Thread(() -> {
            long started = System.currentTimeMillis();
            Object engine = media.createMonoVideoSurfaceRenderer(service, out,
                    surfaceTexture -> {
                        // Its default is a square, which would squash the picture; the
                        // converter wants one eye's worth.
                        surfaceTexture.setDefaultBufferSize(inputWidth, inputHeight);
                        Surface input = new Surface(surfaceTexture);
                        synchronized (PanelDriver.class) {
                            conversionInput = input;
                        }
                        listener.onConversionInputReady(input, inputWidth, inputHeight);
                    });
            if (engine == null) {
                Log.w(TAG, "The panel's converter would not start");
                return;
            }
            synchronized (PanelDriver.class) {
                conversionEngine = engine;
            }
            applyStrength(engine, strength);
            Log.i(TAG, "Panel converter ready in " + (System.currentTimeMillis() - started)
                    + "ms, one view at " + inputWidth + "x" + inputHeight);
        }, "leia-converter").start();

        return true;
    }

    /**
     * How much depth the converter makes, from the 3D Effect Strength setting.
     *
     * That setting used to reach only the depth shader, which this path skips, so on this
     * panel it moved and nothing changed. 0.3 is the gain p3d-lumepad settled on after
     * comparing it against real side by side footage, and it lands at the slider's midpoint,
     * which is where the setting starts; the far end doubles it. Convergence is left to the
     * converter, which re-aims it scene by scene -- fixing it by hand was tried there and was
     * worse.
     */
    private static void applyStrength(Object engine, float strength) {
        if (!(engine instanceof com.leiainc.leiamediasdk.interfaces.MonoVideoSurfaceRenderer)) {
            return;
        }
        float gain = 0.3f * Math.max(0f, strength);
        try {
            ((com.leiainc.leiamediasdk.interfaces.MonoVideoSurfaceRenderer) engine)
                    .setGainMultiplier(gain);
            Log.i(TAG, "Panel converter depth gain " + gain);
        } catch (Throwable t) {
            Log.w(TAG, "Could not set the converter's depth: " + t);
        }
    }

    /** Lets the converter go. Blocks on its rendering thread, so keep it off the main one. */
    public void stopConversion() {
        Object engine;
        Surface input;
        synchronized (PanelDriver.class) {
            engine = conversionEngine;
            input = conversionInput;
            conversionEngine = null;
            conversionInput = null;
        }
        if (engine instanceof com.leiainc.leiamediasdk.interfaces.MonoVideoSurfaceRenderer) {
            try {
                ((com.leiainc.leiamediasdk.interfaces.MonoVideoSurfaceRenderer) engine).release();
            } catch (Throwable t) {
                Log.w(TAG, "Could not release the panel's converter: " + t);
            }
        }
        if (input != null) {
            input.release();
        }
    }

    /** True: on this panel CNSDK produces the interlaced frame, not the shader. */
    public boolean ownsInterlacing() {
        return true;
    }

    /**
     * Builds the view that shows the stream. What comes back draws the woven frame; the
     * stream itself is decoded into the surface handed to {@code listener}, which arrives
     * once CNSDK has one to give.
     */
    public View createStreamView(Context context, int width, int height,
                                 SurfaceListener listener) {
        try {
            InterlacedSurfaceView created = new InterlacedSurfaceView(context);

            sourceWidth = width;
            sourceHeight = height;

            // CNSDK owns the texture the frames land in, and tells us when it is ready. The
            // size has to go in here: a texture left at its default size crops the stream
            // to whatever corner happens to fit, which is what the picture did before.
            InputViewsAsset asset = new InputViewsAsset();
            asset.CreateEmptySurfaceForVideo(width, height, surfaceTexture -> {
                surfaceTexture.setDefaultBufferSize(width, height);
                listener.onPanelSurfaceReady(new Surface(surfaceTexture));
            });
            created.setViewAsset(asset);

            view = created;
            applySourceSize();
            applyTiling();
            return created;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to create the Leia stream view", t);
            return null;
        }
    }

    /**
     * Tells the panel how to read the frames it is given: side by side means two views to
     * pull apart, otherwise the frame is a single view and the panel shows it flat.
     */
    public void setStereoContent(boolean sideBySide) {
        this.sideBySide = sideBySide;
        applyTiling();
    }

    /**
     * Tells the panel the size of the frames it is being given. Without this it has no idea
     * what shape the stream is and scales it to fit its own guess, which showed up as a
     * wildly cropped and magnified picture.
     */
    public void setSourceSize(int width, int height) {
        sourceWidth = width;
        sourceHeight = height;
        applySourceSize();
    }

    private void applySourceSize() {
        if (view == null || sourceWidth <= 0 || sourceHeight <= 0) {
            return;
        }
        // The size the panel is told depends on whether the frame is split (see applyTiling).
        applyTiling();
        Log.i(TAG, "Panel source size " + sourceWidth + "x" + sourceHeight);
    }

    /**
     * The 3D Convergence setting, for a stream that arrives already holding two views.
     *
     * The depth itself belongs to the host: it rendered the two eyes and nothing here can
     * move them further apart. What can still be moved is where they meet -- the panel
     * slides the two views against each other, which carries the whole scene through the
     * screen and is what brings a doubled HUD or doubled subtitles back together.
     *
     * On a panel that weaves for itself this setting used to do nothing at all: it reached
     * only the depth shader, which such a panel never runs.
     *
     * CNSDK takes the slide as a fraction of the picture's width and splits it between the
     * eyes, so a few percent is already a long way. The slider's ends are kept at five, and
     * its middle is exactly zero -- there the weave samples the stream as it came.
     */
    public void setConvergence(float ratio) {
        convergence = ratio;
        applyConvergence();
    }

    /**
     * Reads the two halves of the frame the other way round, for a stream whose eyes arrive
     * swapped. Depth then reads the right way up instead of inside out.
     *
     * The panel has no setting for this, so the slide does it. One whole view's worth of
     * slide moves what the left eye reads onto the right half of the frame and the other
     * way about, which is the swap exactly: the shader offsets each view inside its own
     * half before placing it, so a slide of one half-width lands each view in its
     * neighbour. The ordinary convergence slide rides on top of it.
     */
    public void setEyeSwap(boolean swap) {
        eyeSwap = swap;
        applyConvergence();
    }

    /** A whole view across: what turns the pair round. See {@link #setEyeSwap}. */
    private static final float SWAP_SLIDE = -2f;
    /** How far the slider's ends reach, as a fraction of one eye's width. */
    private static final float CONVERGENCE_RANGE = 0.2f;

    /** The slide to ask of the panel, as a fraction of one eye's width. */
    private float convergenceAmount() {
        // Only a frame this side knows holds two views can be re-aimed. The converter's
        // frames are left alone: it aims them scene by scene from the depth it just worked
        // out, which is better than any fixed number (see applyStrength).
        if (!(sideBySide && enabled) || conversionEngine != null) {
            return 0f;
        }
        // The setting reads 0 for in front of the screen and 100 for behind it. Pushing the
        // scene back means the views move towards each other, which is the negative
        // direction here, so the sign runs the other way to the setting.
        float amount = (0.5f - convergence) * CONVERGENCE_RANGE;
        return eyeSwap ? amount + SWAP_SLIDE : amount;
    }

    /**
     * The zoom that goes with the slide. A small slide would otherwise walk the picture's
     * edge into view, and the zoom shrinks it just enough to keep that out; at a whole
     * view's worth of slide the same arithmetic would turn the picture inside out, so the
     * swap goes without it. What shows at the edge there is a sliver of the other eye.
     */
    private ReconvergenceZoomType convergenceZoom() {
        return Math.abs(convergenceAmount()) > 1f
                ? ReconvergenceZoomType.None
                : ReconvergenceZoomType.ZoomXY;
    }

    private void applyConvergence() {
        if (view == null) {
            return;
        }
        float amount = convergenceAmount();
        try {
            view.setReconvergenceAmount(amount, convergenceZoom());
            // Read back what the panel kept. This catches a value the SDK clamped or
            // refused on the way in -- it does NOT prove the weave uses it, since the
            // config is only a holder and hands back whatever was last put in. Whether the
            // shader honours it at all depends on a compile-time switch in CNSDK
            // (ENABLE_RECONVERGENCE) that cannot be read from here.
            float got;
            try (InterlacedSurfaceViewConfigAccessor config = view.getConfig()) {
                got = config.getReconvergenceAmount();
            }
            slideNote = "asked " + amount + ", panel holds " + got
                    + ", zoom " + convergenceZoom()
                    + (eyeSwap ? ", eyes swapped" : "")
                    + (Math.abs(got - amount) > 0.001f ? " -- CHANGED ON THE WAY IN" : "");
            Log.i(TAG, "Panel convergence slide: " + slideNote);
        } catch (Throwable t) {
            slideNote = "could not be set: " + t;
            Log.w(TAG, "Could not set the panel's convergence: " + t);
        }
    }

    public void set3DMode(boolean enabled) {
        this.enabled = enabled;
        applyState();
    }

    public void onResume() {
        try {
            sdk.onResume();
            if (view != null) {
                view.onResume();
            }
        } catch (Throwable t) {
            Log.w(TAG, "CNSDK onResume failed: " + t);
        }
        applyState();
    }

    public void onPause() {
        try {
            // Drop the backlight and the camera before going to the background, so another
            // app is not left looking at a panel still running in 3D. Brightness goes first,
            // for the reason given in applyState.
            applyBrightness(false);
            mainHandler.removeCallbacks(trackerWatch);
            legacyBacklight(false);
            sdk.enableBacklight(false);
            sdk.enableFaceTracking(false);
            lendCameraToTracker(false);
            if (view != null) {
                view.onPause();
            }
            sdk.onPause();
        } catch (Throwable t) {
            Log.w(TAG, "CNSDK onPause failed: " + t);
        }
    }

    /**
     * Takes CNSDK down with the activity that started it.
     *
     * The driver is a process-wide singleton but the SDK is not free of the activity it was
     * built with: that goes into InitArgs, and a stream leaving takes the activity with it.
     * Held past that, the SDK keeps a reference to something destroyed, and the next stream
     * asks it to track faces and is told no -- with the camera free and no other app in the
     * way, which is a confusing place to start looking. Building it again costs about a
     * tenth of a second and gets an SDK that belongs to the activity now on screen.
     */
    public static synchronized void shutdown() {
        PanelDriver driver = instance;
        if (driver == null) {
            return;
        }
        instance = null;
        initFailed = false;

        driver.applyBrightness(false);
        mainHandler.removeCallbacks(driver.trackerWatch);
        // Whatever was lit the first-generation way goes back to 2D with the stream. A
        // panel left in 3D weaves whatever is on screen next, which is not ours to leave.
        driver.legacyBacklight(false);
        driver.lendCameraToTracker(false);
        driver.stopConversion();
        try {
            if (driver.view != null) {
                driver.view.releaseInputViewsAsset();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not release the panel's view asset: " + t);
        }
        driver.view = null;
        driver.ready = false;
        try {
            LeiaSDK.shutdownSDK();
            Log.i(TAG, "CNSDK shut down with the stream");
        } catch (Throwable t) {
            Log.w(TAG, "CNSDK would not shut down: " + t);
        }
    }

    /**
     * Pins the window to full brightness while the panel is in 3D, and lets it go otherwise.
     *
     * In 3D the panel runs on the diffractive light alone, with the uniform backlight off, so
     * the same system brightness looks darker than it does in 2D. Adaptive brightness then
     * makes it worse without showing it: on this device it held the panel at 203 against a
     * system setting of 252. Tied to the 3D state rather than to the stream, so a side by side
     * stream watched flat does not sit at full brightness for no reason. It is a window
     * attribute, so it goes with the activity in any case.
     *
     * Gated by BuildConfig.FORCE_MAX_BRIGHTNESS (per panel flavour). That problem is specific
     * to the Lume Pad 2's backlight; RedMagic's own adaptive brightness already does the right
     * thing without it, so on that flavour this is a no-op -- no window override, no system
     * settings permission prompt, nothing.
     */
    private void applyBrightness(boolean threeD) {
        if (!com.limelight.BuildConfig.FORCE_MAX_BRIGHTNESS) {
            return;
        }
        final Activity activity = activityRef == null ? null : activityRef.get();
        if (activity != null) {
            activity.runOnUiThread(() -> {
                try {
                    android.view.WindowManager.LayoutParams params =
                            activity.getWindow().getAttributes();
                    float wanted = threeD ? 1.0f
                            : android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                    if (params.screenBrightness != wanted) {
                        params.screenBrightness = wanted;
                        activity.getWindow().setAttributes(params);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Could not set the window's brightness: " + t);
                }
            });
        }

        if (threeD) {
            brightnessPinned = true;
            askForBrightnessPermission(activity);
        } else if (brightnessPinned) {
            brightnessPinned = false;
            scheduleBrightnessRewrite();
        }
    }

    /**
     * Writes the system brightness again once the panel has left 3D.
     *
     * Releasing the window's hold is not enough on this panel. Android's own brightness comes
     * back at once -- measured, it is at the system level within a second -- but the panel
     * itself stays at full until something writes the system brightness again, which is why
     * moving the slider by hand fixed it. So this makes that write: one step up and back to
     * where it was, since writing an unchanged value is not passed on.
     *
     * It waits a second first, for the backlight to finish changing mode; a write that lands
     * while it is still switching is the one that gets lost. Without permission to modify
     * system settings it does nothing, and the panel behaves as it did before.
     */
    private static void scheduleBrightnessRewrite() {
        mainHandler.removeCallbacks(BRIGHTNESS_REWRITE);
        mainHandler.postDelayed(BRIGHTNESS_REWRITE, 1000);
    }

    private static final Runnable BRIGHTNESS_REWRITE = () -> {
        final Context context = appContext;
        if (context == null || !android.provider.Settings.System.canWrite(context)) {
            return;
        }
        final android.content.ContentResolver resolver = context.getContentResolver();
        final String key = android.provider.Settings.System.SCREEN_BRIGHTNESS;
        final int level = android.provider.Settings.System.getInt(resolver, key, -1);
        if (level < 0) {
            return;
        }
        try {
            android.provider.Settings.System.putInt(resolver, key, level < 255 ? level + 1 : level - 1);
            mainHandler.postDelayed(() -> {
                try {
                    android.provider.Settings.System.putInt(resolver, key, level);
                    Log.i(TAG, "Rewrote system brightness " + level + " after leaving 3D");
                } catch (Throwable t) {
                    Log.w(TAG, "Could not put the brightness back: " + t);
                }
            }, 300);
        } catch (Throwable t) {
            Log.w(TAG, "Could not rewrite the brightness: " + t);
        }
    };

    /**
     * Asks, once, for permission to modify system settings, saying what it is for.
     *
     * Only the brightness rewrite needs it, and 3D works without it; the cost of refusing is
     * that the screen can stay bright after a stream until the slider is moved. Asked on the
     * first move into 3D, where it is about to matter, and never again whatever the answer.
     */
    private static void askForBrightnessPermission(final Activity activity) {
        if (activity == null || android.provider.Settings.System.canWrite(activity)) {
            return;
        }
        final android.content.SharedPreferences prefs =
                android.preference.PreferenceManager.getDefaultSharedPreferences(activity);
        if (prefs.getBoolean(PREF_ASKED_BRIGHTNESS, false)) {
            return;
        }
        prefs.edit().putBoolean(PREF_ASKED_BRIGHTNESS, true).apply();

        activity.runOnUiThread(() -> {
            if (activity.isFinishing()) {
                return;
            }
            new android.app.AlertDialog.Builder(activity)
                    .setTitle(com.limelight.R.string.leia_brightness_permission_title)
                    .setMessage(com.limelight.R.string.leia_brightness_permission_message)
                    .setPositiveButton(com.limelight.R.string.leia_brightness_permission_open,
                            (dialog, which) -> {
                                try {
                                    activity.startActivity(new android.content.Intent(
                                            android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                            android.net.Uri.parse("package:" + activity.getPackageName())));
                                } catch (Throwable t) {
                                    Log.w(TAG, "Could not open the settings permission screen: " + t);
                                }
                            })
                    .setNegativeButton(com.limelight.R.string.leia_brightness_permission_later, null)
                    .show();
        });
    }

    public void onWindowFocusChanged(boolean hasFocus) {
        this.hasFocus = hasFocus;
        applyState();
    }

    /**
     * Tells the panel how the frame is laid out, and what to do with it.
     *
     * A frame that holds two views is split in two whichever way 3D stands: with the weave
     * off the panel is asked for a single view instead, and shows the left eye alone,
     * filling the screen. Calling the whole side-by-side frame one picture, as this did
     * before, is what left the nubia Pad 3D showing both eyes shrunk into the middle of the
     * screen with black to either side once 3D was switched off -- and there is no other
     * flat view of a side-by-side stream than one of its halves.
     */
    private void applyTiling() {
        if (view == null) {
            return;
        }
        boolean split = sideBySide;
        boolean singleView = sideBySide && !enabled;
        // A half side-by-side frame (each eye squeezed to half width to share a 16:9 frame)
        // is declared twice as wide, so each tile has the scene's own shape. FIT_CENTER then
        // shows it at that shape: 16:9 on the RedMagic's 16:10 panel gets black bars top and
        // bottom, as the flat picture does. Stretching split tiles with FILL, as before,
        // undid the squeeze but also pulled 16:9 out to 16:10 (no bars, everything taller).
        // A full side-by-side frame (each eye whole, much wider than one picture) and the
        // converter's frames (built two panel-shaped eyes wide) already have tiles of the
        // right shape.
        boolean halfSbs = split && sourceWidth > 0 && sourceHeight > 0
                && (float) sourceWidth / sourceHeight < 2.2f;
        // Which of the two ways to say it depends on the connector this build carries.
        //
        // 0.8 and 0.10 keep a source size wider than the frame they are handed, so the
        // frame is declared twice as wide and every tile stays FIT_CENTER: a 16:9 stream
        // then gets in 3D the same black bars it has flat. Checked on the RedMagic at
        // 1080p.
        //
        // 0.6 does not keep it. The tile stays half-shaped and FIT_CENTER draws it in a
        // half-width column down the middle with black to either side -- which is what the
        // nubia Pad 3D showed, picture shrunk to half the screen the moment 3D came on.
        // There the squeeze has to be taken out by stretching the tile with FILL. The cost
        // is that FILL pulls a stream of any other shape out to the panel's own, so on that
        // connector a stream cut to the panel's ratio is the one that comes out right -- in
        // 2560x1600 nothing is stretched at all.
        boolean declareWide = halfSbs && com.limelight.BuildConfig.CNSDK_KEEPS_WIDE_SOURCE;
        int declaredWidth = declareWide ? sourceWidth * 2 : sourceWidth;
        if (sourceWidth > 0 && sourceHeight > 0) {
            try {
                view.setSourceSize(declaredWidth, sourceHeight);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to set the panel source size", t);
            }
        }
        ScaleType scale = halfSbs && !declareWide ? ScaleType.FILL : ScaleType.FIT_CENTER;
        try {
            view.setSingleViewMode(singleView);
        } catch (Throwable t) {
            Log.w(TAG, "Could not set single view mode: " + t);
        }
        try (InterlacedSurfaceViewConfigAccessor config = view.getConfig()) {
            config.setNumTiles(split ? 2 : 1, 1);
            config.setScaleType(scale);
            // Which half is shown on its own. Swapped eyes mean the other one.
            config.setSingleViewIndex(eyeSwap ? 1 : 0);
            com.leia.core.Vector2i size = config.getSourceSize();
            tilingNote = "tiles " + config.getNumTilesX() + "x" + config.getNumTilesY()
                    + ", frame " + sourceWidth + "x" + sourceHeight
                    + " declared as " + (size == null ? "null" : size.x + "x" + size.y)
                    + ", scale " + config.getScaleType()
                    + ", view " + view.getWidth() + "x" + view.getHeight()
                    + ", slide " + convergenceAmount() + " " + convergenceZoom()
                    + (singleView ? ", single view " + config.getSingleViewIndex()
                                  : ", weaving")
                    + (eyeSwap ? ", eyes swapped" : "");
            Log.i(TAG, "Panel tiling: " + tilingNote);
        } catch (Throwable t) {
            tilingNote = "could not be set: " + t;
            Log.w(TAG, "Failed to set Leia tiling: " + t);
        }
        // There is no way to check that single view mode took: the config hands back what
        // was put into it, and nothing reports what the shader did. If it is ignored the
        // screen shows a weave with the 3D backlight off, which is a fine interference
        // pattern rather than a picture -- distinctive enough to name in the report notes
        // and ask about.
        if (enabled) {
            tilingNote3D = tilingNote;
        }
        applyConvergence();
    }

    /**
     * The backlight and the face tracker are shared with whatever else is on screen, so they
     * only run while this app is both in 3D and in front.
     */
    private void applyState() {
        if (!ready) {
            // Whatever is wanted here is applied again from didInitialize.
            return;
        }
        // The shape of the frame is set here first and again at the end. On the way out of
        // 3D the backlight goes off below, and a panel whose backlight is already off was
        // seen keeping the layout it had -- the picture stayed squeezed into the middle of
        // the screen after leaving 3D. Set while it is still weaving, the change lands.
        applyTiling();
        boolean active = enabled && hasFocus;
        // Order matters on the way out of 3D. Switching the backlight back to 2D while the
        // window still holds full brightness left the panel at full brightness after the app
        // had gone -- moving the system slider was what brought it back, which says whatever
        // took the level at the switch kept it. So the window lets go first, and the backlight
        // changes mode at the brightness it is about to live with. Going in, the backlight
        // switches first and the brightness follows.
        if (!active) {
            applyBrightness(false);
        }
        lendCameraToTracker(active);
        try {
            // enable, not start. Starting only runs a tracker that is already enabled, and
            // this app never enabled one: what came of that was a panel weaving from a
            // default viewpoint -- the frame carried its disparity, the log said nothing,
            // and it simply did not read as 3D. Enabling reports whether it took, so say so
            // when it does not rather than leaving it to be discovered by eye.
            boolean tracking = sdk.enableFaceTracking(active);
            if (active && !tracking) {
                Log.w(TAG, "The panel would not start tracking faces; 3D will look flat."
                        + " Another app holding the tracker is the usual reason.");
            }
            sdk.enableBacklight(active);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to set Leia panel state: " + t);
        }
        if (active) {
            armFaceTracking();
            applyBrightness(true);
        } else {
            mainHandler.removeCallbacks(trackerWatch);
            // Hand the panel back as it was found. See legacyBacklight.
            legacyBacklight(false);
        }
        applyTiling();
    }

    /** 3D has just come on, by the gesture or at connect: check the tracker from the start. */
    private void armFaceTracking() {
        mainHandler.removeCallbacks(trackerWatch);
        trackerAttempt = 0;
        faceSamples = 0;
        facesSeen = 0;
        lastFace = "none";
        viewerAnnounced = false;
        trackerReasked = false;
        remedies = "";
        noFaceModeOff = false;
        mainHandler.postDelayed(trackerWatch, TRACKER_RETRY_MS);
    }

    /** Holds, or lets go of, the binding that lends the tracker this app's camera right. */
    private void lendCameraToTracker(boolean hold) {
        final Context context = appContext;
        if (context == null) {
            return;
        }
        if (hold) {
            if (trackerLease != null) {
                return;
            }
            android.content.ServiceConnection lease = new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i(TAG, "Holding the tracker service with this app's camera right");
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.w(TAG, "The tracker service went away while 3D was on");
                }
            };
            try {
                android.content.Intent intent = new android.content.Intent();
                intent.setClassName(TRACKER_PACKAGE, TRACKER_SERVICE);
                int flags = Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT
                        | Context.BIND_INCLUDE_CAPABILITIES;
                if (context.bindService(intent, lease, flags)) {
                    trackerLease = lease;
                } else {
                    Log.w(TAG, "Could not bind the tracker service; its camera is on its own");
                    try {
                        context.unbindService(lease);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Could not bind the tracker service: " + t);
            }
        } else if (trackerLease != null) {
            try {
                context.unbindService(trackerLease);
            } catch (Throwable t) {
                Log.w(TAG, "Could not release the tracker service: " + t);
            }
            trackerLease = null;
        }
    }

    private final Runnable trackerWatch = new Runnable() {
        @Override
        public void run() {
            if (!ready || !enabled || !hasFocus) {
                return;
            }
            try {
                if (!sdk.isFaceTrackingStarted()) {
                    trackerAttempt++;
                    // enable arms the tracker and start runs it. The SDK is meant to do the
                    // second on its own after the first, but it is asked for outright here,
                    // since a weave aimed at the default viewpoint looks the same as a
                    // tracker that was never asked.
                    sdk.enableFaceTracking(true);
                    sdk.startFaceTracking(true);
                    boolean started = sdk.isFaceTrackingStarted();
                    Log.i(TAG, "Face tracker " + (started ? "started" : "still not running")
                            + " on attempt " + trackerAttempt + " of " + TRACKER_ATTEMPTS);
                    if (!started) {
                        if (trackerAttempt < TRACKER_ATTEMPTS) {
                            mainHandler.postDelayed(this, TRACKER_RETRY_MS);
                        } else {
                            Log.w(TAG, "The tracker would not start; the weave is aimed at"
                                    + " the default viewpoint");
                            announce(com.limelight.R.string.leia_tracking_unavailable);
                        }
                        return;
                    }
                }
                com.leia.core.Vector3 face = sdk.getPrimaryFace();
                boolean seen = face != null && (face.x != 0f || face.y != 0f || face.z != 0f);
                faceSamples++;
                if (seen) {
                    facesSeen++;
                    lastFace = face.x + "," + face.y + "," + face.z;
                }
                Log.i(TAG, "Viewer " + (seen ? "at " + lastFace : "not seen")
                        + " (sample " + faceSamples + ")");
                noteFace();
                if (seen && !viewerAnnounced) {
                    viewerAnnounced = true;
                    announce(com.limelight.R.string.leia_tracking_active);
                }
                // Nobody seen, and the weave has nowhere to aim. Three things are worth
                // trying, each once, safest first. The runtime change goes last on
                // purpose: it is a native call into a tracker that may have no model
                // inside this APK, and if it takes the app down it takes the stream with
                // it. By then the step before has already put a usable picture back.
                if (!seen && !viewerAnnounced) {
                    // Running but seeing nobody usually means its camera never opened (it
                    // is refused, not retried, by the service). Asking once more starts the
                    // service's foreground session over, now under the lease above.
                    if (!trackerReasked && faceSamples >= FACE_SAMPLES_BEFORE_REASK) {
                        trackerReasked = true;
                        Log.w(TAG, "No viewer after " + faceSamples
                                + "s; asking the tracker again in case its camera was refused");
                        sdk.enableFaceTracking(false);
                        sdk.enableFaceTracking(true);
                        remedies += " asked again;";
                    } else if (!noFaceModeOff && faceSamples >= FACE_SAMPLES_BEFORE_NO_FACE) {
                        // The one that changes what is on screen. Seeing nobody, the SDK
                        // turns the 3D backlight off by itself -- the log says "NoFaceMode
                        // active setting backlight to off" -- and the woven frame is then
                        // shown on a flat backlight, which reads as one picture doubled.
                        // Keeping the backlight on at least weaves to a default head
                        // position, which is 3D for a viewer sitting square in front of
                        // the panel.
                        noFaceModeOff = true;
                        try {
                            sdk.enableNoFaceMode(false);
                            Log.w(TAG, "Nobody seen; holding the 3D backlight on and"
                                    + " weaving to the default head position");
                            remedies += " no-face mode off;";
                        } catch (Throwable t) {
                            remedies += " no-face mode would not turn off (" + t + ");";
                        }
                        announce(com.limelight.R.string.leia_tracking_no_face);
                        noteFace();
                    } else if (!legacyLightsOn
                            && faceSamples >= FACE_SAMPLES_BEFORE_LEGACY_LIGHTS) {
                        // Still dark, so CNSDK's own switch is not holding. There is a
                        // second one on these devices, the first-generation framework
                        // library, and on the nubia Pad 3D it is known to work: the Lume
                        // Pad 1 build of this app, which has no face tracking at all and
                        // asks for nothing else, lit that very panel. CNSDK keeps the
                        // weave; this only decides whether the panel is lit for it.
                        legacyBacklight(true);
                        noteFace();
                    } else if (remedies.indexOf("runtime") < 0
                            && faceSamples >= FACE_SAMPLES_BEFORE_RUNTIME) {
                        // The tracker can run in the Leia system service or inside this
                        // process. If the service is the one that cannot open a camera,
                        // the in-app runtime uses the camera right this app already holds.
                        switchTrackerRuntime();
                    }
                }
                // Often while the session settles, then just enough to show it is still alive.
                mainHandler.postDelayed(this, faceSamples < FACE_SAMPLES_FAST ? 1000 : 10000);
            } catch (Throwable t) {
                Log.w(TAG, "Could not check the face tracker: " + t);
            }
        }
    };

    /**
     * The first-generation panel's backlight switch, used only as a way back when CNSDK's
     * own is being overruled. It is a framework shared library on the device, declared
     * optional in the manifest, so on a device without it this does nothing.
     *
     * The backlight is device-wide state, like the SR lens on a desktop panel: left in 3D
     * it follows whatever is on screen next. So anything switched on here is switched back
     * when 3D ends.
     */
    private void legacyBacklight(boolean on) {
        if (!on && !legacyLightsOn) {
            return;
        }
        try {
            if (legacyLights == null) {
                legacyLights = com.leia.android.lights.LeiaSDK.getDisplayManager(appContext);
            }
            if (legacyLights == null) {
                remedies += " no first-generation backlight switch here;";
                return;
            }
            legacyLights.requestBacklightMode(on
                    ? com.leia.android.lights.LeiaDisplayManager.BacklightMode.MODE_3D
                    : com.leia.android.lights.LeiaDisplayManager.BacklightMode.MODE_2D);
            legacyLightsOn = on;
            Log.w(TAG, "Backlight set to " + (on ? "3D" : "2D")
                    + " through the first-generation switch");
            if (on) {
                remedies += " lit it the first-generation way;";
            }
        } catch (Throwable t) {
            remedies += " first-generation backlight would not switch (" + t + ");";
            Log.w(TAG, "Could not use the first-generation backlight switch: " + t);
        }
    }

    /** Writes down what the tracker has actually seen, for the report. */
    private void noteFace() {
        String runtime;
        try {
            runtime = String.valueOf(sdk.getFaceTrackingRuntime());
        } catch (Throwable t) {
            runtime = "unknown";
        }
        faceNote = runtime + " runtime, " + faceSamples + " looks, seen " + facesSeen
                + ", last position " + lastFace
                + ", fatal error " + fatalTrackerError()
                + (remedies.isEmpty() ? "" : ", tried:" + remedies);
    }

    /**
     * What the connector says went wrong with tracking, where it says anything: only the
     * 0.6 line has this call, so it is asked for by name rather than linked against.
     */
    private String fatalTrackerError() {
        try {
            Object error = sdk.getClass().getMethod("isFaceTrackingInFatalError").invoke(sdk);
            if (error == null) {
                return "none";
            }
            int code = error.getClass().getField("code").getInt(error);
            Object message = error.getClass().getField("message").get(error);
            return code == 0 && (message == null || message.toString().isEmpty())
                    ? "none" : code + " " + message;
        } catch (NoSuchMethodException notThere) {
            return "not reported by this connector";
        } catch (Throwable t) {
            return "could not be read (" + t + ")";
        }
    }

    /**
     * Moves tracking to the other runtime -- the Leia system service, or this process --
     * in case the one in use is the reason nobody is seen. Which argument the support check
     * takes differs between connector lines, so it too is asked for by name.
     */
    private void switchTrackerRuntime() {
        try {
            com.leia.sdk.FaceTrackingRuntime now = sdk.getFaceTrackingRuntime();
            com.leia.sdk.FaceTrackingRuntime other =
                    now == com.leia.sdk.FaceTrackingRuntime.InService
                            ? com.leia.sdk.FaceTrackingRuntime.InApp
                            : com.leia.sdk.FaceTrackingRuntime.InService;
            if (!runtimeSupported(other)) {
                remedies += " " + other + " runtime not supported;";
                noteFace();
                return;
            }
            sdk.enableFaceTracking(false);
            sdk.setFaceTrackingRuntime(other);
            sdk.enableFaceTracking(true);
            sdk.startFaceTracking(true);
            Log.w(TAG, "Nobody seen on the " + now + " tracker; moved to " + other);
            remedies += " moved to the " + other + " runtime;";
        } catch (Throwable t) {
            remedies += " runtime would not change (" + t + ");";
        }
        noteFace();
    }

    private boolean runtimeSupported(com.leia.sdk.FaceTrackingRuntime runtime) {
        for (java.lang.reflect.Method m : com.leia.sdk.LeiaSDK.class.getMethods()) {
            if (!"isFaceTrackingRuntimeSupported".equals(m.getName())) {
                continue;
            }
            try {
                Object answer = m.getParameterTypes().length == 1
                        ? m.invoke(null, runtime)
                        : m.invoke(null, runtime, appContext);
                return Boolean.TRUE.equals(answer);
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    private void announce(final int text) {
        final Activity activity = activityRef == null ? null : activityRef.get();
        if (activity == null) {
            return;
        }
        activity.runOnUiThread(() -> android.widget.Toast.makeText(activity, text,
                android.widget.Toast.LENGTH_SHORT).show());
    }
}
