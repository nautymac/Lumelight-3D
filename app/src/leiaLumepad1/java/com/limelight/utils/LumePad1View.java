package com.limelight.utils;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * The view that shows the stream on a first-generation Lume Pad, and weaves it.
 *
 * The Lume Pad 1 is not the Lume Pad 2. Its diffractive backlight is not steered: the views
 * sit in fixed directions and nothing tracks the viewer, so the weave is a fixed pattern of
 * screen columns and the app can draw it itself. That is why there is no CNSDK here and no
 * face tracking -- the only thing the device is asked for is to turn its 3D backlight on
 * (see {@link PanelDriver}) and to say how many views it has.
 *
 * The pattern: with four views across, two columns go to the left eye and two to the right,
 * repeating every four. Confirmed against the one public app that drives this panel, the
 * Virtual Boy emulator (SupernaviX/vvb, src/video/renderers/leia.rs), whose whole weave is
 * {@code mod(floor(gl_FragCoord.x), 4.0)} with views 0,1 left and 2,3 right. No pitch, slant
 * or phase: unlike the lens film the glass flavour drives, there is nothing continuous to
 * calibrate here, and an integer pattern either lands on the panel's columns or it does not.
 *
 * Which two columns are the left eye is the one thing that cannot be worked out from here --
 * it depends on how the window sits on the panel and which way round the panel builds its
 * views. Those are the two existing settings, column alignment (0..3) and swap eyes, read
 * from {@link Stereo3DRenderer} where the stream code already puts them, so whoever has the
 * device can find the right pair without a rebuild.
 *
 * The frame arriving is half-width side by side: each eye holds the whole scene squeezed into
 * half the frame, so each eye's half is stretched back over the picture box. With 3D off the
 * frame is shown as it is, which is also what the Lume Pad 2 shows when its tiling is 1x1.
 *
 * Everything is measured in PANEL pixels, not view pixels: the weave is a property of the
 * panel, and a window that starts inset would otherwise shift the pattern by its own offset.
 */
public final class LumePad1View extends GLSurfaceView {

    private static final String TAG = "LumePad1View";

    /** Views across the panel. 4 on a Lume Pad 1; the device is asked, this is the fallback. */
    private static final float DEFAULT_PERIOD = 4.0f;

    private final Renderer renderer;

    // Frame size as handed over by the stream code (both eyes, full frame).
    private volatile int sourceW;
    private volatile int sourceH;

    // The panel in the current rotation, and where this view sits on it.
    private volatile int panelW;
    private volatile int panelH;
    private volatile int viewLeft;
    private volatile int viewTop;

    private volatile float period = DEFAULT_PERIOD;
    /** 1 on the window axis the panel's views run along; (0,1) when the window is turned. */
    private volatile float colDirX = 1f;
    private volatile float colDirY = 0f;
    private volatile boolean weave;

    public LumePad1View(Context context, int sourceWidth, int sourceHeight,
                        PanelDriver.SurfaceListener listener) {
        super(context);
        this.sourceW = sourceWidth;
        this.sourceH = sourceHeight;
        readPanelSize();
        follow();

        setEGLContextClientVersion(2);
        // Losing the context would mean a new SurfaceTexture, and the decoder is already
        // pointed at the old one: the stream would come back to a black view. Keeping the
        // context across a pause avoids that handover entirely.
        setPreserveEGLContextOnPause(true);
        renderer = new Renderer(listener);
        setRenderer(renderer);
        // The stream drives the frames, but the weave also has to be redrawn when 3D is
        // switched or the window moves, and a dropped request is a frozen picture. Drawing
        // continuously costs nothing worth saving next to decoding a 60 fps stream.
        setRenderMode(RENDERMODE_CONTINUOUSLY);
    }

    /** The frame the stream will actually deliver, both eyes included. */
    public void setSourceSize(int width, int height) {
        if (width > 0 && height > 0) {
            sourceW = width;
            sourceH = height;
        }
    }

    /** True while the two halves are to be woven; false shows the frame as it arrives. */
    public void setWeave(boolean on) {
        weave = on;
    }

