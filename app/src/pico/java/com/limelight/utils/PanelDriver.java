package com.limelight.utils;

import android.app.Activity;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.widget.Toast;

import com.limelight.Game;
import com.limelight.R;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.ui.StreamContainer;
import com.limelight.ui.StreamOverlay;
import com.nautymac.picostereo.PicoButton;
import com.nautymac.picostereo.PicoIcons;
import com.nautymac.picostereo.PicoRow;
import com.nautymac.picostereo.PicoScreen;
import com.nautymac.picostereo.PicoStereo;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * PICO headset build of the panel driver.
 *
 * A headset has no panel to weave for: each eye has its own display. What this driver does
 * instead is hand the decoder a surface of the headset's stereo screen window (the :picostereo
 * module), which shows the left half of each frame to the left eye and the right half to the
 * right. The split of work:
 *
 *   this class   : open the screen for a stream, pass its surface to the decoder, relay 3D
 *                  on/off and the input that lands on the screen window (keys, gamepad, and
 *                  pinches on the picture, which become a direct mouse on the PC)
 *                  the bar under the picture (back, 3D, keyboard, right click, menu), and
 *                  the stream's menus and messages, which would otherwise come up in the
 *                  activity's window, behind the picture (StreamOverlay)
 *   :picostereo  : the window, the per-eye panel, and the headset's own 2D-to-3D converter
 *
 * Two settings are read here rather than passed in, because the shared code describes them in
 * panel terms:
 *
 *   3D Output (stereo_output_mode) : 0 flat, 1 side by side, 2 top and bottom -- how the two
 *                                    eyes sit in the frames the host sends
 *   3D Source (render_mode)        : 0 as sent, anything else = the headset converts a flat
 *                                    stream into a pair
 *
 * The decoder is given its surface once, before the connection starts, and keeps it for the
 * whole stream. So the converter is chosen when the stream starts; the eye layout, which is
 * only a property of how the surface is shown, can change at any time.
 */
public final class PanelDriver {

    private static final String TAG = "PanelDriver";

    /** Receives the surface the stream should be decoded into, once the screen has one. */
    public interface SurfaceListener {
        void onPanelSurfaceReady(Surface surface);
    }

    /** Declared to match the other drivers; the conversion here takes the decoder's frames. */
    public interface ConversionListener {
        void onConversionInputReady(Surface input, int width, int height);
    }

    // Game and StreamContainer both ask for a driver, and there is one screen window.
    private static PanelDriver instance;

    // Kept as state for the debug report, which is sent long after the log has moved on.
    private static volatile String screenNote = "not opened yet";

    private final Context appContext;
    private WeakReference<Activity> activityRef = new WeakReference<>(null);
    private WeakReference<View> streamViewRef = new WeakReference<>(null);

    private PicoScreen screen;
    private boolean surfaceDelivered;
    private boolean converting;
    private int layout = PicoScreen.LAYOUT_MONO;
    private int frameWidth;
    private int frameHeight;

    // The next pinch on the picture is a right click.
    private boolean rightClickNext;

    // 3D on/off. Game switches it off on its way through onPause; see onPause below.
    private boolean threeD = true;
    private boolean threeDBeforeLastOff = true;
    private long lastOffAt;

