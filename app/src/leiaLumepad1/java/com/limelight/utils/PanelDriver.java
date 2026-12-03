package com.limelight.utils;

import android.app.Activity;
import android.content.Context;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;

import com.leia.android.lights.DisplayConfig;
import com.leia.android.lights.LeiaDisplayManager;
import com.leia.android.lights.LeiaSDK;

import java.lang.ref.WeakReference;
import java.util.Locale;

/**
 * First-generation Lume Pad (LPD-10W) build of the panel driver.
 *
 * This device came before CNSDK and works quite differently from the Lume Pad 2: its
 * diffractive backlight is not steered, there is no face tracking, and the views sit in fixed
 * directions. So the split of work is:
 *
 *   this class  : turn the 3D backlight on and off, and read the panel's own numbers
 *   LumePad1View: weave the two eyes into the panel's columns (fixed pattern, see there)
 *
 * The backlight is the only thing the device is asked to do, and that part is genuinely the
 * device's own: {@code com.leia:leiasdk} is a compile-time shim around the framework shared
 * library {@code com.leia.android.lights}, declared with {@code <uses-library>} in this
 * flavour's manifest and present only on Leia's own hardware. On anything else
 * {@link LeiaSDK#getDisplayManager} returns null, {@link #ownsInterlacing()} then says false,
 * and the stream takes the ordinary 2D path -- so this build is simply plain Lumelight on a
 * phone.
 *
 * Deliberately NOT here, to keep the build to what Moonlight3D itself does (user's decision,
 * 2026-12-01): 2D-to-3D conversion, the 3D tune bar, tilt correction, eye-line and distance
 * terms. All of those assume a tracked panel; this one tracks nothing. What is left is the
 * Moonlight3D feature set: stream, three-finger hold to toggle, half-width side by side.
 *
 * Nothing in here has run on the hardware yet -- see docs/lume-pad-1-notes.md section 7 for
 * what to check first. The two settings that decide whether 3D comes out right (column
 * alignment 0..3 and swap eyes) are live settings, so they can be found without a rebuild.
 */
public final class PanelDriver {

    private static final String TAG = "PanelDriver";

    /** Receives the surface the stream should be decoded into, once the panel has one. */
    public interface SurfaceListener {
        void onPanelSurfaceReady(Surface surface);
    }

    /** Declared to match the other drivers; nothing on this side converts anything. */
    public interface ConversionListener {
        void onConversionInputReady(Surface input, int width, int height);
    }

    /**
     * The panel reports its own geometry; its alignment offset is read and logged but not
     * applied, because what its units mean here has not been checked on the device. Whoever
     * has one can switch this on and compare it against the alignment setting.
     */
    private static final boolean USE_ALIGNMENT_OFFSET = false;

    // Both Game and StreamContainer ask for a driver, and the backlight is a device-wide
    // thing, so there is one of these per process.
    private static PanelDriver instance;

    // Everything below is also kept as state, not only logged: a tester's debug report
    // arrives long after these lines have been pushed out of the log buffer, and on this
    // panel the numbers are the whole point -- the view count and the alignment offset are
    // what the weave has to be built from.
    private static volatile String panelNote = "not looked at yet";

    private final Context appContext;
    private WeakReference<Activity> activityRef = new WeakReference<>(null);

    /** The device's display manager, or null when this is not a Leia panel. */
    private final LeiaDisplayManager manager;

    private LumePad1View view;

    // What the stream is and where it is: 3D wanted, frames side by side, app in front.
    private boolean threeD;
    private boolean sbsContent;
    private boolean resumed = true;
    private boolean focused = true;
    private boolean backlightOn;

    private int sourceWidth;
    private int sourceHeight;
    private float viewsAcross = 4f;
    private String app;

    private PanelDriver(Context context, LeiaDisplayManager manager) {
        this.appContext = context.getApplicationContext();
        this.manager = manager;
    }

