package be.pa.launcher208;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.WindowManager;

import java.io.InputStream;
import java.util.Locale;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.opengles.GL10;

/**
 * La vue 3D à l'écran. Elle a sa propre surface, envoyée directement à l'écran par la puce graphique (le reste de
 * l'interface n'est pas redessiné), et son propre fil de dessin : l'écran reste réactif même pendant une grosse image.
 *
 * Fluidité : le mouvement de la voiture est calculé sur le fil de dessin lui-même, au rythme exact de l'écran (un petit
 * fil « cadence » ne fait que donner le tempo). Rien de ce que fait le reste de l'appli ne peut donc le faire hésiter.
 *
 * Qualité automatique : si la puce ne tient pas toutes les images de l'écran, on baisse d'un cran (fenêtres et pluie, puis ombres,
 * transparence, finesse et distance). Si ça ne suffit pas, on passe à une image sur deux, bien régulière : 30 images par seconde toutes
 * espacées pareil paraissent plus fluides que 45 irrégulières. Le cran est retenu pour la fois suivante. Si même le
 * minimum rame, l'appli revient à la carte normale.
 */
final class Drive3D extends GLSurfaceView implements GLSurfaceView.Renderer, Render3D.TextMaker {
    interface Listener {
        void onFirstFrame();            // fil de l'écran
        void onFailed(String why);      // fil de l'écran : revenir à la carte normale
    }

    /** D'où vient le mouvement : avance jusqu'au moment ms et remplit v (fil de dessin). Faux quand plus rien ne bouge. */
    interface Source { boolean advance(double ms, Render3D.View v); }

    /** Crans : qualité du dessin, et une image toutes les combien d'images de l'écran. */
    private static final int[] QUALITY = {0, 0, 1, 2, 3, 2, 3}, EVERY = {1, 1, 1, 1, 1, 2, 2};
    /** Effets de chaque cran (voir Render3D.effects) : on retire d'abord fenêtres et pluie, puis la transparence. */
    private static final int[] EFFECTS = {2, 1, 1, 0, 0, 0, 0};
    /** Finesse de l'image pour chaque qualité (1 = pixels de l'écran). */
    private static final float[] SCALE = {1f, 0.85f, 0.70f, 0.55f};
    static volatile String lastStats = "";

    private final Render3D r = new Render3D();
    private final Listener listener;
    private final Source source;
    private final Render3D.View v = new Render3D.View();
    private int fullW, fullH;
    private boolean first = true;
    private volatile boolean dead;
    private volatile int level;
    private volatile int every = 1;             // 1 : chaque image de l'écran, 2 : une sur deux
    private final double periodMs;              // durée d'une image de l'écran
    // cadence : un fil qui ne fait que suivre le rythme de l'écran
    private static Handler beatShared;          // un seul fil pour toute la vie de l'appli (il dort sans vue 3D)
    private final Handler beatH;
    private final Object beatLock = new Object();
    private boolean running, kick;              // gardés par beatLock
    private boolean posted;                     // fil « cadence » seulement
    private int skip;
    private volatile long vsyncNs;
    // mesure de la fluidité
    private long lastNs, windowNs, startMs;
    private int frames, slow, total, totalSlow, badWindows;
    private volatile float fps;