    private PanelDriver(Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** A few lines for the debug report, in the same shape as the other drivers'. */
    public static String status() {
        PanelDriver driver = instance;
        StringBuilder out = new StringBuilder();
        out.append("  driver       : PICO stereo screen\n");
        out.append("  screen       : ").append(screenNote).append('\n');
        if (driver != null) {
            out.append("  stream frame : ").append(driver.frameWidth).append('x')
                    .append(driver.frameHeight).append('\n');
            out.append("  eye layout   : ").append(layoutName(driver.layout)).append('\n');
            out.append("  2D to 3D     : ").append(driver.converting ? "asked for" : "off")
                    .append('\n');
            out.append("  3d wanted    : ").append(driver.threeD).append('\n');
        }
        return out.toString();
    }

    private static String layoutName(int layout) {
        switch (layout) {
            case PicoScreen.LAYOUT_SBS:
                return "side by side";
            case PicoScreen.LAYOUT_TB:
                return "top and bottom";
            default:
                return "flat";
        }
    }

    public static synchronized PanelDriver get(Context context) {
        if (instance == null) {
            instance = new PanelDriver(context);
        }
        if (context instanceof Activity) {
            instance.activityRef = new WeakReference<>((Activity) context);
        }
        return instance;
    }

    /** Always: on a headset the picture is on the stereo screen for every stream. */
    public boolean ownsInterlacing() {
        return true;
    }

    public View createStreamView(Context context, int width, int height,
                                 final SurfaceListener listener) {
        try {
            PreferenceConfiguration prefs = PreferenceConfiguration.readPreferences(context);
            frameWidth = width;
            frameHeight = height;
            converting = prefs.renderMode != 0;
            if (converting) {
                // The converter is handed flat frames; what the screen shows is its output.
                layout = PicoScreen.LAYOUT_MONO;
            } else if (prefs.stereoOutputMode == 1) {
                layout = PicoScreen.LAYOUT_SBS;
            } else if (prefs.stereoOutputMode == 2) {
                layout = PicoScreen.LAYOUT_TB;
            } else {
                layout = PicoScreen.LAYOUT_MONO;
            }
            surfaceDelivered = false;
            threeD = true;

            PicoScreen.Config config = new PicoScreen.Config(
                    width, height, eyeAspect(width, height, layout), layout,
                    converting, false, prefs.fps > 0 ? prefs.fps : 60f);
            screen = PicoStereo.open(context, config, new ScreenListener(listener));
            screenNote = "opened for " + width + "x" + height + ", " + layoutName(layout)
                    + (converting ? ", 2D to 3D asked for" : "");
            Log.i(TAG, "Stereo screen " + screenNote);
            rightClickNext = false;
            StreamOverlay.setHost(new Overlay(screen));
            screen.showStatus(context.getString(R.string.conn_establishing_msg));
            updateBar();

            PicoStreamView view = new PicoStreamView(context);
            streamViewRef = new WeakReference<View>(view);
            return view;
        } catch (Throwable t) {
            Log.w(TAG, "Could not open the stereo screen", t);
            screenNote = "could not be opened: " + t;
            return null;
        }
    }

    /**
     * The shape one eye should see. A frame that is far wider than a screen holds two
     * full-width eyes side by side, and one that is taller than wide holds two stacked; a
     * half-width pair has the shape of the frame itself.
     */
    private static float eyeAspect(int width, int height, int layout) {
        float frame = height > 0 ? (float) width / height : 16f / 9f;
        if (layout == PicoScreen.LAYOUT_SBS && frame > 2.6f) {
            return frame / 2f;
        }
        if (layout == PicoScreen.LAYOUT_TB && frame < 1.05f) {
            return frame * 2f;
        }
        return frame;
    }

    private final class ScreenListener implements PicoScreen.Listener {
        private final SurfaceListener target;

        ScreenListener(SurfaceListener target) {
            this.target = target;
        }

        @Override
        public void onSurfaceReady(Surface surface, int width, int height) {
            if (surfaceDelivered) {
                // The decoder keeps the surface it was started with; a second one has no taker.
                Log.w(TAG, "A second surface arrived mid-stream and was ignored");
                return;
            }
            surfaceDelivered = true;
            target.onPanelSurfaceReady(surface);
        }

        @Override
        public void onSurfaceLost() {
            // Only happens on the way out: closing the screen ends the stream (below).
        }

        @Override
        public void onScreenClosed() {
            screenNote = "closed by the viewer";
            screen = null;
            StreamOverlay.setHost(null);
            Activity activity = activityRef.get();
            if (activity != null && !activity.isFinishing()) {
                Toast.makeText(activity, R.string.pico_screen_closed, Toast.LENGTH_LONG).show();
                activity.finish();
            }
        }

        @Override
        public boolean onConverterFailed(String reason) {
            screenNote = "2D to 3D failed: " + reason;
            Log.w(TAG, "The headset's converter is not available: " + reason);
            Activity activity = activityRef.get();
            if (activity != null && surfaceDelivered) {
                Toast.makeText(activity, R.string.pico_converter_needs_restart,
                        Toast.LENGTH_LONG).show();
            }
            // Before the first surface the screen simply carries on flat. After it, the
            // decoder cannot be moved, so the stream is left as it is.
            return false;
        }

        @Override
        public boolean onTouch(int action, float x, float y) {
            // A pinch on the picture is a direct mouse on the PC: click where one looks.
            Activity activity = activityRef.get();
            boolean handled = activity instanceof Game
                    && ((Game) activity).handleScreenPointer(action, x, y, rightClickNext);
            if (rightClickNext && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                rightClickNext = false;
                updateBar();
            }
            return handled;
        }

        @Override
        public boolean onKeyEvent(KeyEvent event) {
            Activity activity = activityRef.get();
            if (!(activity instanceof StreamContainer.InputCallbacks)) {
                return false;
            }
            StreamContainer.InputCallbacks input = (StreamContainer.InputCallbacks) activity;
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                return input.handleKeyDown(event);
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                return input.handleKeyUp(event);
            }
            return false;
        }

        @Override
        public boolean onMotionEvent(MotionEvent event) {
            Activity activity = activityRef.get();
            View view = streamViewRef.get();
            if (activity instanceof View.OnGenericMotionListener && view != null) {
                return ((View.OnGenericMotionListener) activity).onGenericMotion(view, event);
            }
            return false;
        }

        @Override
        public boolean onText(CharSequence text) {
            Activity activity = activityRef.get();
            return activity instanceof StreamContainer.InputCallbacks
                    && ((StreamContainer.InputCallbacks) activity).handleCommitText(text);
        }

        @Override
        public boolean onDeleteText(int before) {
            Activity activity = activityRef.get();
            return activity instanceof StreamContainer.InputCallbacks
                    && ((StreamContainer.InputCallbacks) activity).handleDeleteSurroundingText(before, 0);
        }
    }