    /**
     * A few lines for the debug report, in the same shape as the Lume Pad 2 driver's. The
     * panel line is the one worth having: whoever reads it can work out the weave from it.
     */
    public static String status() {
        PanelDriver driver = instance;
        StringBuilder out = new StringBuilder();
        out.append("  driver       : ").append(driver == null
                ? "not asked for yet"
                : (driver.manager == null
                        ? "no Leia panel here -- the 3D backlight cannot be switched on"
                        : "live")).append('\n');
        out.append("  panel        : ").append(panelNote).append('\n');
        if (driver != null) {
            out.append("  3d wanted    : ").append(driver.threeD).append('\n');
            out.append("  backlight    : ").append(driver.backlightOn ? "on" : "off").append('\n');
            out.append("  stream frame : ").append(driver.sourceWidth).append('x')
                    .append(driver.sourceHeight)
                    .append(driver.sbsContent ? " (two eyes side by side)" : " (one view)")
                    .append('\n');
            out.append("  views across : ").append(driver.viewsAcross).append('\n');
            out.append("  weave view   : ")
                    .append(driver.view == null ? "not created" : "created").append('\n');
        }
        return out.toString();
    }

    public static synchronized PanelDriver get(Context context) {
        if (instance == null) {
            LeiaDisplayManager manager = null;
            try {
                manager = LeiaSDK.getDisplayManager(context.getApplicationContext());
            } catch (Throwable t) {
                // No com.leia.android.lights on this device: not a Leia panel.
                Log.i(TAG, "No Leia display manager here: " + t);
                panelNote = "no Leia display manager -- com.leia.android.lights is not on"
                        + " this device, so it is not a first-generation Leia panel: " + t;
            }
            instance = new PanelDriver(context, manager);
            instance.describePanel();
        }
        if (context instanceof Activity) {
            instance.activityRef = new WeakReference<>((Activity) context);
        }
        return instance;
    }

