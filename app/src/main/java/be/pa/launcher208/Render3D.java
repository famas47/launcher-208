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
    }

    /** Itinéraire à dessiner. */
    static final class RouteLine { double[] lat, lon, cum; }

    volatile View view;
    private volatile RouteLine route;
    private volatile boolean routeNew;
    private volatile World3D world;
    private final Object worldLock = new Object();
    volatile String error = "";

    /** Itinéraire (ou aucun si null). Peut être appelé de n'importe quel fil. */
    void setRoute(double[] lat, double[] lon, double[] cum) {
        RouteLine r = null;
        if (lat != null && lat.length > 1) { r = new RouteLine(); r.lat = lat; r.lon = lon; r.cum = cum; }
        route = r;
        near = null;
        routeNew = true;
    }

    /** Fabrique l'image d'un texte (fil de dessin) : numéro de texture, et sa taille en pixels d'écran dans size. */
    interface TextMaker { int make(String text, int style, int[] size); }
    static final int T_DAY = 0, T_NIGHT = 1, T_DEST = 2;
    TextMaker text;
    private volatile Dest dest;
    private static final class Dest { double lat, lon; String name; }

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
        final int[] b = new int[6];         // sol, lignes, marquages : sommets puis numéros
        int[] vv = new int[0], vi = new int[0], vn = new int[0];
        int step, sent;                     // prochain tampon à envoyer, et ce qui en est déjà parti (octets)
        boolean ready;
        double bornMs = -1;
        float ox, oy, dist;                 // position du coin par rapport à la voiture, distance
        boolean seen;
        int groundN;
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
        GLES20.glDeleteBuffers(6, g.b, 0);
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
            GLES20.glGenBuffers(6, g.b, 0);
            int n = t.volV.size();
            g.vv = new int[n];
            g.vi = new int[n];
            g.vn = new int[n];
            if (n > 0) { GLES20.glGenBuffers(n, g.vv, 0); GLES20.glGenBuffers(n, g.vi, 0); }
            for (int i = 0; i < n; i++) g.vn[i] = t.volI.get(i).capacity() / 2;
            g.groundN = t.groundN;
            tiles.put(t.key, g);
            uploading = g;
        }
        // un petit morceau par image : jamais d'image en retard parce qu'un gros quartier arrive
        GpuTile g = uploading;
        World3D.Tile t = g.t;
        int budget = UPLOAD_MAX, n = 6 + 2 * g.vv.length;
        while (budget > 0 && g.step < n) {
            int s = g.step;
            boolean index = (s & 1) == 1;
            ByteBuffer b;
            int id;
            if (s < 6) {
                b = s == 0 ? t.groundV : s == 1 ? t.groundI : s == 2 ? t.lineV : s == 3 ? t.lineI : s == 4 ? t.markV : t.markI;
                id = g.b[s];
            } else {
                int i = (s - 6) / 2;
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
            t.groundV = t.groundI = t.lineV = t.lineI = t.markV = t.markI = null;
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
            0xE9EBEE, 0xE3EADB, 0xD0E2C3, 0xB5D0A6, 0xA9CDEB, 0xEFE6CF, 0, 0,
            0xF4F5F6, 0xC9CED6, 0x8A9099, 0xA9CDEB, 0xFFFFFF, 0x2F6BFF, 0xDADDE2, 0xBCC2CC,
            0xE9E6E1, 0xA3C596, 0x93BC84, 0x6B7077, 0xFBFAF8, 0xB9D6AC, 0xAFD19F, 0x7B8087};
    private static final int[] NIGHT = {
            0x232831, 0x232C2C, 0x24352D, 0x20342B, 0x16304A, 0x2A2A26, 0, 0,
            0x2C313A, 0x3F4755, 0x79818E, 0x16304A, 0xB9C2CF, 0x3F86FF, 0x2B303A, 0x434B59,
            0x39404E, 0x274536, 0x2B4D3B, 0x596070, 0x4B5464, 0x31553F, 0x355F47, 0x6B7486};
    // brume (horizon), haut du ciel, bord des routes, ombre
    private static final int[] DAY2 = {0xE6EDF5, 0x8FBCE9, 0xAEB5C0, 0x3B4A63};
    private static final int[] NIGHT2 = {0x1B2432, 0x090D16, 0x555F70, 0x000000};
    private final float[] pal = new float[72], sky = new float[12];
    private float nightMix = -1;

    private void palette(boolean night) {
        float to = night ? 1 : 0;
        if (nightMix == to) return;
        nightMix = nightMix < 0 ? to : to > nightMix ? Math.min(1, nightMix + 0.04f) : Math.max(0, nightMix - 0.04f);
        for (int i = 0; i < 24; i++) mix(pal, i, DAY[i], NIGHT[i]);
        for (int i = 0; i < 4; i++) mix(sky, i, DAY2[i], NIGHT2[i]);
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
            + "varying vec3 vC;varying vec2 vP;void main(){vec2 p=aP.xy*uO.z+uO.xy;vP=p/uR;vC=uPal[int(aP.z+.5)];gl_Position=uM*vec4(p,0.,1.);}";
    private static final String GROUND_F = HEAD + FOG + "varying vec3 vC;varying vec2 vP;"
            + "void main(){gl_FragColor=vec4(mix(vC,uFog,fog(vP)),1.);}";

    // Lignes : largeur au moins d'un pixel (en s'effaçant plutôt qu'en clignotant), bords lissés
    private static final String LINE_V = "attribute vec4 aP;attribute vec2 aW;attribute vec2 aS;uniform mat4 uM;uniform vec4 uO;"
            + "uniform vec4 uL;uniform vec3 uE;uniform float uR;uniform vec3 uPal[8];uniform vec4 uCol;"
            + "varying vec3 vC;varying vec2 vP;varying vec3 vD;varying float vA;"
            + "void main(){vec2 c=aP.xy*uO.z+uO.xy;vec4 q=uM*vec4(c,0.,1.);vec2 e=c-uE.xy;float d=length(e)+.01;"
            + "vec2 n=aP.zw/8192.;float px=max(q.w,1.)*uL.y*(1.+abs(dot(n,e))/d*(min(d/uE.z,14.)-1.));"
            + "float hw=aW.x*.01+uL.x;float h=max(hw,px*.55);vA=min(hw/h,1.)*uL.z;float o=h+px*.7;"
            + "vec2 p=c+n*o;vD=vec3(aS.x*o/px,h/px,(aW.y*.1-uL.w)*.1);vP=p/uR;"
            + "vC=mix(uPal[int(aS.y+.5)],uCol.rgb,uCol.a);gl_Position=uM*vec4(p,0.,1.);}";
    private static final String LINE_F = HEAD + FOG + "varying vec3 vC;varying vec2 vP;varying vec3 vD;varying float vA;uniform float uCut;"
            + "void main(){float a=clamp(vD.y-abs(vD.x)+.5,0.,1.)*vA;float f=fog(vP);if(uCut>.5){a*=clamp(vD.z*4.,0.,1.)*(1.-f);f=0.;}"
            + "gl_FragColor=vec4(mix(vC,uFog,f),a);}";

    // Volumes. uK : direction de la caméra (x, y), recul, pousse des nouvelles cases.
    private static final String VOL_HEAD = "attribute vec4 aP;attribute vec2 aC;attribute vec4 aN;uniform mat4 uM;uniform vec4 uO;uniform vec4 uK;"
            + "uniform float uR;\n"
            // ce qui se trouverait entre la caméra et la voiture s'aplatit en douceur
            + "float low(vec2 c){float a=dot(c,uK.xy),b=abs(dot(c,vec2(uK.y,-uK.x)));"
            + "return mix(.06,1.,max(smoothstep(9.,24.,b),smoothstep(6.,26.,a)));}\n";
    private static final String VOL_V = VOL_HEAD + "uniform vec3 uPal[8];uniform vec3 uFog;uniform vec4 uS;varying vec3 vC;varying vec4 vW;"
            + "void main(){vec2 p=aP.xy*uO.z+uO.xy;vec2 c=aC*uO.z+uO.xy;float lo=low(c);float z=aP.z*uO.z*uK.w*lo;if(aP.w>1.5)p=c+(p-c)*lo;"
            + "vec3 n=aN.xyz;float l=max(dot(n,uS.xyz),0.);float top=step(.9,n.z);int k=int(aP.w+.5);"
            + "vec3 b=mix(uPal[k],uPal[k+4],max(top,step(1.5,aP.w)*step(aP.w,2.5)*max(n.z,0.)));"
            // pied des murs un peu plus sombre : les bâtiments sont posés, pas flottants
            + "float sh=.74+.26*l+.07*min(aP.z*uO.z*.12,1.);b*=mix(vec3(sh*.97,sh*.985,sh*1.02),vec3(1.),top);"
            + "float d=clamp((length(p)/uR-.42)*1.95,0.,1.);vC=b;d=d*d*(3.-2.*d);"
            // étages : une ligne discrète tous les 3 m, seulement de près (vW : hauteur, force, brume)
            + "float q=length(p-vec2(-uK.x,-uK.y)*uK.z);vW=vec4(aP.z*uO.z/3.,(1.-top)*step(aP.w,.5)*clamp(1.6-q/90.,0.,1.),d,q);gl_Position=uM*vec4(p,z,1.);}";
    private static final String VOL_F = HEAD + "varying vec3 vC;varying vec4 vW;uniform vec3 uFog;uniform float uPx;"
            + "void main(){vec3 c=vC;float e=.045+vW.w*uPx,f=fract(vW.x);"
            + "c*=1.-.07*vW.y*(1.-smoothstep(e*.4,e*1.4,abs(f-.5)));gl_FragColor=vec4(mix(c,uFog,vW.z),1.);}";
    // Ombre : le même bâtiment, couché sur le sol dans la direction du soleil
    private static final String SHADOW_V = VOL_HEAD + "uniform vec2 uSh;varying vec2 vP;"
            + "void main(){vec2 p=aP.xy*uO.z+uO.xy;vec2 c=aC*uO.z+uO.xy;float lo=low(c);float z=aP.z*uO.z*uK.w*lo;if(aP.w>1.5)p=c+(p-c)*lo;p+=uSh*z;vP=p/uR;gl_Position=uM*vec4(p,0.,1.);}";
    private static final String SHADOW_F = HEAD + FOG + "varying vec2 vP;uniform vec4 uCol;"
            + "void main(){gl_FragColor=vec4(uCol.rgb,uCol.a*(1.-fog(vP)));}";

    private static final String SKY_V = "attribute vec2 aP;uniform float uH;varying float vY;void main(){vY=(aP.y-uH);gl_Position=vec4(aP,0.,1.);}";
    private static final String SKY_F = HEAD + "varying float vY;uniform vec3 uFog;uniform vec3 uTop;"
            + "void main(){float t=clamp((vY-.02)*1.5,0.,1.);gl_FragColor=vec4(mix(uFog,uTop,t*(2.-t)),1.);}";

    private static final String TEX_V = "attribute vec4 aP;uniform vec4 uQ;varying vec2 vT;void main(){vT=aP.zw;gl_Position=vec4(aP.xy*uQ.zw+uQ.xy,0.,1.);}";
    private static final String TEX_F = HEAD + "varying vec2 vT;uniform sampler2D uT;uniform vec4 uA;uniform vec3 uB;"
            + "void main(){vec4 c=mix(texture2D(uT,vT*uA.zw+uA.xy),texture2D(uT,vT*uA.zw+uB.xy),uB.z);gl_FragColor=c;}";
    private static final String TEXT_F = HEAD + "varying vec2 vT;uniform sampler2D uT;uniform float uO;void main(){gl_FragColor=texture2D(uT,vT)*uO;}";
    private static final String BLOB_F = HEAD + "varying vec2 vT;uniform vec4 uCol;void main(){vec2 d=vT*2.-1.;float a=1.-dot(d,d);"
            + "a=clamp(a*1.5,0.,1.);gl_FragColor=vec4(uCol.rgb,uCol.a*a*a*(3.-2.*a));}";

    /** Un programme et l'adresse de ses réglages. */
    private static final class Prog {
        int id;
        final HashMap<String, Integer> u = new HashMap<>();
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

    private Prog pGround, pLine, pVol, pShadow, pSky, pCar, pBlob, pText;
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
        pShadow = prog(SHADOW_V, SHADOW_F, "aP", "aC", "aN");
        pSky = prog(SKY_V, SKY_F, "aP");
        pCar = prog(TEX_V, TEX_F, "aP");
        pBlob = prog(TEX_V, BLOB_F, "aP");
        pText = prog(TEX_V, TEXT_F, "aP");
        texts.clear();
        signs.clear();
        int[] b = new int[4];
        GLES20.glGenBuffers(4, b, 0);
        quadBuf = b[0];
        planeBuf = b[1];
        routeV = b[2];
        routeI = b[3];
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
    private double pitch;

    /** Caméra souple derrière la voiture : elle tourne un peu après elle, recule avec la vitesse. */
    private void camera(View v) {
        double dt = lastMs == 0 ? 0 : Math.max(0, Math.min(0.2, (v.timeMs - lastMs) / 1000));
        lastMs = v.timeMs;
        if (Double.isNaN(camHead) || Math.abs(Glide.wrap(v.head - camHead)) > 100) camHead = v.head;
        double e = Glide.wrap(v.head - camHead);
        camHead = Glide.norm(camHead + e * (1 - Math.exp(-dt * 3.2)));
        // au plus 20° de retard : la voiture reste vue de derrière
        double lag = Glide.wrap(v.head - camHead);
        if (Math.abs(lag) > 20) camHead = Glide.norm(v.head - Math.signum(lag) * 20);
        double s = Math.min(1, v.mps / 33), near = v.turnM >= 0 && v.turnM < 160 ? 1 - v.turnM / 160 : 0;
        // plus haut à l'approche d'un virage de l'itinéraire : on voit mieux où il part
        double back = 18.5 + 14 * s, high = 9.8 + 7 * s + 5 * near;
        double k = 1 - Math.exp(-dt * 1.2);
        camBack += (back - camBack) * k;
        camHigh += (high - camHigh) * k;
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
        palette(v.night);
        choose(v, camHead);
        upload(v.timeMs);
        double now = v.timeMs;
        float R = radius();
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

        use(pSky, 1);
        GLES20.glUniform1f(pSky.u("uH"), horizon);
        GLES20.glUniform3f(pSky.u("uTop"), sky[3], sky[4], sky[5]);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        // --- sol, prés, eau
        use(pGround, 1);
        common(pGround, R);
        GLES20.glUniform3fv(pGround.u("uPal"), 8, pal, 0);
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
            GLES20.glUniform2f(pShadow.u("uSh"), SX, SY);
            GLES20.glUniform4f(pShadow.u("uCol"), sky[9], sky[10], sky[11], 0.17f + 0.13f * nightMix);
            volumes(pShadow, now, R * 0.62f);
            GLES20.glDisable(GLES20.GL_STENCIL_TEST);
        }

        // --- itinéraire
        routeMesh(v);
        if (routeN > 0) ribbon(v, 1f, R);

        // --- volumes
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthFunc(GLES20.GL_LESS);
        GLES20.glDepthMask(true);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glEnable(GLES20.GL_CULL_FACE);
        use(pVol, 3);
        common(pVol, R);
        GLES20.glUniform3fv(pVol.u("uPal"), 8, pal, 48);
        // soleil au sud-ouest, bas : une face claire, une face à l'ombre
        GLES20.glUniform4f(pVol.u("uS"), -0.62f, -0.60f, 0.50f, 1);
        GLES20.glUniform1f(pVol.u("uPx"), pixel() * 0.35f);
        volumes(pVol, now, R);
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
        car(v);
        if (text != null) signs(v);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        return true;
    }

    private static final float SX = 0.62f, SY = 0.60f; // ombre vers le nord-est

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

    private static void linePointers(int buf) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_SHORT, false, 16, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_SHORT, false, 16, 8);
        GLES20.glVertexAttribPointer(2, 2, GLES20.GL_BYTE, false, 16, 12);
    }

    private void volumes(Prog p, double now, float maxD) {
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (g.dist > maxD || g.vv.length == 0) continue;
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
        World3D.ribbon(ms, x, y, n, 1.12f, World3D.L_ROUTE, false, true, 0, RUNIT);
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
    private double lastSlide;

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
        GLES20.glUniform4f(pLine.u("uCol"), 0, 0, 0, 0);
        GLES20.glUniform4f(pLine.u("uL"), 0, pixel(), alpha, (float) carS);
        double kx = 111320.0 * Math.cos(Math.toRadians(v.lat));
        GLES20.glUniform4f(pLine.u("uO"), (float) ((rLon - v.lon) * kx), (float) ((rLat - v.lat) * World3D.KY), RUNIT, 0);
        linePointers(routeV);
        elements(routeI, 0, routeN);
    }

    // ---------- La voiture ----------
    private void car(View v) {
        // taille à l'écran de 1 m à la distance de la voiture (un peu agrandie : elle doit se voir d'un coup d'œil)
        double dist = Math.hypot(camBack, camHigh), t = Math.tan(Math.toRadians(FOV / 2));
        double depth = camBack * Math.cos(pitch) + camHigh * Math.sin(pitch);
        double my = 1.32 / (depth * t), mx = my * h / w;
        double y = -(camHigh * Math.cos(pitch) - camBack * Math.sin(pitch)) / (depth * t);
        // ombre douce sous la voiture
        use(pBlob, 1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadBuf);
        GLES20.glVertexAttribPointer(0, 4, GLES20.GL_FLOAT, false, 16, 0);
        GLES20.glUniform4f(pBlob.u("uQ"), 0, (float) y, (float) (1.12 * mx), (float) (2.1 * my * camHigh / dist));
        GLES20.glUniform4f(pBlob.u("uCol"), 0, 0, 0, 0.34f + 0.2f * nightMix);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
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
        GLES20.glUniform3f(pCar.u("uB"), b % 3 * cw, b / 3 * ch, (float) mixK);
        // 1 m = 91 pixels de l'image ; le centre de la voiture est au pixel (168, 161)
        double hw = 168 / 91.0 * mx, hh = 92 / 91.0 * my;
        GLES20.glUniform4f(pCar.u("uQ"), 0, (float) (y + (161 - 92) / 92.0 * hh), (float) hw, (float) hh);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
    }

    // ---------- Noms des rues voisines, comme de petits panneaux ----------
    private static final class Tex { int id, w, h; long used; }
    private static final class Sign { String name; float x, y, z, alpha, cost; double wx, wy; boolean want, dest; Tex tex; float sx, sy; }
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
                String key = (s.dest ? "d" : v.night ? "n" : "j") + s.name;
                s.tex = texts.get(key);
                if (s.tex == null) {
                    made = true;
                    int[] sz = new int[2];
                    Tex t = new Tex();
                    t.id = text.make(s.name, s.dest ? T_DEST : v.night ? T_NIGHT : T_DAY, sz);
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

    /** Choisit les noms utiles : rues qu'on va croiser, proches de l'axe de la route, sans se chevaucher. */
    private void pickSigns(View v, double kx) {
        cand.clear();
        for (int i = 0; i < draw.size(); i++) {
            GpuTile g = draw.get(i);
            if (g.dist > 330) continue;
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
                for (int q = 0; q < cand.size(); q++) if (cand.get(q).name.equals(l.name)) s = cand.get(q);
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
        int kept = 0;
        for (int i = 0; i < cand.size() && kept < MAX_SIGNS; i++) {
            Sign c = cand.get(i);
            // déjà affiché : il garde sa place (il ne saute pas d'un coin de rue à l'autre)
            Sign old = null;
            for (int j = 0; j < signs.size(); j++) if (signs.get(j).name.equals(c.name) && signs.get(j).dest == c.dest) old = signs.get(j);
            if (old != null) {
                double x = (old.wx - v.lon) * kx, y = (old.wy - v.lat) * World3D.KY;
                if (x * fx + y * fy > 14) { c.wx = old.wx; c.wy = old.wy; } else old = null;
            }
            if (!project((c.wx - v.lon) * kx, (c.wy - v.lat) * World3D.KY, c.z, prj)) continue;
            c.sx = prj[0];
            c.sy = prj[1];
            // demi-largeurs en part d'écran : le texte garde sa taille, l'écran est plus ou moins large
            float as = Math.max(0.6f, (float) w / h), half = (0.052f + Math.min(30, c.name.length()) * 0.0122f) / as;
            if (Math.abs(c.sx) + half > 0.98f || c.sy > 0.62) continue;
            if (c.sy > 0.40 && c.sx - half < -1 + 0.98f / as) continue;                    // vitesse et limitation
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
        if (nightMix != (v.night ? 1 : 0)) return false;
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