    private String text(int id) {
        return appContext.getString(id);
    }

    /**
     * The bar is folded into one button, because a pinch on the picture belongs to the PC. The
     * way back is inside it rather than always in sight: it ends the stream, and it would sit
     * right under the PC's own taskbar.
     */
    private void updateBar() {
        PicoScreen current = screen;
        if (current == null) {
            return;
        }
        List<PicoButton> back = Collections.singletonList(
                new PicoButton(PicoIcons.BACK, text(R.string.pico_back), true, this::goBack));
        List<PicoButton> rest = Arrays.asList(
                new PicoButton(PicoIcons.STEREO, text(R.string.pico_3d), true, this::showLayouts),
                new PicoButton(PicoIcons.KEYBOARD, text(R.string.pico_keyboard), true,
                        current::toggleKeyboard),
                new PicoButton(PicoIcons.RIGHT_CLICK, text(R.string.pico_right_click), true, () -> {
                    rightClickNext = !rightClickNext;
                    updateBar();
                    if (rightClickNext) {
                        current.showMessage(text(R.string.pico_right_click_hint));
                    }
                }, rightClickNext),
                new PicoButton(PicoIcons.MENU, text(R.string.pico_menu), true, this::showMenu));
        current.setBar(PicoScreen.BAR_HANDLE, back, rest);
    }

    private Game game() {
        Activity activity = activityRef.get();
        return activity instanceof Game ? (Game) activity : null;
    }

    /** Closes what is open beside the picture; with nothing open, goes back to the PC's apps. */
    private void goBack() {
        if (screen != null && screen.isPanelOpen()) {
            screen.closePanel();
        } else if (game() != null) {
            game().disconnect();
        }
    }

    private void showMenu() {
        if (game() != null) {
            game().showGameMenu(null);
        }
    }

    private void showLayouts() {
        PicoScreen current = screen;
        if (current == null) {
            return;
        }
        List<PicoRow> rows = new ArrayList<>();
        if (converting) {
            rows.add(PicoRow.text(text(R.string.pico_3d_converting)));
            rows.add(PicoRow.toggle(text(R.string.pico_3d_show), threeD, () -> {
                threeD = !threeD;
                apply3D();
                showLayouts();
            }));
        } else {
            rows.add(PicoRow.text(text(R.string.pico_3d_explained)));
            int[][] choices = {
                    {PicoScreen.LAYOUT_MONO, R.string.stereo_output_sbs},
                    {PicoScreen.LAYOUT_SBS, R.string.stereo_output_interlaced_2v},
                    {PicoScreen.LAYOUT_TB, R.string.stereo_output_interlaced_4v}};
            int shown = threeD ? layout : PicoScreen.LAYOUT_MONO;
            for (int[] choice : choices) {
                rows.add(PicoRow.option(text(choice[1]), choice[0] == shown, () -> {
                    layout = choice[0];
                    threeD = true;
                    current.setLayout(layout);
                    apply3D();
                    showLayouts();
                }));
            }
        }
        current.showPanel(text(R.string.pico_3d), rows, null);
    }