    Drive3D(Context c, Listener l, Source s) {
        super(c);
        listener = l;
        source = s;
        float hz = 60;
        try { hz = ((WindowManager) c.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRefreshRate(); } catch (Throwable ignored) { }
        periodMs = 1000.0 / (hz >= 24 && hz <= 240 ? hz : 60);
        level = P.level3d();
        apply();
        r.text = this;
        r.showPlaces = P.places();
        r.before = new Runnable() { @Override public void run() { App.I.lanes(); App.I.marks(); App.I.places(); } };
        beatH = beat();
        setEGLContextClientVersion(2);
        setEGLConfigChooser(new Chooser());
        setPreserveEGLContextOnPause(true);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
        r.start(Data3D.file(c));
    }

    /** Anticrénelage 4x si la puce le propose, sinon la meilleure configuration sans. */
    private static final class Chooser implements EGLConfigChooser {
        @Override public EGLConfig chooseConfig(EGL10 egl, EGLDisplay d) {
            for (int k = 0; k < 4; k++) {
                int[] at = {EGL10.EGL_RENDERABLE_TYPE, 4, EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                        EGL10.EGL_DEPTH_SIZE, k < 3 ? 24 : 16, EGL10.EGL_STENCIL_SIZE, k < 2 ? 8 : 0,
                        EGL10.EGL_SAMPLE_BUFFERS, k % 2 == 0 && k < 2 ? 1 : 0, EGL10.EGL_SAMPLES, k == 0 ? 4 : 0, EGL10.EGL_NONE};
                EGLConfig[] cf = new EGLConfig[1];
                int[] n = new int[1];
                if (egl.eglChooseConfig(d, at, cf, 1, n) && n[0] > 0) return cf[0];
            }
            throw new IllegalArgumentException("puce graphique sans OpenGL ES 2");
        }
    }

    Render3D render() { return r; }

    private static synchronized Handler beat() {
        if (beatShared == null) {
            HandlerThread t = new HandlerThread("cadence", Process.THREAD_PRIORITY_DISPLAY);
            t.start();
            beatShared = new Handler(t.getLooper());
        }
        return beatShared;
    }

    private void apply() {
        r.quality = QUALITY[level];
        r.effects = EFFECTS[level];
        World3D.roofs = EFFECTS[level] > 0;
        // écran à plus de 75 images par seconde : une sur deux suffit largement ; réglage « 30 images » respecté
        every = Math.max(EVERY[level], (P.fluidMax() ? 1 : 2)) * (periodMs < 12 ? 2 : 1);
    }

    /** Quelque chose peut bouger (nouvelle position, nouvel itinéraire) : l'animation reprend si elle dormait. */
    void wake() {
        synchronized (beatLock) {
            kick = true;
            if (running || dead) return;
            running = true;
        }
        beatH.post(start);
    }

    private final Runnable start = new Runnable() {
        @Override public void run() {
            if (posted) return;
            posted = true;
            Choreographer.getInstance().postFrameCallback(tick);
        }
    };

    private final Choreographer.FrameCallback tick = new Choreographer.FrameCallback() {
        @Override public void doFrame(long ns) {
            posted = false;
            synchronized (beatLock) { if (!running || dead) return; }
            if (++skip >= every) {
                skip = 0;
                vsyncNs = ns;
                requestRender();
            }
            posted = true;
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /** Tout est immobile : plus aucune image, jusqu'au prochain wake(). */
    private void rest() {
        synchronized (beatLock) {
            if (kick) kick = false;
            else running = false;
        }
    }

    void close() {
        dead = true;
        lastStats = stats();
        r.stop();
    }

    String stats() {
        return String.format(Locale.ROOT, "3D : %.0f images/s%s, %d lentes sur %d, qualité %d, cases %d, triangles %d%s",
                fps, every > 1 ? " (une sur " + every + ")" : "", totalSlow, total, level, r.loadedTiles, r.tris, r.error.isEmpty() ? "" : ", erreur " + r.error);
    }

    boolean ready() { return !first; }

    // ---------- Fil de dessin ----------

    @Override public void onSurfaceCreated(GL10 g, EGLConfig c) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            r.init();
            r.carTexture(carTexture());
            startMs = SystemClock.uptimeMillis();
        } catch (Throwable t) { fail(t); }
    }

    @Override public void onSurfaceChanged(GL10 g, int w, int h) {
        r.size(w, h);
        lastNs = 0;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        fullW = w;
        fullH = h;
        scale();
    }

    private void scale() {
        float s = SCALE[QUALITY[level]];
        if (fullW > 0 && s < 1) getHolder().setFixedSize(Math.round(fullW * s), Math.round(fullH * s));
    }

    @Override public void onDrawFrame(GL10 g) {
        if (dead) return;
        try {
            long ns = vsyncNs;
            boolean busy = source.advance((ns == 0 ? System.nanoTime() : ns) / 1e6, v);
            if (r.view == null && v.timeMs > 0) r.view = v;
            if (busy || !r.calm()) { synchronized (beatLock) { kick = false; } }
            else rest();
            if (!r.frame()) { GLES20.glClearColor(0.9f, 0.92f, 0.95f, 1); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT); return; }
            if (!r.error.isEmpty()) { fail(new IllegalStateException(r.error)); return; }
        } catch (Throwable t) { fail(t); return; }
        if (first && (r.loadedTiles >= 2 || SystemClock.uptimeMillis() - startMs > 1500)) {
            first = false;
            post(new Runnable() { @Override public void run() { if (!dead) listener.onFirstFrame(); } });
        }
        measure();
    }

