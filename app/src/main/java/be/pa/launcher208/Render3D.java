package be.pa.launcher208;

import android.opengl.GLES20;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Dessin de la vue 3D par la puce graphique (OpenGL ES 2.0 : toutes les puces d'autoradio le connaissent).
 *
 * Pour rester fluide :
 * - les cases sont lues et préparées sur un autre fil, puis confiées à la puce au plus un tampon par image ;
 * - seules les cases devant la caméra sont dessinées, et au loin seulement leurs gros bâtiments ;
 * - pendant une image, rien n'est créé en mémoire Java (pas de pause du ramasse-miettes) ;
 * - le niveau de qualité baisse tout seul si la puce ne suit pas (voir Drive3D).
 *
 * La voiture est le centre du monde (0, 0) : pas de tremblement dû aux grands nombres. x = est, y = nord, z = haut.
 * Toutes les méthodes s'appellent sur le fil de dessin, sauf celles qui disent le contraire.
 */
final class Render3D {
    /** Ce qu'il faut montrer à cet instant (rempli et lu par le fil de dessin). */
    static final class View {
        double lat, lon, head, mps, timeMs;
        double routeAlong = -1; // distance de la voiture depuis le départ de l'itinéraire
        double turnM = -1;      // distance jusqu'à la prochaine manœuvre
        boolean night;
        String street = "";    // rue où l'on roule : son nom est déjà affiché ailleurs
        double sunAz = Double.NaN, sunEl = Double.NaN; // soleil : direction et hauteur (°), NaN si l'heure est inconnue
        float rain, snow, fog, cloud; // météo, de 0 à 1
        boolean brake;         // la voiture freine
        int blink;             // virage prévu tout proche : -1 à gauche, 1 à droite, 0 non (effet visuel)
        double turnAt = -1;    // distance du prochain virage depuis le départ de l'itinéraire (m), pour la flèche au sol
        double left = -1;      // distance jusqu'à l'arrivée (m)
        boolean deep;          // nuit profonde : l'essentiel seulement
        int month = -1;        // mois (0 à 11), -1 si inconnu : couleur des arbres
        double moonAz = Double.NaN, moonEl, moonLit; // lune : direction, hauteur (°), part éclairée
    }

    /** Itinéraire à dessiner. */
    static final class RouteLine { double[] lat, lon, cum; byte[] kind; }

    volatile View view;
    private volatile RouteLine route;
    private volatile boolean routeNew;
    private volatile World3D world;
    private final Object worldLock = new Object();
    volatile String error = "";

    /** Itinéraire (ou aucun si null). Peut être appelé de n'importe quel fil. */
    void setRoute(double[] lat, double[] lon, double[] cum) { setRoute(lat, lon, cum, null); }

    /** @param kind couleur de chaque point : 0 ville, 1 route, 2 autoroute (null : une seule couleur) */
    void setRoute(double[] lat, double[] lon, double[] cum, byte[] kind) {
        RouteLine r = null;
        if (lat != null && lat.length > 1) { r = new RouteLine(); r.lat = lat; r.lon = lon; r.cum = cum; r.kind = kind != null && kind.length == lat.length ? kind : null; }
        route = r;
        near = null;
        routeNew = true;
    }

    /** Fabrique l'image d'un texte (fil de dessin) : numéro de texture, et sa taille en pixels d'écran dans size. */
    /** style : T_DAY, T_NIGHT ou T_DEST ; plus la sorte de lieu (Places.FUEL...) × 16. */
    interface TextMaker { int make(String text, int style, int[] size); }
    static final int T_DAY = 0, T_NIGHT = 1, T_DEST = 2;
    TextMaker text;
    private volatile Dest dest;
    private static final class Dest { double lat, lon; String name; }

    /** Effets : 2 tout, 1 sans les plus lourds (fenêtres, pluie), 0 aucun. Choisi par Drive3D selon la puce. */
    volatile int effects = 2;

    private volatile Near ahead;

    /** La route devant la voiture, avec ou sans navigation (null : inconnue) : rien ne doit la cacher. */
    void setAhead(double[] lat, double[] lon) {
        Near q = null;
        if (lat != null && lat.length > 2) { q = new Near(); q.lat = lat; q.lon = lon; }
        ahead = q;
    }

    /** Arrivée de la navigation (ou null). Peut être appelé de n'importe quel fil. */
    void setDest(String name, double lat, double lon) {
        Dest d = null;
        if (name != null) { d = new Dest(); d.name = name; d.lat = lat; d.lon = lon; }
        dest = d;
    }

    // ---------- Qualité ----------
    /** 0 : tout ; 1 : sans ombres ; 2 : moins loin, sans arbres au loin ; 3 : le minimum. */
    volatile int quality;
    private static final float[] RADIUS = {720, 660, 520, 400};
    private float radius() { return RADIUS[Math.max(0, Math.min(3, quality))]; }

    /** Octets envoyés à la puce au plus par image. */
    private static final int UPLOAD_MAX = 128 * 1024;

    // ---------- Cases : préparées sur leur fil, puis confiées à la puce ----------
    private static final class GpuTile {
        World3D.Tile t;
        final int[] b = new int[8];         // sol, lignes, marquages, lampadaires : sommets puis numéros
        int[] vv = new int[0], vi = new int[0], vn = new int[0];
        int step, sent;                     // prochain tampon à envoyer, et ce qui en est déjà parti (octets)
        boolean ready;
        double bornMs = -1;
        float ox, oy, dist;                 // position du coin par rapport à la voiture, distance
        boolean seen, ghost;                // ghost : contient de quoi cacher la route
        int groundN, glowN;
    }

    private final HashMap<Integer, GpuTile> tiles = new HashMap<>();
    private final ArrayList<GpuTile> draw = new ArrayList<>();
    private final ConcurrentLinkedQueue<World3D.Tile> loaded = new ConcurrentLinkedQueue<>();
    private final HashSet<Integer> empty = new HashSet<>();
    private final Object want = new Object();
    private int[] wanted = new int[0];      // cases à lire, les plus utiles d'abord
    private Thread loader;
    private volatile boolean stop, reading;
    private int lastIx = -1, lastIy = -1, lastHead = -99, lastQ = -1;
    int drawn, tris;                        // mesures (mode test)
    volatile int loadedTiles;

    /** À faire sur le fil de lecture avant la première case (lire le fichier des bandes). */
    Runnable before;

    /** Ouvre le fichier du monde et démarre le fil de lecture. */
    void start(final File file) {
        stop = false;
        loader = new Thread(new Runnable() {
            @Override public void run() { load(file); }
        }, "vue3d-lecture");
        loader.setPriority(Thread.MIN_PRIORITY + 1);
        loader.start();
    }

    void stop() {
        stop = true;
        synchronized (want) { want.notifyAll(); }
    }

    private void load(File file) {
        World3D w = null;
        try {
            if (before != null) before.run();
            w = new World3D(file);
            synchronized (worldLock) { world = w; }
            while (!stop) {
                int k = -1;
                synchronized (want) {
                    while (!stop && wanted.length == 0) want.wait(2000);
                    if (wanted.length > 0) {
                        k = wanted[0];
                        reading = true;
                        wanted = java.util.Arrays.copyOfRange(wanted, 1, wanted.length);
                    }
                }
                if (stop || k < 0) continue;
                World3D.Tile t = null;
                try {
                    t = w.load(k);
                } catch (java.io.IOException | RuntimeException e) {
                    CrashLog.soft("vue 3D (case)", e);
                }
                if (t == null) { t = new World3D.Tile(); t.key = k; t.groundV = null; }
                loaded.add(t);
                reading = false;
                // jamais trop d'avance : la mémoire reste petite
                while (!stop && loaded.size() > 4) Thread.sleep(15);
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable e) {
            error = "fichier abîmé, retélécharge-le dans les réglages";
            CrashLog.soft("vue 3D (fichier)", e);
        } finally {
            synchronized (worldLock) { world = null; }
            if (w != null) try { w.close(); } catch (Exception ignored) { }
        }
    }

    /** Vrai si toutes les cases proches sont dessinées (tests). */
    boolean settled() {
        synchronized (want) { return wanted.length == 0 && !reading && loaded.isEmpty() && uploading == null && (loadedTiles > 0 || !empty.isEmpty()); }
    }

    private void choose(View v, double camHead) {
        int cx = World3D.ix(v.lon), cy = World3D.iy(v.lat), hd = (int) Math.round(camHead / 20), q = quality;
        if (cx == lastIx && cy == lastIy && hd == lastHead && q == lastQ) return;
        lastIx = cx;
        lastIy = cy;
        lastHead = hd;
        lastQ = q;
        double r = radius(), fx = Math.sin(Math.toRadians(camHead)), fy = Math.cos(Math.toRadians(camHead));
        int n = (int) Math.ceil(r / 390) + 1;
        ArrayList<double[]> l = new ArrayList<>();
        for (int dy = -n; dy <= n; dy++) for (int dx = -n; dx <= n; dx++) {
            int ix = cx + dx, iy = cy + dy, k = World3D.key(ix, iy);
            double kx = World3D.kx(iy);
            double x0 = (ix * World3D.DLON - v.lon) * kx, y0 = (iy * World3D.DLAT - v.lat) * World3D.KY;
            double nx = Math.max(0, Math.max(x0, -(x0 + World3D.DLON * kx))), ny = Math.max(0, Math.max(y0, -(y0 + World3D.DLAT * World3D.KY)));
            double d = Math.hypot(nx, ny);
            double ahead = (x0 + 198) * fx + (y0 + 198) * fy;
            // devant : jusqu'au bout de la vue ; derrière : juste de quoi pouvoir faire demi-tour
            if (d > (ahead > -100 ? r + 60 : 260)) continue;
            if (tiles.containsKey(k) || empty.contains(k)) continue;
            l.add(new double[]{k, d - ahead * 0.35});
        }
        java.util.Collections.sort(l, new java.util.Comparator<double[]>() {
            @Override public int compare(double[] a, double[] b) { return Double.compare(a[1], b[1]); }
        });
        int[] w = new int[l.size()];
        for (int i = 0; i < w.length; i++) w[i] = (int) l.get(i)[0];
        synchronized (want) { wanted = w; want.notifyAll(); }
        // on oublie les cases loin derrière
        for (Iterator<GpuTile> it = tiles.values().iterator(); it.hasNext(); ) {
            GpuTile g = it.next();
            if (Math.abs(g.t.ix - cx) > n + 1 || Math.abs(g.t.iy - cy) > n + 1) { free(g); it.remove(); }
        }
        if (empty.size() > 4000) empty.clear();
    }

    private void free(GpuTile g) {
        if (g == uploading) uploading = null;
        GLES20.glDeleteBuffers(8, g.b, 0);
        if (g.vv.length > 0) {
            GLES20.glDeleteBuffers(g.vv.length, g.vv, 0);
            GLES20.glDeleteBuffers(g.vi.length, g.vi, 0);
        }
    }

    private GpuTile uploading;

    /** Confie au plus un tampon à la puce : l'envoi d'une grosse case est étalé sur plusieurs images. */
    private void upload(double now) {
        if (uploading == null) {
            World3D.Tile t = loaded.poll();
            if (t == null) return;
            if (t.groundV == null) { empty.add(t.key); return; }
            if (tiles.containsKey(t.key)) return;
            GpuTile g = new GpuTile();
            g.t = t;
            GLES20.glGenBuffers(8, g.b, 0);
            int n = t.volV.size();
            g.vv = new int[n];
            g.vi = new int[n];
            g.vn = new int[n];
            if (n > 0) { GLES20.glGenBuffers(n, g.vv, 0); GLES20.glGenBuffers(n, g.vi, 0); }
            for (int i = 0; i < n; i++) g.vn[i] = t.volI.get(i).capacity() / 2;
            g.groundN = t.groundN;
            g.glowN = t.glowN;
            tiles.put(t.key, g);
            uploading = g;
        }
        // un petit morceau par image : jamais d'image en retard parce qu'un gros quartier arrive
        GpuTile g = uploading;
        World3D.Tile t = g.t;
        int budget = UPLOAD_MAX, n = 8 + 2 * g.vv.length;
        while (budget > 0 && g.step < n) {
            int s = g.step;
            boolean index = (s & 1) == 1;
            ByteBuffer b;
            int id;
            if (s < 8) {
                b = s == 0 ? t.groundV : s == 1 ? t.groundI : s == 2 ? t.lineV : s == 3 ? t.lineI : s == 4 ? t.markV : s == 5 ? t.markI : s == 6 ? t.glowV : t.glowI;
                id = g.b[s];
            } else {
                int i = (s - 8) / 2;
                b = index ? t.volI.get(i) : t.volV.get(i);
                id = index ? g.vi[i] : g.vv[i];
            }
            int target = index ? GLES20.GL_ELEMENT_ARRAY_BUFFER : GLES20.GL_ARRAY_BUFFER, size = b.capacity();
            GLES20.glBindBuffer(target, id);
            if (g.sent == 0) {
                b.position(0);
                if (size <= budget) GLES20.glBufferData(target, size, b, GLES20.GL_STATIC_DRAW);
                else GLES20.glBufferData(target, size, null, GLES20.GL_STATIC_DRAW);
                if (size <= budget) { budget -= Math.max(4096, size); g.step++; continue; }
            }
            int part = Math.min(budget, size - g.sent) & ~3;
            if (part <= 0) { if (size - g.sent >= 4) break; part = size - g.sent; }
            b.position(g.sent);
            GLES20.glBufferSubData(target, g.sent, part, b);
            g.sent += part;
            budget -= Math.max(4096, part);
            if (g.sent >= size) { g.sent = 0; g.step++; }
        }
        if (g.step >= n) {
            // tout est chez la puce : on libère la copie Java
            t.groundV = t.groundI = t.lineV = t.lineI = t.markV = t.markI = t.glowV = t.glowI = null;
            t.volV.clear();
            t.volI.clear();
            g.ready = true;
            g.bornMs = now;
            lastBorn = now;
            uploading = null;
            loadedTiles = tiles.size();
        }
    }

    private static void put(int id, ByteBuffer b, boolean index) {
        int target = index ? GLES20.GL_ELEMENT_ARRAY_BUFFER : GLES20.GL_ARRAY_BUFFER;
        b.position(0);
        GLES20.glBindBuffer(target, id);
        GLES20.glBufferData(target, b.capacity(), b, GLES20.GL_STATIC_DRAW);
    }

    // ---------- Couleurs ----------
    /** Zones 0-7, lignes 8-15, volumes (murs, toits) 16-23, puis brume, ciel, bord des routes, itinéraire. */
    private static final int[] DAY = {
            0xE9EBEE, 0xE3EADB, 0xD0E2C3, 0xB5D0A6, 0xA9CDEB, 0xEFE6CF, 0xCFD4DB, 0,
            0xF4F5F6, 0xC9CED6, 0x8A9099, 0xA9CDEB, 0xFFFFFF, 0x2F6BFF, 0xDADDE2, 0xBCC2CC,
            0xE9E6E1, 0xA3C596, 0x93BC84, 0x8C939D, 0xFBFAF8, 0xB9D6AC, 0xAFD19F, 0x7B8087};
    private static final int[] NIGHT = {
            0x232831, 0x232C2C, 0x24352D, 0x20342B, 0x16304A, 0x2A2A26, 0x394150, 0,
            0x2C313A, 0x3F4755, 0x79818E, 0x16304A, 0xB9C2CF, 0x3F86FF, 0x2B303A, 0x434B59,
            0x39404E, 0x274536, 0x2B4D3B, 0x596070, 0x4B5464, 0x31553F, 0x355F47, 0x6B7486};
    // brume (horizon), haut du ciel, bord des routes, ombre
    private static final int[] DAY2 = {0xE6EDF5, 0x8FBCE9, 0xAEB5C0, 0x3B4A63};
    private static final int[] NIGHT2 = {0x1B2432, 0x090D16, 0x555F70, 0x000000};
    private final float[] pal = new float[72], sky = new float[12];
    private float nightMix = -1;

    /** Changements en douceur : crépuscule, pluie, neige, brouillard, nuages, freins, voiture en mouvement. */
    private final float[] now = new float[10];
    private static final int DUSK = 0, RAIN = 1, SNOW = 2, FOG_ = 3, CLOUD = 4, BRAKE = 5, MOVE = 6, DEEP = 7, FAST = 8, ARROW = 9;
    private boolean settling;
    private double palMs;
    private final double[] sun = {-0.62, -0.60, 0.50, 0.863}; // direction du soleil, longueur des ombres

    private void toward(int i, float to, double dt, double speed) {
        if (nightMix < 0) now[i] = to;
        if (now[i] == to) return;
        float st = (float) (dt * speed);
        now[i] = now[i] < to ? Math.min(to, now[i] + st) : Math.max(to, now[i] - st);
        settling |= now[i] != to;
    }

    private static float unit(float x) { return x >= 0 && x <= 1 ? x : x > 1 ? 1 : 0; }

    private void palette(View v) {
        double dt = palMs == 0 ? 0 : Math.max(0, Math.min(0.2, (v.timeMs - palMs) / 1000));
        palMs = v.timeMs;
        settling = false;
        boolean known = !Double.isNaN(v.sunAz) && !Double.isNaN(v.sunEl);
        // lever et coucher : de 8° sous l'horizon à 10° au-dessus
        toward(DUSK, known ? unit((float) (1.15 - Math.abs(v.sunEl - 1) / 8)) : 0, dt, 0.8);
        toward(RAIN, unit(v.rain), dt, 0.5);
        toward(SNOW, unit(v.snow), dt, 0.5);
        toward(FOG_, unit(v.fog), dt, 0.4);
        toward(CLOUD, unit(v.cloud), dt, 0.5);
        toward(BRAKE, v.brake ? 1 : 0, dt, v.brake ? 9 : 5);
        toward(MOVE, v.mps > 0.7 ? 1 : 0, dt, 1.5);
        toward(DEEP, v.deep && v.night ? 1 : 0, dt, 0.8);
        toward(FAST, unit((float) ((v.mps - 24) / 9)), dt, 0.6);
        toward(ARROW, v.turnM >= 0 && v.turnM < 170 && v.turnAt > 0 ? 1 : 0, dt, 2);
        if (known && v.sunEl > -3) {
            double a = Math.toRadians(v.sunAz);
            sun[0] = Math.sin(a) * 0.863;
            sun[1] = Math.cos(a) * 0.863;
            sun[3] = Math.max(0.55, Math.min(1.25, 0.6 / Math.tan(Math.toRadians(Math.max(8, v.sunEl)))));
        } else { sun[0] = -0.62; sun[1] = -0.60; sun[3] = 0.863; }
        float to = v.night ? 1 : 0;
        if (nightMix == to && !settling && !moved && lastDusk == now[DUSK] && lastMonth == v.month) return;
        moved = settling;
        lastDusk = now[DUSK];
        lastMonth = v.month;
        nightMix = nightMix < 0 ? to : to > nightMix ? Math.min(1, nightMix + 0.04f) : Math.max(0, nightMix - 0.04f);
        for (int i = 0; i < 24; i++) mix(pal, i, DAY[i], NIGHT[i]);
        for (int i = 0; i < 4; i++) mix(sky, i, DAY2[i], NIGHT2[i]);
        for (int i = 0; i < 2; i++) mix(roof, i, ROOF_DAY[i], ROOF_NIGHT[i]);
        season(v.month);
        float n = nightMix, d = now[DUSK] * (1 - 0.7f * now[CLOUD]), c = now[CLOUD], w = now[RAIN], sn = now[SNOW];
        // ciel : nuages, puis lever ou coucher de soleil
        blend(sky, 0, 0xD6DBE1, 0x1C222C, c * 0.75f);
        blend(sky, 1, 0xA9B4C1, 0x11161F, c * 0.8f);
        blend(sky, 0, 0xF7CDA6, 0x5E4150, d * 0.85f);
        blend(sky, 1, 0x7C9FD6, 0x18203C, d * 0.8f);
        for (int i = 0; i < 24; i++) {
            if (i == 12 || i == 13) continue; // marquages et itinéraire gardent leur couleur
            // lumière chaude au crépuscule, sol mouillé plus sombre
            float wet = 1 - w * (i == 9 || i == 15 || i == 14 ? 0.16f : i < 8 ? 0.06f : 0.03f);
            pal[i * 3] *= (1 + 0.05f * d) * wet;
            pal[i * 3 + 1] *= (1 - 0.03f * d) * wet;
            pal[i * 3 + 2] *= (1 - 0.10f * d) * wet;
            boolean top = i == 20 || i == 21 || i == 22 || i == 17 || i == 18;
            if (i < 4 || i == 5 || i == 8 || top) blend(pal, i, 0xF6F8FB, 0x5C677C, sn * (i == 17 || i == 18 ? 0.45f : 0.8f));
            else if (i == 9 || i == 15 || i == 6) blend(pal, i, 0xE3E7EC, 0x4A5466, sn * 0.45f);
        }
        for (int i = 0; i < 2; i++) blend(roof, i, 0xF6F8FB, 0x5C677C, sn * 0.85f);
        // nuit profonde : presque noir, les routes et l'itinéraire restent lisibles
        float dp = now[DEEP];
        if (dp > 0) {
            for (int i = 0; i < 24; i++) if (i != 12 && i != 13) blend(pal, i, 0, i >= 8 && i < 16 ? 0x20252E : 0x07090D, dp * (i >= 8 && i < 16 ? 0.75f : 0.88f));
            blend(pal, 12, 0, 0x6E7683, dp * 0.7f);
            for (int i = 0; i < 3; i++) blend(sky, i, 0, i == 2 ? 0x333A46 : 0x04060A, dp * 0.9f);
            for (int i = 0; i < 2; i++) blend(roof, i, 0, 0x090B10, dp * 0.88f);
        }
        mix(extra, 0, 0xEFF1F4, 0xFFE9B8);  // lampe
        mix(extra, 1, 0xE0474B, 0x9C3A40);  // rouge
        mix(extra, 2, 0x7FA98A, 0x274A3C);  // sapin
        mix(extra, 3, 0xDDE0E5, 0x2D333D);  // trottoir
        mix(extra, 4, 0xC3C9D2, 0x3D4552);  // bordure
        blend(extra, 2, 0xF6F8FB, 0x5C677C, sn * 0.5f);
        blend(extra, 3, 0xF6F8FB, 0x4C566A, sn * 0.7f);
    }

    /** Arbres et forêts : bruns en hiver, dorés en automne, vert tendre au printemps. */
    private void season(int m) {
        if (m < 0) return;
        int a = m == 11 || m <= 1 ? 0xA79E92 : m == 10 || m == 9 ? 0xD0A063 : m == 2 || m == 3 ? 0xB3D28C : 0;
        int b = m == 11 || m <= 1 ? 0x3E3D3F : m == 10 || m == 9 ? 0x4F4030 : m == 2 || m == 3 ? 0x34543A : 0;
        if (a == 0) return;
        float k = m == 2 || m == 3 ? 0.45f : m == 9 ? 0.45f : 0.72f;
        for (int i : LEAVES) blend(pal, i, a, b, k);
        if (m == 11 || m <= 1) for (int i = 1; i < 4; i++) blend(pal, i, 0xD9DCCB, 0x262C2B, 0.35f); // prés ternes
    }

    private static final int[] LEAVES = {17, 18, 21, 22};
    private final float[] extra = new float[15];
    private boolean moved = true;
    private float lastDusk = -1;
    private int lastMonth = -2;
    private final float[] roof = new float[6];
    /** Tuiles, ardoises. */
    private static final int[] ROOF_DAY = {0xD0A895, 0xA9B0BB}, ROOF_NIGHT = {0x57444A, 0x3D4656};
    /** Teintes des façades : brique claire, sable, blanc, gris (le blanc des murs est multiplié). */
    private static final float[] TINT = {0.985f, 0.885f, 0.83f, 1.01f, 0.965f, 0.895f, 1.02f, 1.02f, 1.02f, 0.94f, 0.965f, 1.0f};

    /** Mélange une couleur de o vers a (jour) ou b (nuit). */
    private void blend(float[] o, int i, int a, int b, float k) {
        if (k <= 0) return;
        for (int q = 0; q < 3; q++) {
            int s = 16 - 8 * q;
            float to = ((a >> s & 255) * (1 - nightMix) + (b >> s & 255) * nightMix) / 255f;
            o[i * 3 + q] += (to - o[i * 3 + q]) * Math.min(1, k);
        }
    }

    private void mix(float[] o, int i, int a, int b) {
        for (int k = 0; k < 3; k++) {
            int s = 16 - 8 * k;
            o[i * 3 + k] = ((a >> s & 255) * (1 - nightMix) + (b >> s & 255) * nightMix) / 255f;
        }
    }

    // ---------- Programmes de la puce ----------
    private static final String HEAD =
            "#ifdef GL_ES\n#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n#endif\n";
    // brume : 0 près, 1 au bout de la vue
    private static final String FOG = "uniform vec3 uFog;\n"
            + "float fog(vec2 p){float d=clamp((length(p)-.42)*1.95,0.,1.);return d*d*(3.-2.*d);}\n";

    private static final String GROUND_V = "attribute vec4 aP;uniform mat4 uM;uniform vec4 uO;uniform float uR;uniform vec3 uPal[8];"
            + "varying vec3 vC;varying vec2 vP;varying vec3 vW;void main(){vec2 p=aP.xy*uO.z+uO.xy;vP=p/uR;int k=int(aP.z+.5);vC=uPal[k];"
            + "vW=vec3(aP.xy*uO.z,abs(aP.z-4.)<.5?1.:0.);gl_Position=uM*vec4(p,0.,1.);}";
    // eau : petites vagues qui avancent, reflet du ciel au loin
    private static final String GROUND_F = HEAD + FOG + "varying vec3 vC;varying vec2 vP;varying vec3 vW;uniform vec3 uTop;uniform vec2 uT;"
            + "void main(){vec3 c=vC;if(vW.z>.5&&uT.y>0.){vec2 q=vW.xy;float r=length(vP)*uT.y;float f=clamp(1.3-r/150.,0.,1.);"
            + "float a=sin(q.x*.55+q.y*.35+uT.x*1.2+1.3*sin(q.y*.21-uT.x*.5)),b=sin(q.y*.83-q.x*.47-uT.x*.9+1.1*sin(q.x*.33+uT.x*.4));"
            + "c=mix(c,uTop,.16+.10*a*b*f);c+=.05*f*smoothstep(.60,1.,a*b);}gl_FragColor=vec4(mix(c,uFog,fog(vP)),1.);}";

    // Lignes : largeur au moins d'un pixel (en s'effaçant plutôt qu'en clignotant), bords lissés
    private static final String LINE_V = "attribute vec4 aP;attribute vec2 aW;attribute vec2 aS;uniform mat4 uM;uniform vec4 uO;"
            + "uniform vec4 uL;uniform vec3 uE;uniform float uR;uniform vec3 uPal[8];uniform vec3 uKind[3];uniform vec4 uCol;"
            + "varying vec3 vC;varying vec2 vP;varying vec3 vD;varying float vA;"
            + "void main(){vec2 c=aP.xy*uO.z+uO.xy;vec4 q=uM*vec4(c,0.,1.);vec2 e=c-uE.xy;float d=length(e)+.01;"
            + "vec2 n=aP.zw/8192.;float px=max(q.w,1.)*uL.y*(1.+abs(dot(n,e))/d*(min(d/uE.z,14.)-1.));"
            + "float hw=aW.x*.01+uL.x;float h=max(hw,px*.55);vA=min(hw/h,1.)*uL.z;float o=h+px*.7;"
            + "vec2 p=c+n*o;vD=vec3(aS.x*o/px,h/px,(aW.y*.1-uL.w)*.1);vP=p/uR;"
            + "vC=mix(aS.y>7.5?uKind[int(aS.y-7.5)]:uPal[int(aS.y+.5)],uCol.rgb,uCol.a);gl_Position=uM*vec4(p,0.,1.);}";
    private static final String LINE_F = HEAD + FOG + "varying vec3 vC;varying vec2 vP;varying vec3 vD;varying float vA;uniform float uCut;"
            + "void main(){float a=clamp(vD.y-abs(vD.x)+.5,0.,1.)*vA;float f=fog(vP);vec3 c=vC;"
            // itinéraire : bord un peu plus foncé, comme un ruban posé sur la route
            + "if(uCut>.5){a*=clamp(vD.z*4.,0.,1.)*(1.-f);f=0.;float b=abs(vD.x)/max(vD.y,.01);c*=1.-.30*smoothstep(.74,.86,b);}"
            + "gl_FragColor=vec4(mix(c,uFog,f),a);}";

    // Volumes. uK : direction de la caméra (x, y), recul, pousse des nouvelles cases.
    private static final String VOL_HEAD = "attribute vec4 aP;attribute vec2 aC;attribute vec4 aN;uniform mat4 uM;uniform vec4 uO;uniform vec4 uK;"
            + "uniform float uR;\n"
            // ce qui se trouverait entre la caméra et la voiture s'aplatit en douceur
            + "float low(vec2 c){float a=dot(c,uK.xy),b=abs(dot(c,vec2(uK.y,-uK.x)));"
            + "return mix(.06,1.,max(smoothstep(9.,24.,b),smoothstep(6.,26.,a)));}\n";
    /** Sorte (0 mur, 1 forêt, 2 arbre, 3 poteau, 4 toit), rayon et hauteur du bâtiment, rangés ensemble dans aP.w. */
    private static final String KIND = "float k=mod(aP.w+.5,8.);k=floor(k);";
    private static final String VOL_V = "#define FX 0\n" + VOL_HEAD + "uniform vec3 uPal[8];uniform vec3 uRoof[2];uniform vec3 uTint[4];uniform vec3 uX[3];uniform vec4 uS;"
            + "uniform float uG;uniform vec2 uW[5];uniform vec3 uC;varying vec4 vC;varying vec4 vW;\n#if FX>1\nvarying vec3 vT;\n#endif\n"
            // ce bâtiment (centre c, rayon r, hauteur h) est-il entre la caméra et la route devant la voiture ?
            + "float hide(vec2 c,float r,float h){float f=0.;vec2 e=c-uC.xy;for(int i=0;i<5;i++){vec2 d=uW[i]-uC.xy;float L=length(d);float a=dot(e,d)/L;"
            + "float b=abs(e.x*d.y-e.y*d.x)/L;float ray=uC.z*(1.-(a+r*.6)/L);"
            + "f=max(f,(1.-smoothstep(r*.6,r+2.5,b))*smoothstep(0.,2.5,h-ray)*(1.-smoothstep(L-3.,L+r*.3,a))*step(0.,a));}return f;}\n"
            + "void main(){" + KIND + "vec2 p=aP.xy*uO.z+uO.xy;vec2 c=aC*uO.z+uO.xy;float al=1.;"
            + "if(uG>-.5){float r=mod(floor(aP.w/8.),64.),h=floor(aP.w/512.)*2.;float f=r>0.?hide(c,r,h):0.;al=1.-.80*f;"
            + "if(abs(step(.02,f)-uG)>.5){vC=vec4(0.);vW=vec4(0.);\n#if FX>1\nvT=vec3(0.);\n#endif\ngl_Position=vec4(2.,2.,2.,1.);return;}}"
            + "float lo=low(c);float z=aP.z*uO.z*uK.w*lo;if(k>1.5&&abs(k-4.)>.5)p=c+(p-c)*lo;"
            + "vec3 n=aN.xyz;float l=max(dot(n,uS.xyz),0.);float top=step(.9,n.z)*step(k,3.5);int i=int(k+.5);"
            + "vec3 b;float glow=0.;if(k>4.5){if(k>6.5)b=uX[2]*(.72+.32*max(n.z,0.));else if(k>5.5){glow=.6;b=abs(aN.w)<.3?uX[1]:(aN.w>0.?vec3(1.08,1.09,1.10):vec3(.16,.42,.85))*uX[1].r;}else{b=uX[0];glow=1.;}}else if(k>3.5)b=mix(uRoof[1],uRoof[0],smoothstep(-.35,-.05,aN.w))*(.95+.1*fract(aN.w*7.3));"
            + "else{b=mix(uPal[i],uPal[i+4],max(top,step(1.5,k)*step(k,2.5)*max(n.z,0.)));"
            + "if(k<.5)b*=mix(uTint[int(clamp(floor((aN.w+1.)*2.),0.,3.))],vec3(1.),top)*(.98+.04*fract(aN.w*9.1));else if(k<2.5)b*=.93+.12*fract(aN.w*5.7);}"
            // pied des murs un peu plus sombre : les bâtiments sont posés, pas flottants
            + "float sh=.74+.26*l+.07*min(aP.z*uO.z*.12,1.);b*=mix(vec3(sh*.97,sh*.985,sh*1.02),vec3(1.),max(top,glow));"
            + "float d=clamp((length(p)/uR-.42)*1.95,0.,1.);vC=vec4(b,al);d=d*d*(3.-2.*d);"
            // étages : une ligne discrète tous les 3 m, seulement de près (vW : hauteur, force, brume)
            + "float q=length(p-uC.xy);vW=vec4(aP.z*uO.z/3.,(1.-top)*step(k,.5)*clamp(1.6-q/90.,0.,1.),d,q);"
            + "\n#if FX>1\nvT=vec3(dot(aP.xy*uO.z,vec2(-n.y,n.x))/2.7,floor(aN.w*127.),(1.-top)*step(k,.5)*clamp(1.5-q/120.,0.,1.));\n#endif\n"
            + "gl_Position=uM*vec4(p,z,1.);}";
    private static final String VOL_F = "#define FX 0\n" + HEAD + "varying vec4 vC;varying vec4 vW;uniform vec3 uFog;uniform float uPx;"
            + "\n#if FX>1\nvarying vec3 vT;uniform vec4 uWin;uniform vec3 uLit;\n#endif\n"
            + "void main(){vec3 c=vC.rgb;float e=.045+vW.w*uPx,f=fract(vW.x);"
            + "\n#if FX>1\n"
            // fenêtres : reflets discrets le jour, quelques-unes allumées la nuit
            + "if(vT.z>.01){float s=.03+vW.w*uPx*1.2;float wx=abs(fract(vT.x)-.5),wy=abs(f-.52);"
            + "float w=(1.-smoothstep(.19-s,.19+s,wx))*(1.-smoothstep(.23-s,.23+s,wy))*vT.z;"
            + "float h=fract(sin(dot(vec3(floor(vT.x),floor(vW.x),floor(vT.y+.5)),vec3(12.99,78.23,3.71)))*437.58);"
            + "float on=step(.70,h)*uWin.w;c=mix(c,mix(uWin.rgb,uLit*(.75+.8*(h-.7)),on),w*mix(.42,.85,on));}else\n#endif\n"
            + "c*=1.-.07*vW.y*(1.-smoothstep(e*.4,e*1.4,abs(f-.5)));gl_FragColor=vec4(mix(c,uFog,vW.z),vC.a);}";
    // Ombre : le même bâtiment, couché sur le sol dans la direction du soleil
    private static final String SHADOW_V = VOL_HEAD + "uniform vec2 uSh;varying vec2 vP;"
            + "void main(){" + KIND + "vec2 p=aP.xy*uO.z+uO.xy;vec2 c=aC*uO.z+uO.xy;float lo=low(c);float z=aP.z*uO.z*uK.w*lo;if(k>1.5&&abs(k-4.)>.5)p=c+(p-c)*lo;p+=uSh*z;vP=p/uR;gl_Position=uM*vec4(p,0.,1.);}";
    private static final String SHADOW_F = HEAD + FOG + "varying vec2 vP;uniform vec4 uCol;"
            + "void main(){gl_FragColor=vec4(uCol.rgb,uCol.a*(1.-fog(vP)));}";

    private static final String SKY_V = "attribute vec2 aP;uniform float uH;varying float vY;varying vec2 vP;void main(){vY=(aP.y-uH);vP=aP;gl_Position=vec4(aP,0.,1.);}";
    // uSun : place à l'écran, force, format de l'écran ; uSky : direction de la caméra, temps, nuages, nuit ; uMoon : place, force, part éclairée
    private static final String SKY_F = "#define FX 0\n" + HEAD + "varying float vY;varying vec2 vP;uniform vec3 uFog;uniform vec3 uTop;uniform vec4 uSun;uniform vec4 uSky;uniform vec4 uMoon;\n"
            + "#if FX>1\nfloat h2(vec2 p){p=fract(p*vec2(.1031,.1130));p+=dot(p,p.yx+33.33);return fract((p.x+p.y)*p.x*97.);}\n"
            + "float vn(vec2 p){vec2 i=floor(p),f=fract(p);f=f*f*(3.-2.*f);return mix(mix(h2(i),h2(i+vec2(1.,0.)),f.x),mix(h2(i+vec2(0.,1.)),h2(i+vec2(1.,1.)),f.x),f.y);}\n#endif\n"
            + "void main(){float t=clamp((vY-.02)*1.5,0.,1.);vec3 c=mix(uFog,uTop,t*(2.-t));"
            + "\n#if FX>1\nif(vY>0.){float az=uSky.x+vP.x*.384*uSun.w,el=vY*.384;"
            // étoiles : une par petite case du ciel, au hasard
            + "if(uSky.w>.02){vec2 q=vec2(az,el)*34.;vec2 i=floor(q);float h=h2(i+7.);vec2 d=fract(q)-vec2(.3+.4*fract(h*17.),.3+.4*fract(h*31.));"
            + "c+=vec3(.8,.86,1.)*uSky.w*(1.-uSky.z)*step(.72,h)*(.35+.65*fract(h*53.))*(1.-smoothstep(.02,.075,length(d)))*smoothstep(.02,.12,el);}"
            // nuages : plus serrés vers l'horizon, ils glissent lentement
            + "vec2 q=vec2(az*7.+uSky.y*.02,.9/(el+.09)+uSky.y*.012);float n=.62*vn(q)+.26*vn(q*2.3+5.)+.12*vn(q*5.1);"
            + "float k=smoothstep(.70-.42*uSky.z,.88-.30*uSky.z,n)*smoothstep(0.,.05,el)*.75;c=mix(c,mix(uFog*1.03,vec3(1.),.5-.45*uSky.w),k*(1.-.45*uSky.w));}\n#endif\n"
            + "if(uMoon.z>0.){vec2 d=(vP-uMoon.xy)*vec2(uSun.w,1.);float r=length(d);float lit=smoothstep(-.006,.006,length(d-vec2(.085*uMoon.w,0.))-.045);"
            + "c+=vec3(.55,.62,.75)*uMoon.z*.22*exp(-r*9.);c=mix(c,vec3(.93,.94,.90),uMoon.z*(1.-smoothstep(.040,.046,r))*lit);}"
            + "if(uSun.z>0.){vec2 d=(vP-uSun.xy)*vec2(uSun.w,1.);float r=length(d);c=mix(c,vec3(1.,.70,.40),uSun.z*.8*exp(-r*1.9));c=mix(c,vec3(1.,.88,.66),uSun.z*.7*exp(-r*6.5));"
            + "c=mix(c,vec3(1.,.93,.78),uSun.z*(1.-smoothstep(.05,.062,r)));}gl_FragColor=vec4(min(c,1.),1.);}";

    // Lampadaires : disques de lumière posés au sol
    private static final String GLOW_V = "attribute vec4 aP;uniform mat4 uM;uniform vec4 uO;uniform float uR;varying vec2 vT;varying vec2 vP;"
            + "void main(){vec2 p=aP.xy*uO.z+uO.xy;vP=p/uR;vT=aP.zw*.001;gl_Position=uM*vec4(p,0.,1.);}";
    private static final String GLOW_F = HEAD + FOG + "varying vec2 vT;varying vec2 vP;uniform vec4 uCol;"
            + "void main(){float a=clamp(1.-dot(vT,vT),0.,1.);gl_FragColor=vec4(uCol.rgb,uCol.a*a*a*(1.-fog(vP)));}";

    // Au sol, autour de la voiture : ombre douce et lumière des phares. uQ : centre et direction ; uZ : demi-taille, avance, flou
    private static final String FLAT_V = "attribute vec4 aP;uniform mat4 uM;uniform vec4 uQ;uniform vec4 uZ;varying vec2 vT;"
            + "void main(){vT=aP.xy*uZ.xy;vec2 p=uQ.xy+vec2(uQ.w,-uQ.z)*vT.x+uQ.zw*(vT.y+uZ.z);gl_Position=uM*vec4(p,0.,1.);}";
    private static final String SOFT_F = HEAD + "varying vec2 vT;uniform vec4 uY;uniform vec4 uCol;"
            + "void main(){float s=length(max(abs(vT)-uY.xy+uY.w,0.))/uY.w;float a=clamp(1.-s,0.,1.);gl_FragColor=vec4(uCol.rgb,uCol.a*a*a*(3.-2.*a));}";
    private static final String BEAM_F = HEAD + "varying vec2 vT;uniform vec4 uY;uniform vec4 uCol;"
            + "void main(){float y=vT.y/uY.y*.5+.5,w=.55+y*4.6,o=.7+y*.8;float a=(vT.x-o)/w,b=(vT.x+o)/w;"
            + "float f=smoothstep(0.,.05,y)*(1.-y)*(1.-y*.6);gl_FragColor=vec4(uCol.rgb,uCol.a*f*min(1.,exp(-a*a)+exp(-b*b)));}";
    // Pluie et neige : des traits (ou des points) qui tombent, calculés par la puce
    private static final String RAIN_V = "attribute vec4 aP;uniform vec4 uQ;uniform float uT;varying float vA;"
            + "void main(){float y=1.15-2.3*fract(aP.y+uT*aP.w);float x=aP.x*1.2;vec2 p=vec2(x+x*(.5-y*.35)*uQ.x,y);p+=vec2(x*uQ.x*.5,-1.)*uQ.y*aP.z*aP.w;"
            + "vA=1.-aP.z*.85;gl_PointSize=uQ.w*(.6+aP.w*.5);gl_Position=vec4(p,0.,1.);}";
    private static final String RAIN_F = HEAD + "varying float vA;uniform vec4 uCol;void main(){gl_FragColor=vec4(uCol.rgb,uCol.a*vA);}";
    // Vitesse : des traits qui filent depuis l'horizon vers les bords
    private static final String FAST_V = "attribute vec4 aP;uniform float uT;uniform float uH;varying float vA;"
            + "void main(){float t=fract(aP.y+uT*aP.w)+aP.z*.05;float a=aP.x*2.6;vec2 d=vec2(sin(a)*1.35,-abs(cos(a))*.9-.1);float r=.45+t*t*1.3;"
            + "vA=smoothstep(.55,1.1,r*abs(d.x))*(1.-aP.z*.6);gl_Position=vec4(d.x*r,uH*.8+d.y*r,0.,1.);}";
    private static final String SNOW_F = HEAD + "varying float vA;uniform vec4 uCol;void main(){vec2 d=gl_PointCoord*2.-1.;float a=clamp(1.3-dot(d,d)*1.3,0.,1.);gl_FragColor=vec4(uCol.rgb,uCol.a*a);}";

    private static final String TEX_V = "attribute vec4 aP;uniform vec4 uQ;uniform vec2 uLean;varying vec2 vT;void main(){vT=aP.zw;"
            // uLean : la caisse penche (le bas reste sur la route)
            + "vec2 p=aP.xy*uQ.zw;p.x+=(aP.y+1.)*uQ.w*uLean.x;p.y+=(aP.y+1.)*uQ.w*uLean.y+aP.x*uQ.w*uLean.x*.35;gl_Position=vec4(p+uQ.xy,0.,1.);}";
    private static final String TEX_F = HEAD + "varying vec2 vT;uniform sampler2D uT;uniform vec4 uA;uniform vec3 uB;uniform vec4 uD;"
            + "void main(){vec4 c=mix(texture2D(uT,vT*uA.zw+uA.xy),texture2D(uT,vT*uA.zw+uB.xy),uB.z);vec3 g=c.rgb*uD.rgb;g=mix(g,vec3(.93,.95,.98)*c.a*uD.rgb,uD.a*smoothstep(.20,.11,vT.y));gl_FragColor=vec4(g,c.a);}";
    private static final String TEXT_F = HEAD + "varying vec2 vT;uniform sampler2D uT;uniform float uO;void main(){gl_FragColor=texture2D(uT,vT)*uO;}";
    private static final String BLOB_F = HEAD + "varying vec2 vT;uniform vec4 uCol;void main(){vec2 d=vT*2.-1.;float a=1.-dot(d,d);"
            + "a=clamp(a*1.5,0.,1.);gl_FragColor=vec4(uCol.rgb,uCol.a*a*a*(3.-2.*a));}";

    /** Un programme et l'adresse de ses réglages. */
    private static final class Prog {
        int id;
        final HashMap<String, Integer> u = new HashMap<>();
        private final int[] w = {-2, -2, -2, -2, -2};
        int uw(int i) { if (w[i] == -2) w[i] = GLES20.glGetUniformLocation(id, "uW[" + i + "]"); return w[i]; }
        int u(String n) {
            Integer i = u.get(n);
            if (i == null) { i = GLES20.glGetUniformLocation(id, n); u.put(n, i); }
            return i;
        }
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("puce graphique : " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static Prog prog(String v, String f, String... attrs) {
        Prog p = new Prog();
        p.id = GLES20.glCreateProgram();
        GLES20.glAttachShader(p.id, shader(GLES20.GL_VERTEX_SHADER, v));
        GLES20.glAttachShader(p.id, shader(GLES20.GL_FRAGMENT_SHADER, f));
        for (int i = 0; i < attrs.length; i++) GLES20.glBindAttribLocation(p.id, i, attrs[i]);
        GLES20.glLinkProgram(p.id);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p.id, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("puce graphique : " + GLES20.glGetProgramInfoLog(p.id));
        return p;
    }

    private Prog pGround, pLine, pVol, pShadow, pSky, pCar, pBlob, pText, pVolX, pSoft, pBeam, pRain, pSnow, pSkyX, pGlow, pFast;
    private int rainBuf;
    private static final int DROPS = 220;
    private int quadBuf, planeBuf, routeV, routeI, routeN;
    private int carTex;
    private boolean stencil;
    private int w = 1, h = 1;

    /** Nouvelle puce ou contexte perdu : tout est à renvoyer. */
    void init() {
        tiles.clear();
        empty.clear();
        uploading = null;
        lastIx = -1;
        carTex = 0;
        routeV = routeI = routeN = 0;
        routeNew = true;
        pGround = prog(GROUND_V, GROUND_F, "aP");
        pLine = prog(LINE_V, LINE_F, "aP", "aW", "aS");
        pVol = prog(VOL_V, VOL_F, "aP", "aC", "aN");
        pVolX = null; // préparés seulement s'ils servent
        pSoft = prog(FLAT_V, SOFT_F, "aP");
        pBeam = prog(FLAT_V, BEAM_F, "aP");
        pGlow = prog(GLOW_V, GLOW_F, "aP");
        pSkyX = pFast = null;
        arrowKey = new int[2];
        arrowOf = null;
        arrowN = 0;
        pRain = pSnow = null;
        pShadow = prog(SHADOW_V, SHADOW_F, "aP", "aC", "aN");
        pSky = prog(SKY_V, SKY_F, "aP");
        pCar = prog(TEX_V, TEX_F, "aP");
        pBlob = prog(TEX_V, BLOB_F, "aP");
        pText = prog(TEX_V, TEXT_F, "aP");
        texts.clear();
        signs.clear();
        int[] b = new int[5];
        GLES20.glGenBuffers(5, b, 0);
        quadBuf = b[0];
        planeBuf = b[1];
        routeV = b[2];
        routeI = b[3];
        rainBuf = b[4];
        java.util.Random rnd = new java.util.Random(3);
        float[] drops = new float[DROPS * 8];
        for (int i = 0; i < DROPS; i++) {
            float x = rnd.nextFloat() * 2 - 1, y = rnd.nextFloat(), sp = 0.7f + 0.6f * rnd.nextFloat();
            for (int e = 0; e < 2; e++) { drops[i * 8 + e * 4] = x; drops[i * 8 + e * 4 + 1] = y; drops[i * 8 + e * 4 + 2] = e; drops[i * 8 + e * 4 + 3] = sp; }
        }
        floats(rainBuf, drops);
        floats(quadBuf, new float[]{-1, -1, 0, 1, 1, -1, 1, 1, -1, 1, 0, 0, 1, 1, 1, 0});
        // grand sol : 4 sommets comme les autres zones (couleur 0)
        ByteBuffer p = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder());
        for (int[] c : new int[][]{{-1, -1}, {1, -1}, {-1, 1}, {1, 1}})
            p.putShort((short) (c[0] * 30000)).putShort((short) (c[1] * 30000)).putShort((short) 0).putShort((short) 0);
        put(planeBuf, p, false);
        int[] v = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_STENCIL_BITS, v, 0);
        stencil = v[0] >= 4;
        int e = GLES20.glGetError();
        if (e != 0) throw new IllegalStateException("puce graphique : erreur " + e);
    }

    /** Image de la voiture : texture déjà chargée (couleurs prémultipliées). */
    void carTexture(int id) { carTex = id; }

    void size(int w, int h) {
        this.w = Math.max(1, w);
        this.h = Math.max(1, h);
        GLES20.glViewport(0, 0, this.w, this.h);
    }

    private static void floats(int id, float[] f) {
        ByteBuffer b = ByteBuffer.allocateDirect(f.length * 4).order(ByteOrder.nativeOrder());
        FloatBuffer fb = b.asFloatBuffer();
        fb.put(f);
        put(id, b, false);
    }

    // ---------- Caméra ----------
    private final float[] m = new float[16];
    private double camHead = Double.NaN, camBack = 18.5, camHigh = 9.8, lastMs;
    private double fx, fy;
    private float horizon;
    private static final double FOV = 42;
    private double pitch, aimed, flyFrom = -1, restB, restH, drawnBack, drawnHigh;
    private volatile boolean fly;

    /** Nouveau trajet : montre le début du chemin vu d'en haut (voiture à l'arrêt ou presque). */
    void overview() { fly = true; }

    /** Caméra souple derrière la voiture : elle tourne un peu après elle, recule avec la vitesse. */
    private void camera(View v) {
        if (drawnBack != 0) { camBack = restB; camHigh = restH; }
        double dt = lastMs == 0 ? 0 : Math.max(0, Math.min(0.2, (v.timeMs - lastMs) / 1000));
        lastMs = v.timeMs;
        if (Double.isNaN(camHead) || Math.abs(Glide.wrap(v.head - camHead)) > 100) camHead = v.head;
        // elle regarde un peu là où la route part (jamais loin de la voiture)
        double hx = aheadXY[4], hy = aheadXY[5], aim = Math.hypot(hx, hy) < 12 ? 0 : Glide.wrap(Math.toDegrees(Math.atan2(hx, hy)) - v.head);
        aim = v.mps < 0.5 ? aimed : Math.max(-13, Math.min(13, aim * 0.38));
        aimed += (aim - aimed) * (1 - Math.exp(-dt * 1.6));
        double e = Glide.wrap(v.head + aimed - camHead);
        camHead = Glide.norm(camHead + e * (1 - Math.exp(-dt * 3.2)));
        // au plus 20° de retard : la voiture reste vue de derrière
        double lag = Glide.wrap(v.head - camHead);
        if (Math.abs(lag) > 20) camHead = Glide.norm(v.head - Math.signum(lag) * 20);
        double s = Math.min(1, v.mps / 33), near = v.turnM >= 0 && v.turnM < 160 ? 1 - v.turnM / 160 : 0;
        // plus haut à l'approche d'un virage de l'itinéraire : on voit mieux où il part
        double back = 18.5 + 14 * s, high = 9.8 + 7 * s + 5 * near;
        // départ d'un trajet : la caméra monte pour montrer le début du chemin, puis redescend derrière la voiture
        if (flyFrom < 0 && fly) { flyFrom = v.timeMs; fly = false; }
        double up = 0;
        if (flyFrom >= 0) {
            double q = (v.timeMs - flyFrom) / 5200;
            if (q >= 1 || q < 0) flyFrom = -1;
            else { up = q < 0.35 ? q / 0.35 : q < 0.55 ? 1 : (1 - q) / 0.45; up = up * up * (3 - 2 * up); }
        }
        double k = 1 - Math.exp(-dt * 1.2);
        camBack += (back - camBack) * k;
        camHigh += (high - camHigh) * k;
        double keepB = camBack, keepH = camHigh;
        camBack += 70 * up;
        camHigh += 125 * up;
        double c = Math.toRadians(camHead);
        fx = Math.sin(c);
        fy = Math.cos(c);
        double elev = Math.atan2(camHigh, camBack), t = Math.tan(Math.toRadians(FOV / 2));
        // la voiture reste au même endroit de l'écran : à 26 % du bas
        pitch = elev - Math.atan(0.50 * t);
        double cp = Math.cos(pitch), sp = Math.sin(pitch), n = 3, f = 2600;
        double[] r = {fy, -fx, 0}, u = {fx * sp, fy * sp, cp}, d = {fx * cp, fy * cp, -sp}, o = {-fx * camBack, -fy * camBack, camHigh};
        double a = t * w / h;
        // écran très large : on garde au moins la même hauteur de vue
        row(0, r, o, 1 / a);
        row(1, u, o, 1 / t);
        double A = (f + n) / (f - n), B = -2 * f * n / (f - n);
        for (int i = 0; i < 3; i++) { m[i * 4 + 2] = (float) (d[i] * A); m[i * 4 + 3] = (float) d[i]; }
        double od = o[0] * d[0] + o[1] * d[1] + o[2] * d[2];
        m[14] = (float) (-od * A + B);
        m[15] = (float) -od;
        horizon = (float) (Math.tan(pitch) / t);
        drawnBack = camBack;
        drawnHigh = camHigh;
        restB = keepB;
        restH = keepH;
    }

    private void row(int i, double[] a, double[] o, double k) {
        for (int j = 0; j < 3; j++) m[j * 4 + i] = (float) (a[j] * k);
        m[12 + i] = (float) (-(o[0] * a[0] + o[1] * a[1] + o[2] * a[2]) * k);
    }

    // ---------- Une image ----------
    /** Dessine. Renvoie faux s'il n'y a encore rien à montrer. */
    boolean frame() {
        View v = view;
        if (v == null) return false;
        camera(v);
        palette(v);
        look(v);
        choose(v, camHead);
        upload(v.timeMs);
        double ms = v.timeMs;
        float R = radius() * (1 - 0.72f * now[FOG_]) * (1 - 0.12f * now[RAIN]);
        cull(v, R);

        GLES20.glDepthMask(true);
        GLES20.glStencilMask(255);
        GLES20.glClearColor(sky[0], sky[1], sky[2], 1);
        GLES20.glClearStencil(0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT | (stencil ? GLES20.GL_STENCIL_BUFFER_BIT : 0));
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(false);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        tris = 0;

        Prog ps = effects > 1 && pSkyX != null ? pSkyX : pSky;
        use(ps, 1);
        GLES20.glUniform1f(ps.u("uH"), horizon);
        GLES20.glUniform3f(ps.u("uTop"), sky[3], sky[4], sky[5]);
        float glow = 0;
        if (now[DUSK] > 0 && !Double.isNaN(v.sunAz)) {
            double az = Math.toRadians(v.sunAz), el = Math.toRadians(Math.max(-1.5, v.sunEl)), q = 2000;
            if (project(Math.sin(az) * Math.cos(el) * q, Math.cos(az) * Math.cos(el) * q, Math.sin(el) * q + camHigh, prj)) glow = now[DUSK] * (1 - 0.8f * now[CLOUD]) * (1 - 0.5f * nightMix) * (v.sunEl < -1 ? 0.6f : 1);
        }
        float sx = prj[0], sy = prj[1], moon = 0;
        if (nightMix > 0.05f && !Double.isNaN(v.moonAz) && v.moonEl > -1) {
            double az = Math.toRadians(v.moonAz), el = Math.toRadians(v.moonEl), q = 2000;
            if (project(Math.sin(az) * Math.cos(el) * q, Math.cos(az) * Math.cos(el) * q, Math.sin(el) * q + camHigh, prj)) moon = nightMix * (1 - 0.92f * now[CLOUD]);
        }
        GLES20.glUniform4f(ps.u("uMoon"), prj[0], prj[1], moon, (float) (2 * v.moonLit - 1 + (v.moonLit > 0.97 ? 1 : 0.03)));
        GLES20.glUniform4f(ps.u("uSky"), (float) Math.toRadians(camHead), (float) (v.timeMs / 1000 % 3600), now[CLOUD], nightMix * (1 - now[DUSK]));
        GLES20.glUniform4f(ps.u("uSun"), sx, sy, glow, (float) w / h);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        // --- sol, prés, eau
        use(pGround, 1);
        common(pGround, R);
        GLES20.glUniform3fv(pGround.u("uPal"), 8, pal, 0);
        GLES20.glUniform3f(pGround.u("uTop"), sky[3], sky[4], sky[5]);
        GLES20.glUniform2f(pGround.u("uT"), (float) (v.timeMs / 1000 % 628.318), effects > 0 ? R : 0);
        GLES20.glUniform4f(pGround.u("uO"), 0, 0, R * 1.05f / 30000, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, planeBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_SHORT, false, 8, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (g.groundN == 0) continue;
            off(pGround, g);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, g.b[0]);
            GLES20.glVertexAttribPointer(0, 4, GLES20.GL_SHORT, false, 8, 0);
            elements(g.b[1], 0, g.groundN);
        }

        // --- routes : tous les bords, puis toutes les chaussées, puis les marquages ; les ponts par-dessus
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        use(pLine, 3);
        common(pLine, R);
        GLES20.glUniform3fv(pLine.u("uPal"), 8, pal, 24);
        GLES20.glUniform3f(pLine.u("uE"), (float) (-fx * camBack), (float) (-fy * camBack), (float) camHigh);
        GLES20.glUniform1f(pLine.u("uCut"), 0);
        lines(0, 0, false, false);
        if (effects > 0) { walks(1.75f, 12); walks(1.55f, 9); }
        lines(1, 0.22f, true, false);
        lines(1, 0, false, false);
        lines(0, 0, false, true);
        lines(2, 0, false, false);
        lines(3, 0.45f, true, false);
        lines(3, 0, false, false);
        lines(1, 0, false, true);

        boolean shadows = stencil && quality == 0;
        if (shadows) {
            GLES20.glEnable(GLES20.GL_STENCIL_TEST);
            GLES20.glStencilFunc(GLES20.GL_EQUAL, 0, 255);
            GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_INCR);
            use(pShadow, 3);
            common(pShadow, R);
            GLES20.glUniform2f(pShadow.u("uSh"), (float) (-sun[0] / 0.863 * sun[3]), (float) (-sun[1] / 0.863 * sun[3]));
            GLES20.glUniform4f(pShadow.u("uCol"), sky[9], sky[10], sky[11], (0.17f + 0.13f * nightMix) * (1 - 0.55f * now[CLOUD] * (1 - nightMix)));
            volumes(pShadow, ms, 0, R * 0.62f);
            GLES20.glDisable(GLES20.GL_STENCIL_TEST);
        }

        if (nightMix > 0.02f && effects > 0) { streetLight(R); beams(v); }
        if (effects > 0) wet(v);

        // --- itinéraire
        routeMesh(v);
        if (routeN > 0) { ribbon(v, 1f, R); arrow(v, R); }

        // --- volumes
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthFunc(GLES20.GL_LESS);
        GLES20.glDepthMask(true);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glEnable(GLES20.GL_CULL_FACE);
        Prog p = pVol;
        if (effects > 1) {
            if (pVolX == null) {
                try {
                    pVolX = prog(VOL_V.replace("#define FX 0", "#define FX 2"), VOL_F.replace("#define FX 0", "#define FX 2"), "aP", "aC", "aN");
                    pSnow = prog(RAIN_V, SNOW_F, "aP");
                    pRain = prog(RAIN_V, RAIN_F, "aP");
                    pFast = prog(FAST_V, RAIN_F, "aP");
                    pSkyX = prog(SKY_V, SKY_F.replace("#define FX 0", "#define FX 2"), "aP");
                } catch (RuntimeException e) {
                    // cette puce refuse les effets les plus poussés : la vue continue sans eux
                    CrashLog.soft("vue 3D (effets)", e);
                    pVolX = pSkyX = null;
                    effects = 1;
                }
            }
            if (pVolX != null) p = pVolX;
        }
        use(p, 3);
        common(p, R);
        GLES20.glUniform3fv(p.u("uPal"), 8, pal, 48);
        GLES20.glUniform3fv(p.u("uRoof"), 2, roof, 0);
        GLES20.glUniform3fv(p.u("uTint"), 4, TINT, 0);
        GLES20.glUniform3fv(p.u("uX"), 3, extra, 0);
        // une face claire, une face à l'ombre
        GLES20.glUniform4f(p.u("uS"), (float) sun[0], (float) sun[1], 0.50f, 1);
        GLES20.glUniform1f(p.u("uPx"), pixel() * 0.35f);
        GLES20.glUniform3f(p.u("uC"), (float) (-fx * camBack), (float) (-fy * camBack), (float) camHigh);
        for (int i = 0; i < 5; i++) GLES20.glUniform2f(p.uw(i), aheadXY[2 * i], aheadXY[2 * i + 1]);
        if (p == pVolX) {
            float n = nightMix;
            GLES20.glUniform4f(p.u("uWin"), 0.60f * (1 - n) + 0.13f * n, 0.68f * (1 - n) + 0.16f * n, 0.77f * (1 - n) + 0.22f * n, n * (1 - now[DEEP]));
            GLES20.glUniform3f(p.u("uLit"), 1f, 0.80f, 0.47f);
        }
        if (effects > 0) {
            // ce qui cache la route devant est mis de côté, puis dessiné par-dessus en transparence
            GLES20.glUniform1f(p.u("uG"), 0);
            volumes(p, ms, 0, Math.min(R, GHOST));
            GLES20.glUniform1f(p.u("uG"), -1);
            volumes(p, ms, GHOST, R);
            if (hiding()) {
                GLES20.glUniform1f(p.u("uG"), 1);
                GLES20.glColorMask(false, false, false, false);
                ghosts(p, ms);
                GLES20.glColorMask(true, true, true, true);
                GLES20.glEnable(GLES20.GL_BLEND);
                GLES20.glDepthFunc(GLES20.GL_LEQUAL);
                ghosts(p, ms);
                GLES20.glDepthFunc(GLES20.GL_LESS);
            }
        } else {
            GLES20.glUniform1f(p.u("uG"), -1);
            volumes(p, ms, 0, R);
        }
        GLES20.glDisable(GLES20.GL_CULL_FACE);
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glDepthMask(false);

        // --- itinéraire caché par un bâtiment : visible en transparence
        if (routeN > 0) {
            GLES20.glDepthFunc(GLES20.GL_GREATER);
            ribbon(v, 0.30f, R);
            GLES20.glDepthFunc(GLES20.GL_LESS);
        }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        goal(v);
        if (effects > 1) streaks(v);
        car(v);
        if (effects > 1) falling(v);
        if (text != null) signs(v);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        return true;
    }

    private static final float GHOST = 170; // cases où l'on cherche ce qui cache la route (m)

    // ---------- La route devant : cinq points que rien ne doit cacher ----------
    private static final double[] LOOK = {0, 15, 34, 60, 95};
    private final double[] aheadLat = new double[5], aheadLon = new double[5];
    private final float[] aheadXY = new float[10];
    private double lookMs;

    private void look(View v) {
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat)), dt = lookMs == 0 ? 1 : Math.max(0, (v.timeMs - lookMs) / 1000);
        lookMs = v.timeMs;
        double k = dt > 0.5 ? 1 : 1 - Math.exp(-dt * 6), hx = Math.sin(Math.toRadians(v.head)), hy = Math.cos(Math.toRadians(v.head));
        Near q = ahead;
        int at = -1;
        double bt = 0, best = 25;
        if (q != null) for (int i = 0; i + 1 < q.lat.length; i++) {
            double ax = (q.lon[i] - v.lon) * kx, ay = (q.lat[i] - v.lat) * World3D.KY, sx = (q.lon[i + 1] - q.lon[i]) * kx, sy = (q.lat[i + 1] - q.lat[i]) * World3D.KY, l2 = sx * sx + sy * sy;
            if (l2 < 1e-6) continue;
            double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), d = Math.hypot(ax + t * sx, ay + t * sy);
            if (d < best) { best = d; at = i; bt = t; }
        }
        double s = 0, x = 0, y = 0, px = 0, py = 0;
        int i = at;
        if (at >= 0) {
            px = (q.lon[at] + bt * (q.lon[at + 1] - q.lon[at]) - v.lon) * kx;
            py = (q.lat[at] + bt * (q.lat[at + 1] - q.lat[at]) - v.lat) * World3D.KY;
        }
        for (int n = 0; n < 5; n++) {
            if (at < 0) { x = hx * LOOK[n]; y = hy * LOOK[n]; }
            else {
                x = px;
                y = py;
                while (i + 1 < q.lat.length) {
                    double nx = (q.lon[i + 1] - v.lon) * kx, ny = (q.lat[i + 1] - v.lat) * World3D.KY, l = Math.hypot(nx - px, ny - py);
                    if (s + l >= LOOK[n]) { double t = l < 1e-6 ? 0 : (LOOK[n] - s) / l; x = px + t * (nx - px); y = py + t * (ny - py); break; }
                    s += l;
                    px = nx;
                    py = ny;
                    x = nx;
                    y = ny;
                    i++;
                }
            }
            double la = v.lat + y / World3D.KY, lo = v.lon + x / kx;
            aheadLat[n] += (la - aheadLat[n]) * k;
            aheadLon[n] += (lo - aheadLon[n]) * k;
            aheadXY[2 * n] = (float) ((aheadLon[n] - v.lon) * kx);
            aheadXY[2 * n + 1] = (float) ((aheadLat[n] - v.lat) * World3D.KY);
        }
    }

    // ---------- Phares, pluie, neige ----------
    private void flat(Prog p, View v, double x, double y, double hw, double hl, double fwd, double soft) {
        double a = Math.toRadians(v.head);
        use(p, 1);
        GLES20.glUniformMatrix4fv(p.u("uM"), 1, false, m, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glUniform4f(p.u("uQ"), (float) x, (float) y, (float) Math.sin(a), (float) Math.cos(a));
        GLES20.glUniform4f(p.u("uZ"), (float) hw, (float) hl, (float) fwd, (float) soft);
        GLES20.glUniform4f(p.u("uY"), (float) hw, (float) hl, (float) fwd, (float) soft);
    }

    /** Les phares éclairent la route devant (la nuit). */
    private void beams(View v) {
        flat(pBeam, v, 0, 0, 9, 19, 23, 1);
        GLES20.glUniform4f(pBeam.u("uCol"), 1f, 0.94f, 0.78f, 0.36f * nightMix);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
    }

    private void falling(View v) {
        float a = now[RAIN] * now[MOVE], b = now[SNOW] * now[MOVE];
        if (a <= 0 && b <= 0) return;
        boolean snow = b > a;
        Prog p = snow ? pSnow : pRain;
        if (p == null) return;
        use(p, 1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, rainBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glUniform1f(p.u("uT"), (float) (v.timeMs / 1000 % 600 * (snow ? 0.28 : 1.5)));
        GLES20.glUniform4f(p.u("uQ"), (float) Math.min(0.5, v.mps / 40), snow ? 0 : 0.075f, 0, h * 0.006f);
        if (nightMix > 0.5f) GLES20.glUniform4f(p.u("uCol"), 0.75f, 0.82f, 0.92f, snow ? 0.6f * b : 0.22f * a);
        else GLES20.glUniform4f(p.u("uCol"), snow ? 1f : 0.42f, snow ? 1f : 0.50f, snow ? 1f : 0.60f, snow ? 0.85f * b : 0.30f * a);
        if (!snow) GLES20.glLineWidth(Math.max(1, h / 480f));
        GLES20.glDrawArrays(snow ? GLES20.GL_POINTS : GLES20.GL_LINES, 0, 2 * (int) (DROPS * Math.min(1, 0.35 + 0.65 * Math.max(a, b))));
    }

    /** Cases visibles : dans le champ de la caméra et avant la fin de la brume. */
    private void cull(View v, float R) {
        draw.clear();
        double t = Math.tan(Math.toRadians(FOV / 2)) * Math.max(1, (double) w / h), ha = Math.atan(t);
        double cs = Math.cos(ha), sn = Math.sin(ha);
        for (GpuTile g : tiles.values()) {
            if (!g.ready) continue;
            double kx = World3D.kx(g.t.iy), tw = World3D.DLON * kx, th = World3D.DLAT * World3D.KY;
            g.ox = (float) ((g.t.ix * World3D.DLON - v.lon) * kx);
            g.oy = (float) ((g.t.iy * World3D.DLAT - v.lat) * World3D.KY);
            double cx = g.ox + tw / 2 + fx * camBack, cy = g.oy + th / 2 + fy * camBack, rad = 300;
            double a = cx * fx + cy * fy, b = Math.abs(cx * fy - cy * fx);
            double nx = Math.max(0, Math.max(g.ox, -(g.ox + tw))), ny = Math.max(0, Math.max(g.oy, -(g.oy + th)));
            g.dist = (float) Math.hypot(nx, ny);
            if (a < -rad || g.dist > R || b * cs - a * sn > rad) continue;
            draw.add(g);
        }
        // de près à loin : la puce évite de peindre ce qui est caché (tri simple, sans mémoire)
        for (int i = 1; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            int j = i - 1;
            while (j >= 0 && draw.get(j).dist > g.dist) { draw.set(j + 1, draw.get(j)); j--; }
            draw.set(j + 1, g);
        }
        drawn = draw.size();
    }

    private Prog cur;
    private int attrs;

    private void use(Prog p, int n) {
        cur = p;
        GLES20.glUseProgram(p.id);
        for (int i = 0; i < 3; i++) {
            if (i < n && i >= attrs) GLES20.glEnableVertexAttribArray(i);
            else if (i >= n && i < attrs) GLES20.glDisableVertexAttribArray(i);
        }
        attrs = n;
        GLES20.glUniform3f(p.u("uFog"), sky[0], sky[1], sky[2]);
    }

    private void common(Prog p, float R) {
        GLES20.glUniformMatrix4fv(p.u("uM"), 1, false, m, 0);
        GLES20.glUniform1f(p.u("uR"), R);
    }

    private void off(Prog p, GpuTile g) { GLES20.glUniform4f(p.u("uO"), g.ox, g.oy, World3D.UNIT, 0); }

    private void elements(int buf, int from, int to) {
        if (to <= from) return;
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, buf);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, to - from, GLES20.GL_UNSIGNED_SHORT, from * 2);
        tris += (to - from) / 3;
    }

    private float pixel() { return (float) (2 * Math.tan(Math.toRadians(FOV / 2)) / h); }

    /** Un groupe de lignes de toutes les cases visibles. */
    private void lines(int part, float extra, boolean edge, boolean marks) {
        GLES20.glUniform4f(pLine.u("uL"), extra, pixel(), 1, 0);
        GLES20.glUniform4f(pLine.u("uCol"), sky[6], sky[7], sky[8], edge ? 1 : 0);
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            int[] e = marks ? g.t.markEnd : g.t.lineEnd;
            int a = part == 0 ? 0 : e[part - 1], b = e[part];
            if (b <= a || (marks && g.dist > 330)) continue;
            off(pLine, g);
            linePointers(g.b[marks ? 4 : 2]);
            elements(g.b[marks ? 5 : 3], a, b);
        }
    }

    /** Trottoirs des rues de ville, sous les rues : bordure (extra[12]) puis surface (extra[9]). */
    private void walks(float wide, int col) {
        GLES20.glUniform4f(pLine.u("uL"), wide, pixel(), 1, 0);
        GLES20.glUniform4f(pLine.u("uCol"), extra[col], extra[col + 1], extra[col + 2], 1);
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (!g.t.town || g.dist > 420 || g.t.walkTo <= g.t.walkFrom) continue;
            off(pLine, g);
            linePointers(g.b[2]);
            elements(g.b[3], g.t.walkFrom, g.t.walkTo);
        }
    }

    /** Lumière des lampadaires, la nuit ; plus vive et plus large sur une route mouillée. */
    private void streetLight(float R) {
        float k = nightMix * (1 - 0.6f * now[DUSK]) * (1 - now[DEEP]);
        if (k < 0.03f) return;
        use(pGlow, 1);
        common(pGlow, R);
        GLES20.glUniform4f(pGlow.u("uCol"), 1f, 0.80f, 0.50f, (0.20f + 0.10f * now[RAIN]) * k);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (g.glowN == 0 || g.dist > 300) continue;
            off(pGlow, g);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, g.b[6]);
            GLES20.glVertexAttribPointer(0, 4, GLES20.GL_SHORT, false, 8, 0);
            elements(g.b[7], 0, g.glowN);
        }
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
    }

    /** Route mouillée : les feux arrière se reflètent derrière la voiture. */
    private void wet(View v) {
        float on = now[RAIN] * Math.max(0.45f * nightMix, now[BRAKE] * (0.45f + 0.55f * nightMix));
        if (on < 0.03f) return;
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
        double a = Math.toRadians(v.head), rx = Math.cos(a), ry = -Math.sin(a);
        for (int k = -1; k <= 1; k += 2) {
            flat(pSoft, v, rx * 0.8 * k, ry * 0.8 * k, 0.95, 3.1, -2.2, 0.95);
            GLES20.glUniform4f(pSoft.u("uCol"), 1f, 0.13f, 0.08f, 0.30f * on);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
    }

    private static void linePointers(int buf) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_SHORT, false, 16, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_SHORT, false, 16, 8);
        GLES20.glVertexAttribPointer(2, 2, GLES20.GL_BYTE, false, 16, 12);
    }

    /** Y a-t-il devant la route des bâtiments ou des arbres à rendre transparents ? (même calcul que la puce) */
    private boolean hiding() {
        boolean any = false;
        double cx = -fx * camBack, cy = -fy * camBack;
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            g.ghost = false;
            float[] q = g.t.solids;
            if (g.dist > GHOST || q == null) continue;
            for (int k = 0; k + 3 < q.length && !g.ghost; k += 4) {
                double ex = q[k] + g.ox - cx, ey = q[k + 1] + g.oy - cy, r = q[k + 2], h = q[k + 3];
                if (Math.abs(ex) > 140 + r || Math.abs(ey) > 140 + r || ex * fx + ey * fy < -r) continue;
                for (int n = 0; n < 5; n++) {
                    double dx = aheadXY[2 * n] - cx, dy = aheadXY[2 * n + 1] - cy, L = Math.hypot(dx, dy), a = (ex * dx + ey * dy) / L;
                    if (a < 0 || a > L + r * 0.3 || Math.abs(ex * dy - ey * dx) / L > r + 2.5 || h <= camHigh * (1 - (a + r * 0.6) / L)) continue;
                    g.ghost = any = true;
                    break;
                }
            }
        }
        return any;
    }

    private boolean onlyGhosts;

    private void ghosts(Prog p, double ms) {
        onlyGhosts = true;
        volumes(p, ms, 0, GHOST);
        onlyGhosts = false;
    }

    private void volumes(Prog p, double now, float minD, float maxD) {
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (onlyGhosts && !g.ghost) continue;
            if (g.dist > maxD || (minD > 0 && g.dist <= minD) || g.vv.length == 0) continue;
            // une case qui vient d'arriver pousse du sol en une demi-seconde
            float grow = (float) Math.max(0, Math.min(1, (now - g.bornMs) / 550));
            grow = 1 - (1 - grow) * (1 - grow);
            off(p, g);
            GLES20.glUniform4f(p.u("uK"), (float) fx, (float) fy, (float) camBack, grow);
            boolean far = g.dist > (quality >= 2 ? 90 : 260);
            for (int k = 0; k < g.vv.length; k++) {
                int n = g.vn[k];
                if (far && k == 0 && g.t.volFar > 0) n = g.t.volFar;
                else if (far && k > 0 && quality >= 2) continue;
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, g.vv[k]);
                GLES20.glVertexAttribPointer(0, 4, GLES20.GL_SHORT, false, 16, 0);
                GLES20.glVertexAttribPointer(1, 2, GLES20.GL_SHORT, false, 16, 8);
                GLES20.glVertexAttribPointer(2, 4, GLES20.GL_BYTE, true, 16, 12);
                elements(g.vi[k], 0, n);
            }
        }
    }

    // ---------- Itinéraire : seulement les 2,5 km devant la voiture ----------
    private static final float RUNIT = 0.1f;
    private double rLat, rLon, rFrom, rTo;
    private float[] rx, ry, rs;      // la ligne dessinée (m autour de rLat, rLon) et sa distance depuis son début
    private int rAt;                 // morceau de la ligne où est la voiture
    private double carS;             // distance de la voiture le long de la ligne dessinée

    /** La ligne que suit vraiment la voiture, dans sa bande (près d'elle) ; plus loin, l'itinéraire de la carte. */
    static final class Near { double[] lat, lon; }
    private volatile Near near;
    private volatile boolean nearNew;
    private final Object slideLock = new Object();
    private double slide;            // changement de bande : la ligne glisse d'une bande à l'autre (m, vers la droite)
    private double slideMs;

    /**
     * Ligne suivie par la voiture (ou null : hors de l'itinéraire). De n'importe quel fil.
     * @param jump changement de bande depuis la dernière fois (m, + = vers la droite)
     */
    void setNear(double[] lat, double[] lon, double jump) {
        Near q = null;
        if (lat != null && lat.length > 2) { q = new Near(); q.lat = lat; q.lon = lon; }
        synchronized (slideLock) { if (Math.abs(jump) < 12) slide -= jump; }
        near = q;
        nearNew = true;
    }

    private void routeMesh(View v) {
        RouteLine r = route;
        if (r == null || v.routeAlong < 0) { routeN = 0; if (r == null) routeNew = false; return; }
        double sl;
        synchronized (slideLock) {
            double dt = Math.max(0, Math.min(0.1, (v.timeMs - slideMs) / 1000));
            slideMs = v.timeMs;
            slide *= Math.exp(-dt / 0.35);
            if (Math.abs(slide) < 0.03) slide = 0;
            sl = slide;
        }
        double end = r.cum[r.cum.length - 1];
        boolean fresh = routeNew || nearNew || sl != 0 || lastSlide != 0;
        if (!fresh && v.routeAlong >= rFrom && (v.routeAlong < rTo - 1000 || rTo >= end)
                && Math.abs(v.lat - rLat) * World3D.KY < 2200) { follow(v); return; }
        routeNew = nearNew = false;
        lastSlide = sl;
        rLat = v.lat;
        rLon = v.lon;
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat));
        Near q = near;
        int n = 0, cap = Math.min(r.cum.length, 3000) + (q == null ? 0 : q.lat.length) + 2;
        float[] x = new float[cap], y = new float[cap];
        int i0 = 0;
        while (i0 + 2 < r.cum.length && r.cum[i0 + 1] < v.routeAlong - 60) i0++;
        rFrom = rTo = r.cum[i0];
        double off = 0;
        if (q != null) {
            for (int i = 0; i < q.lat.length; i++) {
                float px = (float) ((q.lon[i] - rLon) * kx), py = (float) ((q.lat[i] - rLat) * World3D.KY);
                if (n > 0 && Math.hypot(px - x[n - 1], py - y[n - 1]) < 0.4) continue;
                x[n] = px;
                y[n++] = py;
            }
            // où finit-elle sur l'itinéraire de la carte, et de combien est-elle décalée ?
            double ex = x[n - 1], ey = y[n - 1], best = 30;
            int at = -1;
            for (int i = i0; i + 1 < r.cum.length && r.cum[i] < v.routeAlong + 900; i++) {
                double ax = (r.lon[i] - rLon) * kx - ex, ay = (r.lat[i] - rLat) * World3D.KY - ey, bx = (r.lon[i + 1] - rLon) * kx - ex, by = (r.lat[i + 1] - rLat) * World3D.KY - ey;
                double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
                if (l2 < 1e-6) continue;
                double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), d = Math.hypot(ax + t * sx, ay + t * sy);
                if (d < best) { best = d; at = i; off = -((ax + t * sx) * sy - (ay + t * sy) * sx) / Math.sqrt(l2); }
            }
            if (at < 0) { n = 0; off = 0; } else i0 = at + 1;
        }
        int nearN = n;
        for (int i = i0; i < r.cum.length && n < cap; i++) {
            float px = (float) ((r.lon[i] - rLon) * kx), py = (float) ((r.lat[i] - rLat) * World3D.KY);
            if (r.cum[i] > v.routeAlong + 2500 || Math.abs(px) > 3200 || Math.abs(py) > 3200) break;
            rTo = r.cum[i];
            if (off != 0) { // même décalage que la bande où finit la ligne précédente
                int a = Math.max(0, i - 1), b = Math.min(r.cum.length - 1, i + 1);
                double dx = (r.lon[b] - r.lon[a]) * kx, dy = (r.lat[b] - r.lat[a]) * World3D.KY, l = Math.max(0.01, Math.hypot(dx, dy));
                px += (float) (dy / l * off);
                py -= (float) (dx / l * off);
            }
            if (n > 0 && Math.hypot(px - x[n - 1], py - y[n - 1]) < 0.4) continue;
            x[n] = px;
            y[n] = py;
            n++;
        }
        // près de la voiture : petits angles arrondis (un point tous les 3 m)
        int ne = Math.min(n, nearN + 1);
        boolean[] turn = new boolean[Math.max(0, ne)];
        double far2 = Math.pow(60, 2);
        for (int i = 4; i + 4 < ne; i++) { // vrai virage : garde sa forme
            double ux = x[i] - x[i - 4], uy = y[i] - y[i - 4], vx = x[i + 4] - x[i], vy = y[i + 4] - y[i];
            if (ux * vx + uy * vy < 0.86 * Math.hypot(ux, uy) * Math.hypot(vx, vy)) for (int c = i - 4; c <= i + 4; c++) turn[c] = true;
        }
        for (int k = 0; k < 24; k++) { // plus loin, les décalages de la carte s'étalent davantage
            float ax = x[0], ay = y[0];
            for (int i = 1; i + 1 < ne; i++) {
                float bx = x[i], by = y[i];
                if (k >= 4 && (turn[i] || bx * bx + by * by < far2)) { ax = bx; ay = by; continue; }
                x[i] = (ax + 2 * bx + x[i + 1]) / 4;
                y[i] = (ay + 2 * by + y[i + 1]) / 4;
                ax = bx;
                ay = by;
            }
        }
        routeN = 0;
        rx = null;
        if (n < 2) return;
        if (sl != 0) { // glisse vers la nouvelle bande
            float[] gx = x.clone(), gy = y.clone();
            for (int i = 0; i < n; i++) {
                int a = Math.max(0, i - 1), b = Math.min(n - 1, i + 1);
                double dx = gx[b] - gx[a], dy = gy[b] - gy[a], l = Math.max(0.01, Math.hypot(dx, dy));
                x[i] += (float) (dy / l * sl);
                y[i] -= (float) (dx / l * sl);
            }
        }
        float[][] sm = World3D.smooth(x, y, n); // mêmes courbes que les routes
        x = sm[0];
        y = sm[1];
        n = x.length;
        World3D.Mesh ms = new World3D.Mesh(16);
        // couleur selon la route : ville, route, autoroute (chaque morceau d'une couleur recouvre un peu le suivant)
        if (r.kind == null) World3D.ribbon(ms, x, y, n, 1.12f, World3D.L_ROUTE, false, true, 0, RUNIT);
        else {
            int from = 0, at = i0Kind(r, v);
            float len = 0, start = 0;
            double sum = 0;
            int cur = r.kind[at];
            double base = r.cum[at];
            for (int i = 1; i < n; i++) {
                sum += Math.hypot(x[i] - x[i - 1], y[i] - y[i - 1]);
                while (at + 1 < r.cum.length && r.cum[at + 1] < rNear + sum) at++;
                len = (float) sum;
                if (r.kind[at] != cur || i == n - 1) {
                    int m = i - from + 1;
                    World3D.ribbon(ms, java.util.Arrays.copyOfRange(x, from, i + 1), java.util.Arrays.copyOfRange(y, from, i + 1), m, 1.12f, 8 + cur, from > 0, i == n - 1, start, RUNIT);
                    cur = r.kind[at];
                    from = i;
                    start = len;
                }
            }
        }
        if (ms.nv > 65000) return;
        put(routeV, ms.vb(), false);
        put(routeI, ms.ib(), true);
        routeN = ms.ni;
        rx = x;
        ry = y;
        rs = new float[n];
        for (int i = 1; i < n; i++) { double l = Math.hypot(x[i] - x[i - 1], y[i] - y[i - 1]); rs[i] = rs[i - 1] + (l < 0.02 ? 0 : (float) l); }
        rAt = -1;
        carS = 0;
        follow(v);
    }
    private double lastSlide, rNear;     // rNear : où commence la ligne dessinée, sur l'itinéraire (m)

    /** Point de l'itinéraire où commence la ligne dessinée (elle part un peu derrière la voiture). */
    private int i0Kind(RouteLine r, View v) {
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat)), d = 0;
        Near q = near;
        if (q != null) { // longueur de la ligne derrière la voiture
            double best = 1e9, s = 0;
            for (int i = 0; i < q.lat.length; i++) {
                if (i > 0) s += Math.hypot((q.lon[i] - q.lon[i - 1]) * kx, (q.lat[i] - q.lat[i - 1]) * World3D.KY);
                double e = Math.hypot((q.lon[i] - v.lon) * kx, (q.lat[i] - v.lat) * World3D.KY);
                if (e < best) { best = e; d = s; }
            }
            rNear = v.routeAlong - d;
        } else rNear = rFrom;
        int i = 0;
        while (i + 2 < r.cum.length && r.cum[i + 1] < rNear) i++;
        return i;
    }

    /** Où est la voiture le long de la ligne dessinée ? (la ligne commence à elle) */
    private void follow(View v) {
        if (rx == null) return;
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat)), cx = (v.lon - rLon) * kx, cy = (v.lat - rLat) * World3D.KY, best = 40;
        int from = Math.max(0, rAt - 2), at = rAt;
        double lim = rs[from] + (rAt < 0 ? 500 : 60), s = carS;
        for (int i = from; i + 1 < rx.length && rs[i] < lim; i++) {
            double ax = rx[i] - cx, ay = ry[i] - cy, sx = rx[i + 1] - rx[i], sy = ry[i + 1] - ry[i], l2 = sx * sx + sy * sy;
            if (l2 < 1e-6) continue;
            double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), d = Math.hypot(ax + t * sx, ay + t * sy);
            if (d < best - 0.01) { best = d; at = i; s = rs[i] + t * (rs[i + 1] - rs[i]); }
        }
        rAt = at;
        carS = s;
    }

    private void ribbon(View v, float alpha, float R) {
        use(pLine, 3);
        common(pLine, alpha < 1 ? 300 : R * 1.15f); // caché : seulement près de la voiture
        GLES20.glUniform3fv(pLine.u("uPal"), 8, pal, 24);
        GLES20.glUniform3f(pLine.u("uE"), (float) (-fx * camBack), (float) (-fy * camBack), (float) camHigh);
        GLES20.glUniform1f(pLine.u("uCut"), 1);
        for (int i = 0; i < 3; i++) mix(kinds, i, KIND_DAY[i], KIND_NIGHT[i]);
        GLES20.glUniform3fv(pLine.u("uKind"), 3, kinds, 0);
        GLES20.glUniform4f(pLine.u("uCol"), 0, 0, 0, 0);
        GLES20.glUniform4f(pLine.u("uL"), 0, pixel(), alpha, (float) carS);
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat));
        GLES20.glUniform4f(pLine.u("uO"), (float) ((rLon - v.lon) * kx), (float) ((rLat - v.lat) * World3D.KY), RUNIT, 0);
        linePointers(routeV);
        elements(routeI, 0, routeN);
    }

    /** Itinéraire : ville (bleu), route (turquoise), autoroute (violet). */
    private static final int[] KIND_DAY = {0x2F6BFF, 0x0E9FB8, 0x6D4DF0}, KIND_NIGHT = {0x3F86FF, 0x1FB2C9, 0x8A6CFF};
    private final float[] kinds = new float[9];

    // ---------- Flèche au sol et arrivée ----------
    private double arrowAt = -1;
    private int arrowN;
    private int[] arrowKey = new int[2];

    /** Grande flèche blanche peinte sur l'itinéraire, à l'endroit exact du virage. */
    private void arrow(View v, float R) {
        float a = now[ARROW];
        if (a <= 0 || rx == null) return;
        // la ligne dessinée commence à rNear0 : le virage y est à carS + turnM
        double at = carS + v.turnM;
        if (v.turnM >= 0 && v.turnM < 170) {
            if (rx != arrowOf || Math.abs(at - arrowAt) > 1.5) {
                arrowOf = rx;
                arrowAt = at;
                float s0 = (float) (at - 13), s1 = (float) (at + 9);
                float[] x = new float[40], y = new float[40];
                int n = 0;
                for (float s = Math.max(0, s0); s <= s1 && n < 39; s += 1.1f) {
                    if (!onLine(s, prj)) break;
                    if (n == 0) { arrowX = prj[0]; arrowY = prj[1]; }
                    x[n] = prj[0] - arrowX;
                    y[n++] = prj[1] - arrowY;
                }
                World3D.Mesh ms = new World3D.Mesh(16);
                if (n > 8) {
                    World3D.ribbon(ms, x, y, n, 0.42f, World3D.L_MARK, true, false, 0, World3D.UNIT);
                    World3D.tip(ms, x[n - 1], y[n - 1], x[n - 1] - x[n - 3], y[n - 1] - y[n - 3], 1.15f, 2.6f, World3D.UNIT);
                    if (arrowKey[0] == 0) GLES20.glGenBuffers(2, arrowKey, 0);
                    put(arrowKey[0], ms.vb(), false);
                    put(arrowKey[1], ms.ib(), true);
                }
                arrowN = n > 8 ? ms.ni : 0;
            }
        }
        if (arrowN == 0) return;
        use(pLine, 3);
        common(pLine, R * 1.15f);
        GLES20.glUniform1f(pLine.u("uCut"), 0);
        GLES20.glUniform4f(pLine.u("uCol"), 1, 1, 1, 1);
        GLES20.glUniform4f(pLine.u("uL"), 0, pixel(), 0.95f * a, 0);
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat));
        GLES20.glUniform4f(pLine.u("uO"), (float) ((rLon - v.lon) * kx) + arrowX, (float) ((rLat - v.lat) * World3D.KY) + arrowY, World3D.UNIT, 0);
        linePointers(arrowKey[0]);
        elements(arrowKey[1], 0, arrowN);
    }

    private float[] arrowOf;
    private float arrowX, arrowY;     // origine de la flèche

    private boolean onLine(float s, float[] out) {
        if (rx == null || s < 0 || s > rs[rs.length - 1]) return false;
        int lo = 0, hi = rs.length - 2;
        while (lo < hi) { int q = (lo + hi + 1) >>> 1; if (rs[q] <= s) lo = q; else hi = q - 1; }
        float l = rs[lo + 1] - rs[lo], t = l < 1e-5f ? 0 : (s - rs[lo]) / l;
        out[0] = rx[lo] + t * (rx[lo + 1] - rx[lo]);
        out[1] = ry[lo] + t * (ry[lo + 1] - ry[lo]);
        return true;
    }

    /** Arrivée : un cercle de lumière au sol et un faisceau vertical, visibles de loin. */
    private void goal(View v) {
        Dest d = dest;
        if (d == null) return;
        RouteLine r = route;
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat));
        // au bout de l'itinéraire (sur la route), pas au milieu d'un bâtiment
        double la = r == null ? d.lat : r.lat[r.lat.length - 1], lo = r == null ? d.lon : r.lon[r.lon.length - 1];
        double x = (lo - v.lon) * kx, y = (la - v.lat) * World3D.KY, far = Math.hypot(x, y);
        if (far > 900) return;
        float beat = (float) (0.5 + 0.5 * Math.sin(v.timeMs / 420.0));
        float a = (float) Math.min(1, (900 - far) / 250);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        for (int i = 0; i < 2; i++) {
            double s = i == 0 ? 7.5 + 1.5 * beat : 4;
            flat(pSoft, v, x, y, s, s, 0, s);
            GLES20.glUniform4f(pSoft.u("uCol"), 0.90f, 0.28f, 0.30f, (i == 0 ? 0.45f : 0.75f) * a);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        if (!project(x, y, 0, prj)) return;
        float px = prj[0], py = prj[1], w0 = Math.max(0.006f, 1.6f / prj[2]);
        if (!project(x, y, 38, prj)) return;
        use(pBlob, 1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glUniform4f(pBlob.u("uQ"), px, (py + prj[1]) / 2, w0 * h / w * 2, (prj[1] - py) / 2);
        GLES20.glUniform4f(pBlob.u("uCol"), 0.95f, 0.35f, 0.36f, (0.42f + 0.16f * beat) * a);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    /** Traînées de vitesse, très légères, sur les bords de l'image (plus de 90 km/h). */
    private void streaks(View v) {
        float a = now[FAST] * now[MOVE];
        if (a <= 0 || pRain == null || pFast == null) return;
        use(pFast, 1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, rainBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glUniform1f(pFast.u("uT"), (float) (v.timeMs / 1000 % 600 * 0.9));
        GLES20.glUniform1f(pFast.u("uH"), horizon);
        float c = 1 - 0.35f * (1 - nightMix);
        GLES20.glUniform4f(pFast.u("uCol"), c, c, 1, (0.16f + 0.06f * (1 - nightMix)) * a);
        GLES20.glDrawArrays(GLES20.GL_LINES, 0, 2 * 70);
    }

    // ---------- La voiture ----------
    private void car(View v) {
        // taille à l'écran de 1 m à la distance de la voiture (un peu agrandie : elle doit se voir d'un coup d'œil)
        double dist = Math.hypot(camBack, camHigh), t = Math.tan(Math.toRadians(FOV / 2));
        double depth = camBack * Math.cos(pitch) + camHigh * Math.sin(pitch);
        double my = 1.32 / (depth * t), mx = my * h / w;
        double y = -(camHigh * Math.cos(pitch) - camBack * Math.sin(pitch)) / (depth * t);
        // ombre : douce et posée sous la voiture, plus une ombre portée du côté opposé au soleil (le jour)
        flat(pSoft, v, 0, 0, 1.45, 2.75, 1.7, 0.6);
        GLES20.glUniform4f(pSoft.u("uCol"), 0, 0, 0, 0.42f + 0.2f * nightMix);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        float day = (1 - nightMix) * (1 - 0.7f * now[CLOUD]);
        if (day > 0.05f) {
            flat(pSoft, v, -sun[0] * sun[3] * 1.25, -sun[1] * sun[3] * 1.25, 1.35, 2.6, 1.8, 0.45);
            GLES20.glUniform4f(pSoft.u("uCol"), sky[9], sky[10], sky[11], 0.26f * day);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        if (carTex == 0) return;
        // image selon l'angle entre la voiture et la caméra (33 vues, une tous les 1,25°), en fondu entre deux voisines
        double lag = Math.max(-19.9, Math.min(19.9, Glide.wrap(v.head - camHead)));
        double k = (20 - lag) / 1.25;
        int a = Math.max(0, Math.min(31, (int) k));
        float cw = 336 / 1024f, ch = 184 / 2048f;
        use(pCar, 1);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, carTex);
        GLES20.glUniform1i(pCar.u("uT"), 0);
        GLES20.glUniform4f(pCar.u("uA"), a % 3 * cw, a / 3 * ch, cw, ch);
        int b = a + 1;
        double mixK = Math.max(0, Math.min(1, k - a));
        float dim = 1 - 0.24f * nightMix;
        float gold = now[DUSK] * (1 - 0.7f * now[CLOUD]); // carrosserie dorée au coucher du soleil, neige sur le toit
        GLES20.glUniform4f(pCar.u("uD"), dim * (1 + 0.05f * gold), dim * (1 - 0.05f * gold), (1 - 0.18f * nightMix) * (1 - 0.16f * gold), 0.85f * now[SNOW]);
        lean(v);
        GLES20.glUniform2f(pCar.u("uLean"), (float) leanX, (float) leanY);
        GLES20.glUniform3f(pCar.u("uB"), b % 3 * cw, b / 3 * ch, (float) mixK);
        // 1 m = 91 pixels de l'image ; le centre de la voiture est au pixel (168, 161)
        double hw = 168 / 91.0 * mx, hh = 92 / 91.0 * my;
        GLES20.glUniform4f(pCar.u("uQ"), 0, (float) (y + (161 - 92) / 92.0 * hh), (float) hw, (float) hh);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        lamps(k, y + (161 - 92) / 92.0 * hh, hw, hh);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
    }

    private double leanX, leanY, leanHead = Double.NaN, leanV, leanMs;

    /** La voiture penche un peu vers l'extérieur du virage, et se tasse au freinage. */
    private void lean(View v) {
        double dt = (v.timeMs - leanMs) / 1000;
        leanMs = v.timeMs;
        if (Double.isNaN(leanHead) || dt <= 0 || dt > 0.3) { leanHead = v.head; leanV = v.mps; return; }
        double side = Math.toRadians(Glide.wrap(v.head - leanHead) / dt) * v.mps, push = (v.mps - leanV) / dt, k = 1 - Math.exp(-dt * 3.5);
        leanHead = v.head;
        leanV = v.mps;
        leanX += (Math.max(-0.05, Math.min(0.05, -side * 0.013)) - leanX) * k;
        leanY += (Math.max(-0.02, Math.min(0.02, push * 0.006)) - leanY) * k;
    }

    /** Place des feux arrière dans l'image de la voiture (pixels), pour les vues 0, 8, 16, 24 et 32. */
    private static final float[][] LAMP = {{62, 98, 173, 104}, {74, 98, 204, 103}, {100, 103, 233, 103}, {130, 103, 262, 99}, {164, 105, 283, 98}};

    /** Clignotant avant un virage de l'itinéraire (effet visuel : ce n'est pas celui de la vraie voiture). */
    private void indicator(double k, double cy, double hw, double hh, int i) {
        double q = Math.max(0, Math.min(3.999, k / 8));
        float[] a = LAMP[(int) q], b = LAMP[(int) q + 1];
        float t = (float) (q - (int) q);
        double px = a[2 * i] + t * (b[2 * i] - a[2 * i]) + (i == 0 ? -9 : 9), py = a[2 * i + 1] + t * (b[2 * i + 1] - a[2 * i + 1]);
        use(pBlob, 1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        for (int g = 0; g < 2; g++) {
            double r = g == 0 ? 34 : 13;
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, g == 0 ? GLES20.GL_ONE : GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUniform4f(pBlob.u("uQ"), (float) ((px - 168) / 168 * hw), (float) (cy - (py - 92) / 92 * hh), (float) (r * 1.15 / 168 * hw), (float) (r * 0.9 / 92 * hh));
            GLES20.glUniform4f(pBlob.u("uCol"), 1f, 0.62f, 0.08f, g == 0 ? 0.6f : 1f);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
    }

    /** Feux arrière : faibles la nuit, vifs quand la voiture freine. */
    private void lamps(double k, double cy, double hw, double hh) {
        View vv = view;
        if (vv != null && vv.blink != 0 && vv.timeMs % 700 < 380) indicator(k, cy, hw, hh, vv.blink > 0 ? 1 : 0);
        float on = Math.max(0.30f * nightMix, now[BRAKE]);
        if (on < 0.02f) return;
        double q = Math.max(0, Math.min(3.999, k / 8));
        float[] a = LAMP[(int) q], b = LAMP[(int) q + 1];
        float t = (float) (q - (int) q);
        use(pBlob, 1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
        for (int i = 0; i < 2; i++) {
            double px = a[2 * i] + t * (b[2 * i] - a[2 * i]), py = a[2 * i + 1] + t * (b[2 * i + 1] - a[2 * i + 1]);
            for (int g = 0; g < 2; g++) { // halo, puis cœur
                double r = g == 0 ? 30 + 12 * now[BRAKE] : 13;
                GLES20.glUniform4f(pBlob.u("uQ"), (float) ((px - 168) / 168 * hw), (float) (cy - (py - 92) / 92 * hh), (float) (r * 1.15 / 168 * hw), (float) (r * 0.85 / 92 * hh));
                if (g == 0) GLES20.glUniform4f(pBlob.u("uCol"), 1f, 0.10f, 0.05f, 0.55f * on);
                else GLES20.glUniform4f(pBlob.u("uCol"), 1f, 0.32f, 0.22f, 0.95f * on);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            }
        }
    }

    // ---------- Noms des rues voisines, comme de petits panneaux ----------
    private static final class Tex { int id, w, h; long used; }
    private static final class Sign { String name; float x, y, z, alpha, cost; double wx, wy; boolean want, dest; int kind; Tex tex; float sx, sy; }
    private final HashMap<String, Tex> texts = new HashMap<>();
    private final ArrayList<Sign> signs = new ArrayList<>();
    private final ArrayList<Sign> cand = new ArrayList<>();
    private final float[] prj = new float[3];
    private double signMs;
    private long useCount;
    private static final int MAX_SIGNS = 5;

    private void signs(View v) {
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat));
        double dt = Math.max(0, Math.min(0.1, (v.timeMs - signFrameMs) / 1000));
        signFrameMs = v.timeMs;
        if (v.timeMs - signMs > 450 || v.timeMs < signMs) { signMs = v.timeMs; pickSigns(v, kx); }
        boolean made = false;
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
        use(pText, 1);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniform1i(pText.u("uT"), 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        for (int i = signs.size() - 1; i >= 0; i--) {
            Sign s = signs.get(i);
            if (s.tex == null) {
                if (made) continue; // une image de texte au plus par image dessinée
                String key = (s.dest ? "d" : v.night ? "n" : "j") + s.kind + s.name;
                s.tex = texts.get(key);
                if (s.tex == null) {
                    made = true;
                    int[] sz = new int[2];
                    Tex t = new Tex();
                    t.id = text.make(s.name, (s.dest ? T_DEST : v.night ? T_NIGHT : T_DAY) | s.kind << 4, sz);
                    t.w = sz[0];
                    t.h = sz[1];
                    trim();
                    texts.put(key, t);
                    s.tex = t;
                }
            }
            s.tex.used = ++useCount;
            boolean on = project((s.wx - v.lon) * kx, (s.wy - v.lat) * World3D.KY, s.z, prj);
            boolean show = s.want && on;
            s.alpha = show ? Math.min(1, s.alpha + (float) (dt * 3.5)) : s.alpha - (float) (dt * 4.5);
            if (s.alpha <= 0 && !s.want) { signs.remove(i); continue; }
            if (!on || s.alpha <= 0) continue;
            // un peu plus petits au loin
            float k = Math.max(0.72f, Math.min(1f, 90f / prj[2] + 0.35f)) * (s.dest ? 1.1f : 1f);
            float hw = s.tex.w * k / w, hh = s.tex.h * k / h;
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, s.tex.id);
            GLES20.glUniform4f(pText.u("uQ"), prj[0], prj[1] + hh, hw, hh);
            GLES20.glUniform1f(pText.u("uO"), Math.min(1, s.alpha) * (s.dest ? 1f : 0.94f));
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        }
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
    }

    private double signFrameMs;

    /** Garde au plus 24 textes en mémoire : le moins récemment vu laisse sa place. */
    private void trim() {
        if (texts.size() < 24) return;
        String old = null;
        long min = Long.MAX_VALUE;
        for (HashMap.Entry<String, Tex> e : texts.entrySet()) {
            boolean inUse = false;
            for (int i = 0; i < signs.size(); i++) if (signs.get(i).tex == e.getValue()) inUse = true;
            if (!inUse && e.getValue().used < min) { min = e.getValue().used; old = e.getKey(); }
        }
        if (old != null) GLES20.glDeleteTextures(1, new int[]{texts.remove(old).id}, 0);
    }

    /** Parkings, stations, bornes, hôpitaux et monuments : P, pompe... avec leur nom ou leur nombre de places. */
    volatile boolean showPlaces = true;

    private void spots(View v, GpuTile g) {
        if (!showPlaces) return;
        for (int j = 0; j < g.t.spots.size(); j++) {
            World3D.Spot p = g.t.spots.get(j);
            double x = g.ox + p.x, y = g.oy + p.y, a = x * fx + y * fy, lat = Math.abs(x * fy - y * fx);
            if (a < 16 || a > 280 || lat > 25 + a * 0.5 || (p.flags & Places.PRIVATE) != 0) continue;
            String name = spotName(p);
            if (name == null) continue;
            Sign s = null;
            float cost = (float) (a + lat * 1.2) - 45;
            for (int q = 0; q < cand.size(); q++) if (cand.get(q).kind == p.kind && cand.get(q).name.equals(name)) s = cand.get(q);
            if (s != null && s.cost <= cost) continue;
            if (s == null) { s = new Sign(); cand.add(s); }
            s.name = name;
            s.kind = p.kind;
            s.cost = cost;
            s.wx = v.lon + x / kxOf(v);
            s.wy = v.lat + y / World3D.KY;
            s.z = p.kind >= Places.CHURCH ? 14 : 4;
        }
    }

    private static double kxOf(View v) { return 111320.0 * Math.cos(Math.toRadians(v.lat)); }

    static String spotName(World3D.Spot p) {
        String n = p.name.trim();
        switch (p.kind) {
            case Places.PARKING:
                if (n.length() > 20) n = n.substring(0, 19).trim() + "…"; // le nombre de places reste visible
                return (n.isEmpty() ? (p.flags & Places.UNDER) != 0 ? "Souterrain" : (p.flags & Places.LEVELS) != 0 ? "À étages" : "" : n)
                    + (p.count > 0 ? (n.isEmpty() && (p.flags & 6) == 0 ? "" : " · ") + p.count + " places" : "");
            case Places.FUEL: return n.isEmpty() ? "Carburant" : n;
            case Places.CHARGE: return n.isEmpty() ? "Recharge" : n;
            case Places.HOSPITAL: return n.isEmpty() ? "Hôpital" : n;
            case Places.TOWER: case Places.SIGHT: return n.isEmpty() ? null : n;
            default: return null;
        }
    }

    /** Choisit les noms utiles : rues qu'on va croiser, proches de l'axe de la route, sans se chevaucher. */
    private void pickSigns(View v, double kx) {
        cand.clear();
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (g.dist > 330) continue;
            spots(v, g);
            for (int j = 0; j < g.t.labels.size(); j++) {
                World3D.Label l = g.t.labels.get(j);
                if (v.street.startsWith(l.name)) continue;
                double x = g.ox + l.x, y = g.oy + l.y;
                double lat = x * fy - y * fx, dl = l.dx * fy - l.dy * fx; // à droite de l'axe, et variation le long de la rue
                double half = l.len / 2 - 4, want = Math.max(-26, Math.min(26, lat)), t = Math.abs(dl) < 0.05 ? 0 : (want - lat) / dl;
                t = Math.max(-half, Math.min(half, t));
                x += l.dx * t;
                y += l.dy * t;
                double a = x * fx + y * fy;
                lat = x * fy - y * fx;
                if (a < 22 || a > 300 || Math.abs(lat) > 20 + a * 0.45) continue;
                Sign s = null;
                for (int q = 0; q < cand.size(); q++) if (cand.get(q).kind == 0 && cand.get(q).name.equals(l.name)) s = cand.get(q);
                float cost = (float) (a + Math.abs(lat) * 1.2 + l.cls * 9);
                if (s != null && s.cost <= cost) continue;
                if (s == null) { s = new Sign(); cand.add(s); }
                s.name = l.name;
                s.cost = cost;
                s.wx = v.lon + x / kx;
                s.wy = v.lat + y / World3D.KY;
                s.z = 2.5f;
            }
        }
        Dest d = dest;
        if (d != null) {
            double x = (d.lon - v.lon) * kx, y = (d.lat - v.lat) * World3D.KY;
            if (Math.hypot(x, y) < 600) {
                Sign s = new Sign();
                s.name = d.name;
                s.dest = true;
                s.cost = -1000;
                s.wx = d.lon;
                s.wy = d.lat;
                s.z = 6;
                cand.add(s);
            }
        }
        for (int i = 0; i < signs.size(); i++) signs.get(i).want = false;
        java.util.Collections.sort(cand, BY_COST);
        int kept = 0, useful = 0;
        for (int i = 0; i < cand.size() && kept < MAX_SIGNS + 2; i++) {
            Sign c = cand.get(i);
            if (c.kind > 0 ? useful >= 3 : kept - useful >= MAX_SIGNS) continue; // au plus 3 lieux et 5 rues
            // déjà affiché : il garde sa place (il ne saute pas d'un coin de rue à l'autre)
            Sign old = null;
            for (int j = 0; j < signs.size(); j++) if (signs.get(j).name.equals(c.name) && signs.get(j).dest == c.dest && signs.get(j).kind == c.kind) old = signs.get(j);
            if (old != null) {
                double x = (old.wx - v.lon) * kx, y = (old.wy - v.lat) * World3D.KY;
                if (x * fx + y * fy > 14) { c.wx = old.wx; c.wy = old.wy; } else old = null;
            }
            if (!project((c.wx - v.lon) * kx, (c.wy - v.lat) * World3D.KY, c.z, prj)) continue;
            c.sx = prj[0];
            c.sy = prj[1];
            // demi-largeurs en part d'écran : le texte garde sa taille, l'écran est plus ou moins large
            float as = Math.max(0.6f, (float) w / h), half = (0.052f + Math.min(30, c.name.length()) * 0.0122f) / as;
            if (Math.abs(c.sx) + half > 0.98f || c.sy > (c.kind > 0 ? 0.70 : 0.62)) continue;
            if (c.sy > 0.40 && c.sx - half < -1 + 0.98f / as) continue;                    // vitesse et limitation
            if (v.turnM >= 0 && c.sy > 0.50 && Math.abs(c.sx) - half < 0.68f / as) continue;   // bandeau de navigation
            if (c.sy < -0.70 && (c.sx - half < -1 + 1.2f / as || c.sx + half > 1 - 0.95f / as)) continue; // boutons du bas
            if (Math.abs(c.sx) - half < 0.25f / as && c.sy < -0.12) continue;             // jamais sur la voiture
            boolean free = true;
            for (int j = 0; j < i && free; j++) {
                Sign o = cand.get(j);
                if (o.want && Math.abs(o.sx - c.sx) < half + (0.052f + Math.min(30, o.name.length()) * 0.0122f) / as && Math.abs(o.sy - c.sy) < 0.11) free = false;
            }
            if (!free) continue;
            c.want = true;
            kept++;
            if (c.kind > 0) useful++;
            if (old != null) old.want = true;
            else signs.add(c);
        }
    }

    private static final java.util.Comparator<Sign> BY_COST = new java.util.Comparator<Sign>() {
        @Override public int compare(Sign a, Sign b) { return Float.compare(a.cost, b.cost); }
    };

    /** Plus rien ne bouge à l'écran, à part la voiture : l'animation peut s'arrêter avec elle. */
    boolean calm() {
        View v = view;
        if (v == null || !settled()) return false;
        if (v.timeMs - lastBorn < 700 || Math.abs(Glide.wrap(v.head - camHead)) > 0.05) return false;
        if (nightMix != (v.night ? 1 : 0) || settling || v.blink != 0 || flyFrom >= 0 || fly) return false;
        for (int i = 0; i < signs.size(); i++) if (signs.get(i).want != signs.get(i).alpha >= 1) return false;
        return true;
    }

    private volatile double lastBorn;

    /** Point du sol (m, est et nord de la voiture) et hauteur → position à l'écran (−1 à 1) et distance. */
    boolean project(double x, double y, double z, float[] out) {
        double cw = m[3] * x + m[7] * y + m[11] * z + m[15];
        if (cw < 4) return false;
        out[0] = (float) ((m[0] * x + m[4] * y + m[8] * z + m[12]) / cw);
        out[1] = (float) ((m[1] * x + m[5] * y + m[9] * z + m[13]) / cw);
        out[2] = (float) cw;
        return true;
    }
}