    /** The stream's menus and messages, on the screen instead of behind it. */
    private final class Overlay implements StreamOverlay.Host {
        private final PicoScreen on;

        Overlay(PicoScreen on) {
            this.on = on;
        }

        @Override
        public void showMenu(String title, List<String> labels, StreamOverlay.OnPick onPick,
                             Runnable back) {
            List<PicoRow> rows = new ArrayList<>();
            for (int i = 0; i < labels.size(); i++) {
                final int which = i;
                rows.add(PicoRow.action(labels.get(i), "", () -> {
                    on.closePanel();
                    onPick.onPick(which);
                }));
            }
            on.showPanel(title, rows, back);
        }

        @Override
        public void hideMenu() {
            on.closePanel();
        }

        @Override
        public boolean isMenuOpen() {
            return on.isPanelOpen();
        }

        @Override
        public void ask(String title, String message, String yes, Runnable onYes) {
            on.showPanel(title, Arrays.asList(
                    PicoRow.text(message),
                    PicoRow.action(yes, "", () -> {
                        on.closePanel();
                        onYes.run();
                    }),
                    PicoRow.action(text(R.string.no), "", on::closePanel)), null);
        }

        @Override
        public void showNotice(String title, String message, Runnable onOk) {
            on.showPanel(title, Arrays.asList(
                    PicoRow.text(message),
                    PicoRow.action(text(android.R.string.ok), "", () -> {
                        on.closePanel();
                        if (onOk != null) {
                            onOk.run();
                        }
                    })), null);
        }

        @Override
        public void showMessage(CharSequence message) {
            on.showMessage(message.toString());
        }

        @Override
        public void setStatus(String status) {
            on.showStatus(status);
        }

        @Override
        public void setPerformance(String figures) {
            on.showInfo(figures);
        }

        @Override
        public void toggleKeyboard() {
            on.toggleKeyboard();
        }
    }

    /** The headset's converter takes the decoder's frames directly; nothing is drawn for it. */
    public boolean startConversion(Context context, Surface out, int eyeWidth, int eyeHeight,
                                   float strength, ConversionListener listener) {
        return false;
    }

    /** Called when the app is paused. The converter belongs to the screen and stays with it. */
    public void stopConversion() {
    }

    /** The layout comes from the settings (createStreamView); nothing more to learn here. */
    public void setStereoContent(boolean sideBySide) {
    }

    public void setSourceSize(int width, int height) {
        frameWidth = width;
        frameHeight = height;
    }

    /** No second view to slide: the two eyes are shown exactly as the frames hold them. */
    public void setConvergence(float ratio) {
    }

    /** Not offered yet: the screen shows the left half to the left eye. */
    public void setEyeSwap(boolean swap) {
    }

    /** The PC app being streamed. Kept only so the shape matches the other drivers. */
    public void setApp(String key) {
    }

    public void set3DMode(boolean enabled) {
        if (!enabled) {
            threeDBeforeLastOff = threeD;
            lastOffAt = SystemClock.uptimeMillis();
        }
        threeD = enabled;
        apply3D();
    }

    public void onResume() {
    }

    /**
     * Game switches 3D off just before it calls this, which is right for a panel that would
     * otherwise split the next app's picture between the eyes. Here the app's window is paused
     * whenever the viewer does something else with it while the screen window carries on, and
     * the screen is its own window, so that switch-off is undone.
     */
    public void onPause() {
        if (!threeD && SystemClock.uptimeMillis() - lastOffAt < 100) {
            threeD = threeDBeforeLastOff;
            apply3D();
        }
    }

    public void onWindowFocusChanged(boolean hasFocus) {
    }

    private void apply3D() {
        PicoScreen current = screen;
        if (current != null) {
            current.setStereoEnabled(threeD);
        }
    }

    /** The stream is over: the screen window goes with it. */
    public static synchronized void shutdown() {
        StreamOverlay.setHost(null);
        PanelDriver driver = instance;
        if (driver != null && driver.screen != null) {
            PicoScreen closing = driver.screen;
            driver.screen = null;
            screenNote = "closed with the stream";
            closing.close();
        }
    }
}