    /**
     * Everything the panel will say about itself, into the log. This is the first thing to
     * read off a real device: the view count drives the weave period, and the rest decides
     * what stream resolution is worth sending (a 4x4 panel shows far fewer pixels per eye
     * than its 2560x1600 suggests).
     */
    private void describePanel() {
        if (manager == null) {
            return;
        }
        panelNote = "a Leia display manager is here, but it said nothing about the panel";
        try {
            Log.i(TAG, "Leia platform version: " + manager.getPlatformVersion());
            DisplayConfig config = manager.getDisplayConfig();
            if (config == null) {
                Log.w(TAG, "The panel returned no display config; assuming 4 views across");
                panelNote = "no display config from the panel; assuming 4 views across";
                return;
            }
            String described = "views " + config.getNumViews()
                    + ", panel " + config.getPanelResolution()
                    + ", per eye " + config.getViewResolution()
                    + ", dot pitch " + config.getDotPitchInMm()
                    + ", alignment " + config.getAlignmentOffset()
                    + ", disparity " + config.getSystemDisparity()
                    + ", size mm " + config.getDisplaySizeInMm();
            Log.i(TAG, "Panel: " + described);
            panelNote = described;
            Integer across = config.getNumViews() == null ? null : config.getNumViews().x;
            if (across != null && across >= 2) {
                viewsAcross = across;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the panel's display config", t);
            panelNote = "could not read the display config: " + t;
        }
    }

    /**
     * True on a Lume Pad 1, where this driver supplies the view and weaves in it. False when
     * the device has no Leia display manager, which sends the stream down the ordinary path.
     */
    public boolean ownsInterlacing() {
        return manager != null;
    }

    public View createStreamView(Context context, int width, int height,
                                 SurfaceListener listener) {
        try {
            sourceWidth = width;
            sourceHeight = height;
            LumePad1View created = new LumePad1View(context, width, height, listener);
            created.setPanelViews(viewsAcross, isTurned());
            view = created;
            applyWeave();
            return created;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to create the Lume Pad 1 stream view", t);
            return null;
        }
    }

    /**
     * Whether the window is a quarter turn against the panel's own axes, in which case the
     * views run along the window's y axis instead of its x.
     *
     * The panel reports its native resolution; the metrics report the current rotation. When
     * one is portrait and the other landscape, the window is turned. Both of this panel's
     * sides divide by four, so a turn can only shift which pair of columns is the left eye,
     * which the swap and alignment settings cover.
     */
    private boolean isTurned() {
        if (manager == null) {
            return false;
        }
        try {
            DisplayConfig config = manager.getDisplayConfig();
            if (config == null || config.getPanelResolution() == null) {
                return false;
            }
            int nativeW = config.getPanelResolution().x;
            int nativeH = config.getPanelResolution().y;
            DisplayMetrics m = new DisplayMetrics();
            WindowManager wm = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(m);
            boolean nativeLandscape = nativeW >= nativeH;
            boolean nowLandscape = m.widthPixels >= m.heightPixels;
            boolean turned = nativeLandscape != nowLandscape;
            if (turned) {
                Log.i(TAG, String.format(Locale.US,
                        "window turned against the panel (native %dx%d, now %dx%d):"
                                + " weaving along y", nativeW, nativeH, m.widthPixels, m.heightPixels));
            }
            if (USE_ALIGNMENT_OFFSET) {
                Log.i(TAG, "alignment offset would be applied: " + config.getAlignmentOffset());
            }
            return turned;
        } catch (Throwable t) {
            return false;
        }
    }

    /** No converter on this build: the host sends both eyes or there is no 3D. */
    public boolean startConversion(Context context, Surface out, int eyeWidth, int eyeHeight,
                                   float strength, ConversionListener listener) {
        return false;
    }

    public void stopConversion() {
    }

    /** Whether the frames hold two eyes side by side, which is the 3D question here. */
    public void setStereoContent(boolean sideBySide) {
        sbsContent = sideBySide;
        applyWeave();
    }

    public void setSourceSize(int width, int height) {
        sourceWidth = width;
        sourceHeight = height;
        if (view != null) {
            view.setSourceSize(width, height);
        }
    }

    /**
     * 3D Convergence. Nothing to do here: this panel's four views sit in fixed directions
     * and the weave is a column pattern this app draws itself, so there is no second view
     * for a driver to slide. Kept only so the shape matches the other drivers.
     */
    public void setConvergence(float ratio) {
    }

    /**
     * Swapping the eyes. Nothing to do here either: this driver never reads a pair out of
     * the frame, so there is nothing to read the other way round. The column weave this
     * app draws has its own swap setting. Kept only so the shape matches.
     */
    public void setEyeSwap(boolean swap) {
    }

    /** The PC app being streamed. Kept only so the shape matches the other drivers. */
    public void setApp(String key) {
        app = key;
    }

    public void set3DMode(boolean enabled) {
        threeD = enabled;
        applyWeave();
    }

    public void onResume() {
        resumed = true;
        applyWeave();
    }

    public void onPause() {
        resumed = false;
        applyWeave();
    }

    public void onWindowFocusChanged(boolean hasFocus) {
        focused = hasFocus;
        applyWeave();
    }

    /**
     * The stream is over. The backlight is the device's, not this app's: left in 3D it would
     * hand the next app a panel that splits its picture between the viewer's eyes.
     */
    public static synchronized void shutdown() {
        if (instance != null) {
            instance.threeD = false;
            instance.resumed = false;
            instance.view = null;
            instance.applyWeave();
        }
    }

    /** 3D is on only while it is wanted, the frames hold two eyes, and the app is in front. */
    private void applyWeave() {
        boolean want = threeD && sbsContent && resumed && focused;
        if (view != null) {
            view.setPanelViews(viewsAcross, isTurned());
            view.setWeave(want);
        }
        setBacklight(want);
        applyBrightness(want);
    }

    private void setBacklight(boolean on) {
        if (manager == null || on == backlightOn) {
            return;
        }
        try {
            manager.requestBacklightMode(on
                    ? LeiaDisplayManager.BacklightMode.MODE_3D
                    : LeiaDisplayManager.BacklightMode.MODE_2D);
            backlightOn = on;
            Log.i(TAG, "Backlight " + (on ? "3D" : "2D"));
        } catch (Throwable t) {
            Log.w(TAG, "Could not switch the backlight", t);
        }
    }

    /**
     * On the Lume Pad 2 the uniform backlight goes out in 3D and the picture needs the window
     * held at full brightness. Whether this panel behaves the same way is not known, so the
     * flavour sets FORCE_MAX_BRIGHTNESS false and this does nothing until someone with the
     * device says otherwise. It is a window attribute, so it reverts on its own.
     */
    private void applyBrightness(boolean on) {
        if (!com.limelight.BuildConfig.FORCE_MAX_BRIGHTNESS) {
            return;
        }
        Activity activity = activityRef.get();
        if (activity == null) {
            return;
        }
        try {
            WindowManager.LayoutParams params = activity.getWindow().getAttributes();
            params.screenBrightness = on
                    ? 1.0f
                    : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            activity.getWindow().setAttributes(params);
        } catch (Throwable t) {
            Log.w(TAG, "Could not pin the brightness", t);
        }
    }
}