    /**
     * The panel's own view count, straight from its DisplayConfig, and whether the window is
     * turned a quarter against the panel's native orientation.
     *
     * @param viewsAcross views across the panel (4 on this device)
     * @param turned      true when the window's y axis runs along the panel's views
     */
    public void setPanelViews(float viewsAcross, boolean turned) {
        if (viewsAcross >= 2f) {
            period = viewsAcross;
        }
        colDirX = turned ? 0f : 1f;
        colDirY = turned ? 1f : 0f;
    }

    private void readPanelSize() {
        try {
            WindowManager wm = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
            Display d = wm.getDefaultDisplay();
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            d.getRealMetrics(m);
            panelW = m.widthPixels;
            panelH = m.heightPixels;
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the panel size", t);
        }
    }

    /**
     * Keeps the view's place on the panel current: on every layout, and once the window has
     * settled, so a window that moves after the first frame is still followed.
     */
    private void follow() {
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> locate());
        getViewTreeObserver().addOnGlobalLayoutListener(this::locate);
        post(this::locate);
    }

    private void locate() {
        int[] at = new int[2];
        getLocationOnScreen(at);
        readPanelSize();
        if (at[0] != viewLeft || at[1] != viewTop) {
            Log.i(TAG, String.format(Locale.US, "view at %d,%d size %dx%d on panel %dx%d",
                    at[0], at[1], getWidth(), getHeight(), panelW, panelH));
        }
        viewLeft = at[0];
        viewTop = at[1];
    }

    private static final String VERTEX_SHADER =
            "attribute vec4 a_pos;\n" +
            "void main() {\n" +
            "  gl_Position = a_pos;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision highp float;\n" +
            "uniform samplerExternalOES u_tex;\n" +
            "uniform mat4 u_texMatrix;\n" +
            "uniform vec4 u_box;\n" +       // picture box on the panel: x, y, w, h (panel px)
            "uniform vec2 u_origin;\n" +    // this view's bottom-left on the panel (panel px)
            "uniform vec2 u_colDir;\n" +    // which window axis the panel's views run along
            "uniform float u_period;\n" +   // views across the panel
            "uniform float u_bias;\n" +     // column alignment, 0..period-1
            "uniform float u_weave;\n" +    // 1 = weave the two halves, 0 = frame as it is
            "uniform float u_swap;\n" +
            "void main() {\n" +
            "  vec2 p = gl_FragCoord.xy + u_origin;\n" +
            "  vec2 t = (p - u_box.xy) / u_box.zw;\n" +
            "  if (t.x < 0.0 || t.x > 1.0 || t.y < 0.0 || t.y > 1.0) {\n" +
            "    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n" +
            "    return;\n" +
            "  }\n" +
            "  vec2 s = t;\n" +
            "  if (u_weave > 0.5) {\n" +
            "    float col = mod(floor(dot(p, u_colDir)) + u_bias, u_period);\n" +
            "    float right = step(u_period * 0.5, col);\n" +
            "    if (u_swap > 0.5) { right = 1.0 - right; }\n" +
            // Each eye holds the scene squeezed into its half, so its half is stretched back
            // over the whole box -- the same reason the Lume Pad 2 needs FILL on split tiles.
            "    s.x = s.x * 0.5 + right * 0.5;\n" +
            "  }\n" +
            "  gl_FragColor = texture2D(u_tex, (u_texMatrix * vec4(s, 0.0, 1.0)).xy);\n" +
            "}\n";

    private static int buildProgram(String vs, String fs) {
        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        if (v == 0 || f == 0) {
            return 0;
        }
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Weave program link failed: " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Weave shader failed: " + GLES20.glGetShaderInfoLog(s));
            GLES20.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    private final class Renderer implements GLSurfaceView.Renderer,
            SurfaceTexture.OnFrameAvailableListener {

        private final PanelDriver.SurfaceListener listener;
        private final float[] texMatrix = new float[16];
        private final FloatBuffer quad;

        private int program;
        private int texName;
        private SurfaceTexture surfaceTexture;
        private volatile boolean frameWaiting;

        private int aPos;
        private int uTex;
        private int uTexMatrix;
        private int uBox;
        private int uOrigin;
        private int uColDir;
        private int uPeriod;
        private int uBias;
        private int uWeave;
        private int uSwap;

        private int surfaceW;
        private int surfaceH;

        Renderer(PanelDriver.SurfaceListener listener) {
            this.listener = listener;
            float[] corners = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
            quad = ByteBuffer.allocateDirect(corners.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            quad.put(corners).position(0);
        }

        @Override
        public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
            if (program == 0) {
                Log.e(TAG, "The weave shader would not build; the stream will stay flat");
            }
            aPos = GLES20.glGetAttribLocation(program, "a_pos");
            uTex = GLES20.glGetUniformLocation(program, "u_tex");
            uTexMatrix = GLES20.glGetUniformLocation(program, "u_texMatrix");
            uBox = GLES20.glGetUniformLocation(program, "u_box");
            uOrigin = GLES20.glGetUniformLocation(program, "u_origin");
            uColDir = GLES20.glGetUniformLocation(program, "u_colDir");
            uPeriod = GLES20.glGetUniformLocation(program, "u_period");
            uBias = GLES20.glGetUniformLocation(program, "u_bias");
            uWeave = GLES20.glGetUniformLocation(program, "u_weave");
            uSwap = GLES20.glGetUniformLocation(program, "u_swap");

            int[] names = new int[1];
            GLES20.glGenTextures(1, names, 0);
            texName = names[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texName);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            surfaceTexture = new SurfaceTexture(texName);
            surfaceTexture.setDefaultBufferSize(sourceW, sourceH);
            surfaceTexture.setOnFrameAvailableListener(this);
            // The decoder goes into this, and the stream code wants it on the main thread.
            final Surface surface = new Surface(surfaceTexture);
            post(() -> listener.onPanelSurfaceReady(surface));
        }

        @Override
        public void onSurfaceChanged(GL10 unused, int width, int height) {
            surfaceW = width;
            surfaceH = height;
            GLES20.glViewport(0, 0, width, height);
            post(LumePad1View.this::locate);
        }

        @Override
        public void onFrameAvailable(SurfaceTexture st) {
            frameWaiting = true;
        }

        @Override
        public void onDrawFrame(GL10 unused) {
            if (frameWaiting) {
                frameWaiting = false;
                try {
                    surfaceTexture.updateTexImage();
                } catch (Throwable t) {
                    // A frame arriving while the context is going is not worth a crash.
                    Log.w(TAG, "updateTexImage failed", t);
                }
            }
            surfaceTexture.getTransformMatrix(texMatrix);

            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (program == 0) {
                return;
            }
            GLES20.glUseProgram(program);

            // Panel pixels throughout: the weave belongs to the panel, and so does the box,
            // so the bars either side stay equal wherever the window sits.
            int pw = panelW > 0 ? panelW : surfaceW;
            int ph = panelH > 0 ? panelH : surfaceH;
            float aspect = sourceH > 0 ? (float) sourceW / sourceH : 1f;
            int boxW = pw;
            int boxH = ph;
            if (pw > ph * aspect) {
                boxH = ph;
                boxW = Math.round(ph * aspect);
            } else {
                boxW = pw;
                boxH = Math.round(pw / aspect);
            }
            float boxX = (pw - boxW) / 2f;
            float boxY = (ph - boxH) / 2f;
            float originX = panelW > 0 ? viewLeft : 0f;
            float originY = panelH > 0 ? ph - (viewTop + surfaceH) : 0f;

            GLES20.glUniform4f(uBox, boxX, boxY, boxW, boxH);
            GLES20.glUniform2f(uOrigin, originX, originY);
            GLES20.glUniform2f(uColDir, colDirX, colDirY);
            GLES20.glUniform1f(uPeriod, period);
            // The two knobs the stream code already carries for shader weaves: which of the
            // four columns the pattern starts on, and which half is the left eye.
            GLES20.glUniform1f(uBias, Stereo3DRenderer.interlaceViewOffset);
            GLES20.glUniform1f(uSwap, Stereo3DRenderer.interlaceSwapEyes);
            GLES20.glUniform1f(uWeave, weave ? 1f : 0f);
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texName);
            GLES20.glUniform1i(uTex, 0);

            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPos);
        }
    }
}