    private void fail(final Throwable t) {
        if (dead) return;
        dead = true;
        CrashLog.soft("vue 3D", t);
        final String why = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        post(new Runnable() { @Override public void run() { listener.onFailed(why); } });
    }

    /** Fenêtres de 2 s : trop d'images en retard deux fois de suite, on baisse d'un cran. */
    private void measure() {
        long now = System.nanoTime();
        long d = now - lastNs;
        lastNs = now;
        if (d > 400_000_000L) { frames = slow = 0; windowNs = now; return; } // on vient de repartir
        frames++;
        total++;
        // en retard d'au moins une image de l'écran : l'œil le voit
        if (d > (every + 0.5) * periodMs * 1e6) { slow++; totalSlow++; }
        if (now - windowNs < 2_000_000_000L) return;
        fps = frames * 1e9f / (now - windowNs);
        boolean bad = frames > 10 && slow > frames * 0.15f;
        frames = slow = 0;
        windowNs = now;
        if (SystemClock.uptimeMillis() - startMs < 3500 || auto == 0) return; // le démarrage n'est pas représentatif
        badWindows = bad ? badWindows + 1 : 0;
        if (badWindows < 2) return;
        badWindows = 0;
        if (level < QUALITY.length - 1) {
            level++;
            apply();
            P.put(P.LEVEL_3D, level);
            post(new Runnable() { @Override public void run() { if (!dead) scale(); } });
        } else if (fps < 18) {
            fail(new IllegalStateException(String.format(Locale.FRANCE, "trop lente ici (%.0f images par seconde)", fps)));
        }
    }

    /** 0 : qualité fixe (tests sur l'émulateur, qui n'a pas de puce graphique). */
    static volatile int auto = 1;

    // ---------- Images ----------

    private static int texture(Bitmap b, boolean mip) {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, mip ? GLES20.GL_LINEAR_MIPMAP_LINEAR : GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
        if (mip) GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
        b.recycle();
        return t[0];
    }

    private int carTexture() {
        InputStream in = null;
        try {
            in = getContext().getAssets().open("vue3d/voiture.webp");
            Bitmap b = BitmapFactory.decodeStream(in);
            return b == null ? 0 : texture(b, true);
        } catch (Exception e) {
            CrashLog.soft("vue 3D (voiture)", e);
            return 0;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
        }
    }

    private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG), bp = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Petit panneau : le nom de la rue sur une pastille (rouge avec un point pour l'arrivée). */
    @Override public int make(String s, int style, int[] size) {
        if (style >> 4 > 0) return place(s, style >> 4, (style & 15) == Render3D.T_NIGHT, size);
        float k = SCALE[QUALITY[level]], px = U.f(style == T_DEST ? 16 : 15) * k;
        if (s.length() > 30) s = s.substring(0, 29).trim() + "…";
        tp.setTextSize(px);
        tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tp.setColor(style == Render3D.T_DEST ? 0xFFFFFFFF : style == Render3D.T_NIGHT ? 0xFFE8EBF0 : 0xFF1B2027);
        bp.setColor(style == Render3D.T_DEST ? 0xFFE5484D : style == Render3D.T_NIGHT ? 0xE6262B34 : 0xF0FFFFFF);
        Paint.FontMetrics m = tp.getFontMetrics();
        int w = (int) Math.ceil(tp.measureText(s) + px * 1.5f) + 2, h = (int) Math.ceil(m.descent - m.ascent + px * 0.5f) + 2;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawRoundRect(new RectF(1, 1, w - 1, h - 1), h / 2f, h / 2f, bp);
        c.drawText(s, px * 0.75f + 1, h / 2f - (m.ascent + m.descent) / 2, tp);
        size[0] = w;
        size[1] = h;
        return texture(b, false);
    }

    private static final int[] PLACE_COLOR = {0, 0xFF1E8E5A, 0xFF0E9FB8, 0xFFE0474B, 0xFF1F6FE0, 0, 0xFF8A5A2B, 0, 0, 0xFF8A5A2B};

    /** Un lieu : pastille de couleur avec P, H, une pompe, un éclair ou une tour, puis le nom. */
    private int place(String s, int kind, boolean night, int[] size) {
        float px = U.f(14) * SCALE[QUALITY[level]];
        if (s.length() > 26) s = s.substring(0, 25).trim() + "…";
        tp.setTextSize(px);
        tp.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tp.setColor(night ? 0xFFE8EBF0 : 0xFF1B2027);
        Paint.FontMetrics m = tp.getFontMetrics();
        int h = (int) Math.ceil(m.descent - m.ascent + px * 0.6f) + 2, w = s.isEmpty() ? h : (int) Math.ceil(h + tp.measureText(s) + px * 0.9f);
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        float r = h * 0.28f, q = h * 0.11f, o = h - 2 * q;
        bp.setColor(night ? 0xE6262B34 : 0xF0FFFFFF);
        c.drawRoundRect(new RectF(0.5f, 0.5f, w - 0.5f, h - 0.5f), r, r, bp);
        bp.setColor(PLACE_COLOR[kind]);
        c.drawRoundRect(new RectF(q, q, h - q, h - q), r * 0.75f, r * 0.75f, bp);
        if (!s.isEmpty()) c.drawText(s, h + px * 0.15f, h / 2f - (m.ascent + m.descent) / 2, tp);
        bp.setColor(0xFFFFFFFF);
        if (kind == Places.PARKING || kind == Places.HOSPITAL) {
            tp.setColor(0xFFFFFFFF);
            tp.setTextSize(px * 1.15f);
            tp.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            String l = kind == Places.PARKING ? "P" : "H";
            m = tp.getFontMetrics();
            c.drawText(l, h / 2f - tp.measureText(l) / 2, h / 2f - (m.ascent + m.descent) / 2, tp);
        } else {
            android.graphics.Path p = new android.graphics.Path();
            float[] d = kind == Places.CHARGE ? BOLT : kind == Places.FUEL ? PUMP : SPIRE;
            for (int i = 0; i < d.length; i += 2) {
                float x = q + d[i] * o, y = q + d[i + 1] * o;
                if (i == 0) p.moveTo(x, y); else p.lineTo(x, y);
            }
            p.close();
            c.drawPath(p, bp);
            if (kind == Places.FUEL) {
                bp.setColor(PLACE_COLOR[kind]);
                c.drawRect(q + 0.33f * o, q + 0.27f * o, q + 0.53f * o, q + 0.44f * o, bp);
            }
        }
        size[0] = w;
        size[1] = h;
        return texture(b, false);
    }

    private static final float[] BOLT = {0.58f, 0.14f, 0.26f, 0.56f, 0.46f, 0.56f, 0.40f, 0.87f, 0.74f, 0.43f, 0.53f, 0.43f};
    private static final float[] PUMP = {0.26f, 0.20f, 0.60f, 0.20f, 0.60f, 0.48f, 0.72f, 0.48f, 0.72f, 0.36f, 0.64f, 0.27f, 0.69f, 0.22f, 0.80f, 0.34f, 0.80f, 0.70f, 0.66f, 0.70f, 0.66f, 0.56f, 0.60f, 0.56f, 0.60f, 0.82f, 0.26f, 0.82f};
    private static final float[] SPIRE = {0.50f, 0.12f, 0.66f, 0.42f, 0.66f, 0.84f, 0.34f, 0.84f, 0.34f, 0.42f};

    private static final int T_DEST = Render3D.T_DEST;
}
