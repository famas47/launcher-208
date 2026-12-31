package be.pa.launcher208;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.widget.FrameLayout;

import org.mapsforge.core.model.LatLong;
import org.mapsforge.core.model.MapPosition;
import org.mapsforge.core.model.Rotation;
import org.mapsforge.core.model.Tag;
import org.mapsforge.core.model.Tile;
import org.mapsforge.core.util.MercatorProjection;
import org.mapsforge.core.util.Parameters;
import org.mapsforge.map.android.graphics.AndroidGraphicFactory;
import org.mapsforge.map.android.rendertheme.AssetsRenderTheme;
import org.mapsforge.map.android.util.AndroidUtil;
import org.mapsforge.map.android.view.MapView;
import org.mapsforge.map.datastore.MapReadResult;
import org.mapsforge.map.datastore.Way;
import org.mapsforge.map.layer.cache.InMemoryTileCache;
import org.mapsforge.map.layer.cache.TileCache;
import org.mapsforge.map.layer.labels.ThreadedLabelLayer;
import org.mapsforge.map.layer.overlay.FixedPixelCircle;
import org.mapsforge.map.layer.renderer.TileRendererLayer;
import org.mapsforge.map.model.MapViewPosition;
import org.mapsforge.map.reader.MapFile;

import java.io.File;
import java.util.Locale;

/**
 * Minimap hors ligne (carte OpenStreetMap de Belgique, dessinée sur l'autoradio).
 * Créée seulement quand le mode conduite s'affiche, détruite ensuite : rien ne tourne en dehors.
 *
 * Trois vues : 3D (inclinée, tourne avec la voiture, façon Tesla), à plat qui tourne, ou nord en haut.
 *
 * Pour que la voiture avance en continu, sans à-coups :
 * - chaque position GPS est collée sur la route (RoadSnap), et entre deux positions la voiture continue
 *   le long de cette route à la vitesse mesurée ; les écarts sont rattrapés en douceur (Glide) ;
 * - l'écran est mis à jour à chaque image (60 fois par seconde), au rythme exact de l'écran ;
 * - à chaque image, la carte déjà dessinée est seulement déplacée et tournée par la carte graphique
 *   (presque aucun travail). Elle n'est redessinée que de temps en temps (quand elle a glissé de quelques
 *   pixels ou tourné de quelques degrés), sur un point exact de la grille des pixels, pour ne jamais
 *   trembler d'un demi-pixel.
 */
final class MiniMap {
    static final int VIEW_3D = 0, VIEW_FLAT = 1, VIEW_NORTH = 2, VIEW_REAL = 3;
    static final String[] VIEW_NAMES = {"3D", "À plat", "Nord en haut"};
    /** Glissement (pixels) et rotation (degrés) faits par la carte graphique avant de redessiner la carte. */
    static final float MAX_SHIFT_PX = 16f, MAX_TURN = 4f;

    /** Carte en couleurs de nuit (réglage « Couleurs de la carte » : auto = comme le reste de l'écran). */
    static boolean night() {
        int c = P.mapColors();
        return c == 1 ? false : c == 2 ? true : Pal.night;
    }

    static int bg(boolean night) { return night ? 0xFF25282E : 0xFFEEF0F2; }

    /** Appelé à chaque image avec le cap affiché (pour faire tourner la boussole). */
    interface HeadingListener { void onHeading(float degrees); }

    private int view = VIEW_NORTH;
    private HeadingListener headingListener;
    private static boolean graphicsReady;
    private MapView mv;
    private Drive3D three;      // vue 3D réelle (à la place de mv)
    private final RouteCut cut3d = new RouteCut();
    private TileCache cache;
    private MapFile mapFile;
    private boolean attached; // vrai quand la carte est confiée à la vue (elle la fermera)
    private volatile boolean destroyed;
    String error = "";
    static volatile String lastError = ""; // pour le mode test

    // Fil de la carte : lecture des routes (collage, nom de rue), jamais sur le fil de l'écran
    private HandlerThread thread;
    private Handler bgH;
    private MapFile readFile;   // utilisé seulement sur ce fil
    private RoadSnap snap;      // utilisé seulement sur ce fil
    private final Object pendingLock = new Object();
    private Fix pending;        // dernière position en attente (on ne garde que la plus récente)

    // Mouvement affiché. Gardé d'une carte à l'autre : si l'écran de conduite est quitté puis rouvert
    // (par exemple après CarPlay), la voiture continue son mouvement au lieu de repartir de la position GPS.
    private static Glide shared;
    private volatile Glide glide = new Glide();
    private boolean animating;
    private long lastFrameNs;

    // Carte posée (dessinée) : point exact de la grille des pixels, rotation et zoom
    private boolean anchored;
    private double ax, ay, aRot;
    private byte aZoom;

    private double lastLookLat, lastLookLon;
    private volatile boolean looking;
    private volatile String snapName = "";
    private volatile long snapNameAt;
    private byte followZoom;
    private RouteLayer routeLine;
    private FixedPixelCircle destDot;
    private volatile int routeVersion = -1;

    // Mesures (mode test et tests automatiques)
    private int frames, slowFrames, redraws, fixes, snapped;
    private long statStart;
    private static volatile MiniMap live;     // carte affichée en ce moment
    private static volatile String lastStats = "";

    /** Position, cap et moment (ms) de ce qui est affiché (tests automatiques), ou null sans carte. */
    static double[] displayed() {
        MiniMap m = live;
        double[] d = new double[5];
        // lu d'un seul coup : en vue 3D, le mouvement avance sur un autre fil
        return m != null && m.glide.read(d) ? new double[]{d[0], d[1], d[2], d[4]} : null;
    }

    /** État du suivi de la voiture (mode test). */
    static String glideDebug() {
        MiniMap m = live;
        return m == null ? "pas de carte" : m.glide.debug();
    }

    /** Mesures de la carte affichée (ou de la dernière), pour le mode test. */
    static String statsNow() {
        MiniMap m = live;
        return m != null ? m.stats() : lastStats;
    }

    static File file(Context c) {
        File dir = c.getExternalFilesDir(null);
        if (dir == null) dir = c.getFilesDir();
        return new File(dir, "belgium.map");
    }

    /** Erreur volontaire « dans la carte » (tests du mode sans échec seulement). */
    static void testCrash() { throw new IllegalStateException("Plantage volontaire de la carte (test)"); }

    /** Carte utilisable : téléchargée, et pas mise en pause par le mode sans échec. */
    static boolean available(Context c) {
        return downloaded(c) && !CrashLog.mapPaused();
    }

    static boolean downloaded(Context c) {
        File f = file(c);
        return f.exists() && f.length() > 1000000L;
    }

    /** Conteneur qui empêche de déplacer la carte au doigt (elle suit la voiture). */
    static final class Frame extends FrameLayout {
        Frame(Context c) { super(c); }
        @Override public boolean onInterceptTouchEvent(MotionEvent ev) { return true; }
        @Override public boolean onTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) performClick();
            return true;
        }
    }

    /** Crée la vue carte (nord en haut), ou renvoie null si la carte n'est pas téléchargée ou illisible. */
    MapView create(Context c) { return create(c, VIEW_NORTH, Pal.night); }

    /** Crée la vue carte, ou renvoie null si la carte n'est pas téléchargée ou illisible. */
    MapView create(Context c, int view, boolean night) {
        this.view = view;
        if (!available(c)) { error = "carte non téléchargée"; return null; }
        try {
            if (!graphicsReady) {
                AndroidGraphicFactory.createInstance(App.I);
                // Par défaut, Mapsforge dessine avec un fil par cœur du processeur + 1 (9 sur un autoradio à 8 cœurs) :
                // 2 suffisent pour une minimap, et l'écran garde tout le processeur dont il a besoin.
                Parameters.NUMBER_OF_THREADS = 2;
                graphicsReady = true;
            }
            mv = new MapView(c);
            mv.setClickable(false);
            mv.getMapScaleBar().setVisible(false);
            mv.setBuiltInZoomControls(false);
            mv.getModel().displayModel.setBackgroundColor(bg(night));
            boolean rotating = view != VIEW_NORTH;
            // Tuiles gardées en mémoire seulement : rien n'est écrit sur la mémoire de l'autoradio
            // (moins de travail pendant la conduite, et rien à effacer en sortant du mode conduite).
            int minCache = AndroidUtil.getMinimumCacheSize(c, mv.getModel().displayModel.getTileSize(),
                    mv.getModel().frameBufferModel.getOverdrawFactor(), 1f);
            // carte qui tourne : la zone dessinée est plus grande (diagonale), il faut plus de tuiles en mémoire
            cache = new InMemoryTileCache(rotating ? Math.max(minCache, 120) : minCache);
            mapFile = new MapFile(file(c), "fr");
            // Carte qui tourne : les noms de rues sont dessinés à part, pour rester toujours à l'endroit
            TileRendererLayer layer = new TileRendererLayer(cache, mapFile, mv.getModel().mapViewPosition,
                    false, !rotating, rotating, AndroidGraphicFactory.INSTANCE);
            layer.setXmlRenderTheme(new AssetsRenderTheme(c.getAssets(), "map/", night ? "theme-nuit.xml" : "theme.xml"));
            mv.getLayerManager().getLayers().add(layer);
            // itinéraire de la navigation (sous les noms de rue) et point d'arrivée
            routeLine = new RouteLayer(paint(night ? 0xF04C9BFF : 0xE82F7BF6, U.f(9), true), AndroidGraphicFactory.INSTANCE);
            mv.getLayerManager().getLayers().add(routeLine);
            if (rotating) {
                mv.getLayerManager().getLayers().add(new ThreadedLabelLayer(AndroidGraphicFactory.INSTANCE, layer.getLabelStore()));
                // La zone dessinée est un carré de la taille de la diagonale (elle couvre toutes les rotations) ;
                // une petite marge en plus pour le glissement fait par la carte graphique entre deux dessins.
                mv.getModel().frameBufferModel.setOverdrawFactor(1.06);
            } else {
                mv.getModel().frameBufferModel.setOverdrawFactor(1.15);
            }
            attached = true;
            mv.setZoomLevelMin((byte) 12);
            mv.setZoomLevelMax((byte) 18);
            mv.getModel().mapViewPosition.setZoomLevel((byte) 16);
            startGlide();
            LocationTracker loc = App.I.loc;
            mv.getModel().mapViewPosition.setCenter(new LatLong(glide.lat(), glide.lon()));
            // itinéraire après le mouvement : la ligne part tout de suite de la voiture (rien derrière elle,
            // même quand la carte est recréée en cours de route)
            syncRoute();
            startThread();
            loc.addFix(fixListener);
            statStart = System.nanoTime();
            live = this;
            error = "";
            lastError = "";
            return mv;
        } catch (Throwable t) {
            error = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " : " + t.getMessage());
            lastError = error;
            destroy();
            return null;
        }
    }

    /** Vue 3D réelle utilisable : choisie, téléchargée, et la carte n'est pas en pause (mode sans échec). */
    static boolean real3d(Context c) { return P.view3d() && P.mapView() == VIEW_3D && Data3D.available(c) && !CrashLog.mapPaused(); }

    /** Crée la vue 3D réelle, ou renvoie null si elle est impossible ici. */
    Drive3D create3d(Context c, Drive3D.Listener l) {
        view = VIEW_REAL;
        try {
            three = new Drive3D(c, l, source);
            startGlide();
            routeVersion = -1;
            syncRoute();
            startThread();
            App.I.loc.addFix(fixListener);
            statStart = System.nanoTime();
            live = this;
            error = "";
            startAnimation();
            return three;
        } catch (Throwable t) {
            error = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " : " + t.getMessage());
            lastError = error;
            CrashLog.soft("vue 3D (création)", t);
            destroy();
            return null;
        }
    }

    private boolean on() { return (mv != null || three != null) && !destroyed; }

    /** Reprend le mouvement en cours, ou part de la dernière position connue. */
    private void startGlide() {
        LocationTracker loc = App.I.loc;
        double lat = loc.lat != 0 ? loc.lat : P.lat(), lon = loc.lon != 0 ? loc.lon : P.lon();
        double nowMs = System.nanoTime() / 1e6;
        if (shared != null && shared.ready() && nowMs - shared.time() < 15000) {
            glide = shared; // mouvement en cours : on continue
        } else {
            glide = new Glide();
            shared = glide;
            // point de départ : la dernière position connue (la voiture s'y pose sans animation)
            glide.onFix(nowMs, lat, lon, 0, true, loc.bearing, true, null, null);
        }
    }

    /** Le mouvement de la vue 3D, calculé sur son fil de dessin, au rythme de l'écran. */
    private final Drive3D.Source source = new Drive3D.Source() {
        private final double[] now = new double[5];
        private double lastMs, skyMs = -1e9;

        @Override public boolean advance(double ms, Render3D.View v) {
            Glide g = glide;
            if (destroyed || g == null) return false;
            frames++;
            if (lastMs != 0 && ms - lastMs > 25 && ms - lastMs < 400) slowFrames++;
            lastMs = ms;
            boolean busy = g.step(ms);
            if (!g.read(now)) return false;
            v.lat = now[0];
            v.lon = now[1];
            v.head = now[2];
            v.mps = now[3];
            v.timeMs = now[4];
            v.night = night();
            String st = App.I.loc.street;
            v.street = st == null ? "" : st;
            if (ms - skyMs > 10000 || ms < skyMs) { skyMs = ms; sky(v); }
            // feux stop : la voiture ralentit nettement (ils restent allumés à l'arrêt, jusqu'au redémarrage)
            double ac = App.I.trend.ready() ? App.I.trend.accel(ms) : 0;
            if (v.mps > 1 && ac < -0.9) v.brake = true;
            else if (v.mps > 0.5 && ac > -0.4) v.brake = false;
            Nav nav = App.I.nav;
            v.routeAlong = v.turnM = v.turnAt = -1;
            v.blink = 0;
            v.deep = P.deepNight();
            if (nav.active && nav.version == routeVersion) {
                cut3d.cut(v.lat, v.lon, v.head, nav.segment());
                v.routeAlong = cut3d.cutAlong();
                // distance recalculée à chaque image : la caméra se rapproche du carrefour sans à-coups
                Guide.Step step = nav.next;
                if (step != null && !nav.arrived) {
                    v.turnM = Math.max(0, step.at - v.routeAlong);
                    boolean end = "arrivee".equals(step.action);
                    if (!end) v.turnAt = step.at;
                    // clignotant 4 à 5 s avant de tourner
                    if (!end && Math.abs(step.angle) > 25 && v.turnM < Math.max(35, Math.min(110, v.mps * 4.5)) && v.mps > 0.5) v.blink = step.angle > 0 || step.action.startsWith("rp") ? 1 : -1;
                }
            }
            if (!busy) lastMs = 0;
            return busy;
        }
    };

    /** Soleil et météo pour la vue 3D (seulement si l'heure et la météo sont connues). */
    private static void sky(Render3D.View v) {
        try {
            long t = Clock.gpsNow();
            if (t <= 0) t = Net.realKnown() ? Net.realNow() : Clock.suspicious() ? -1 : System.currentTimeMillis();
            if (testSun != null) { v.sunAz = testSun[0]; v.sunEl = testSun[1]; }
            else if (t > 0) {
                double[] s = Sun.position(t, v.lat, v.lon);
                v.sunAz = s[0];
                v.sunEl = s[1];
            } else v.sunAz = v.sunEl = Double.NaN;
            if (testMonth >= 0) v.month = testMonth;
            else v.month = t > 0 ? Fmt.cal(t).get(java.util.Calendar.MONTH) : -1;
            if (t > 0) {
                double[] m = Sun.moon(t, v.lat, v.lon);
                v.moonAz = m[0];
                v.moonEl = m[1];
                v.moonLit = m[2];
            } else v.moonAz = Double.NaN;
            Weather w = App.I.weather;
            int c = testWeather >= 0 ? testWeather : w.has() && w.fresh() ? w.code() : -1;
            v.rain = c >= 51 && c <= 57 ? 0.45f : c == 61 || c == 80 || c == 66 ? 0.6f : c == 63 || c == 81 || c == 67 ? 0.8f : c == 65 || c == 82 || c >= 95 ? 1 : 0;
            v.snow = c == 71 || c == 85 ? 0.7f : c >= 73 && c <= 77 || c == 86 ? 1 : 0;
            v.fog = c == 45 || c == 48 ? 1 : v.snow > 0.9f ? 0.25f : 0;
            v.cloud = c <= 0 ? 0 : c == 1 ? 0.1f : c == 2 ? 0.35f : c == 3 ? 0.8f : 1;
        } catch (Throwable t) {
            CrashLog.soft("ciel de la vue 3D", t);
        }
    }

    /** Ciel imposé (tests) : soleil {direction, hauteur}, code météo. */
    static volatile double[] testSun;
    static volatile int testWeather = -1, testMonth = -1;

    void setHeadingListener(HeadingListener l) { headingListener = l; }

    float heading() { return (float) glide.heading(); }

    // ---------- Positions GPS ----------

    /** Longueur d'itinéraire donnée devant la voiture : de quoi continuer dans un tunnel (≈ 25 s de route). */
    static double aheadM(double mps) { return Math.max(250, Math.min(700, mps * 25)); }

    private final LocationTracker.FixListener fixListener = new LocationTracker.FixListener() {
        @Override public void onFix(double monoMs, double lat, double lon, float mps, boolean measured, float bearing,
                                    boolean bearingOk, float accuracy) {
            if (!on() || (lat == 0 && lon == 0)) return;
            fixes++;
            Fix f = new Fix();
            Trend v = App.I.trend;
            // moment où la voiture était vraiment à cet endroit, et sa vitesse à ce moment-là
            f.lag = v.lagPos;
            f.t = monoMs - f.lag * 1000;
            f.lat = lat;
            f.lon = lon;
            f.mps = mps == 0 ? 0 : v.ready() ? v.at(f.t) : mps;
            f.head = bearingOk ? v.headingAt(f.t) : Double.NaN;
            f.accel = v.ready() ? v.accel(f.t) : Double.NaN;
            f.bearing = bearing;
            f.bearingOk = bearingOk;
            f.acc = accuracy;
            f.measured = measured;
            Nav nav = App.I.nav;
            f.route = nav.active && !nav.arrived ? nav.route : null;
            if (!P.mapSnap() || bgH == null) {
                raw(f);
                startAnimation();
                return;
            }
            // Recherche de la route et de la bande, sur le fil de la carte ; si le fil est encore occupé avec la
            // position précédente, seule la plus récente sera traitée.
            boolean post;
            synchronized (pendingLock) {
                post = pending == null;
                pending = f;
            }
            // fil de la carte arrêté (erreur) : on continue sans collage sur la route plutôt que de figer la voiture
            if (post && !bgH.post(snapJob)) {
                bgH = null;
                synchronized (pendingLock) { pending = null; }
                raw(f);
                startAnimation();
            }
        }
    };

    /** Une position reçue, avec la vitesse et le cap au moment où la voiture y était. */
    private static final class Fix {
        double t, lat, lon, mps, head, accel, lag;
        float bearing, acc;
        boolean bearingOk, measured;
        Router.Route route;
    }

    // Suivi de la route et de la bande : gardé d'une carte à l'autre (il apprend l'erreur du GPS en roulant)
    private static final Object trackLock = new Object();
    private static Tracker tracker;
    private static NavGraph trackGraph;
    private static int trackErrors;
    /** Où est la voiture : route, bande, confiance (mode test). */
    static volatile String laneInfo = "";

    /** Oublie la route et la bande (la voiture a été déplacée : tests). */
    static void resetTracker() { synchronized (trackLock) { if (tracker != null) tracker.reset(); } }

    /** Route et bande de cette position, ou null (données de navigation absentes, parking, erreur). Fil de la carte. */
    private static Tracker.Out track(Fix f) {
        if (trackErrors >= 5) return null;
        synchronized (trackLock) {
            try {
                NavGraph g = App.I.navData.graph();
                if (g == null) return null;
                if (tracker == null || trackGraph != g) {
                    tracker = new Tracker(g, App.I.lanes());
                    trackGraph = g;
                }
                tracker.setRoute(f.route == null ? null : f.route.edges);
                Tracker.Out o = tracker.fix(f.t, f.lat, f.lon, f.mps, f.head, f.acc, aheadM(f.mps));
                if (o != null) {
                    int e = o.state >> 1;
                    o.name = g.name(e);
                    o.limit = g.limit(e, o.state & 1);
                    laneInfo = String.format(Locale.FRANCE, "bande %d sur %d (depuis la droite), sûr à %.0f %%%s · erreur du GPS apprise %.1f m ± %.1f", o.lanes - o.lane, o.lanes,
                            100 * o.sure, o.info.known ? "" : ", nombre de bandes supposé", Math.hypot(tracker.lane.biasE, tracker.lane.biasN), tracker.lane.biasSd);
                } else laneInfo = "hors des routes connues";
                return o;
            } catch (Throwable t) {
                // le suivi précis s'arrête après plusieurs erreurs : l'ancien collage sur la route prend le relais
                trackErrors++;
                CrashLog.soft("route et bande", t);
                tracker = null;
                return null;
            }
        }
    }

    private final Runnable snapJob = new Runnable() {
        @Override public void run() {
            final Fix f;
            synchronized (pendingLock) {
                f = pending;
                pending = null;
            }
            if (f == null || destroyed) return;
            final Tracker.Out o = track(f);
            RoadSnap.Result r = null;
            if (o == null) {
                try {
                    if (snap == null) {
                        readFile = new MapFile(file(App.I), "fr");
                        snap = new RoadSnap(readFile);
                    }
                    r = snap.snap(f.lat, f.lon, f.bearing, f.mps >= Glide.HEAD_MPS && f.bearingOk, f.acc);
                } catch (Throwable ignored) { }
            }
            final RoadSnap.Result res = r;
            String name = o != null ? o.name : res != null ? res.name : null;
            if (name != null && !name.isEmpty()) {
                snapName = name;
                snapNameAt = android.os.SystemClock.uptimeMillis();
            }
            App.I.main.post(new Runnable() {
                @Override public void run() {
                    if (!on()) return;
                    try {
                        if (o != null) placeLane(f, o);
                        else place(f, res);
                    } catch (Throwable t) {
                        // itinéraire ou route en erreur : la voiture continue sur la position GPS brute
                        CrashLog.soft("carte (collage sur la route)", t);
                        try { raw(f); } catch (Throwable ignored) { }
                    }
                    startAnimation();
                }
            });
        }
    };

    /** Position GPS telle quelle. */
    private void raw(Fix f) {
        if (three != null) { three.render().setNear(null, null, 0); three.render().setAhead(null, null); }
        glide.onFix(f.t, f.lat, f.lon, f.mps, f.measured, f.bearing, f.bearingOk, null, null, false, 0, f.lag, f.accel, Double.NaN);
    }

    /** La voiture au milieu de sa bande, sur la route trouvée. */
    private void placeLane(Fix f, Tracker.Out o) {
        snapped++;
        Nav nav = App.I.nav;
        boolean same = f.route != null && nav.active && nav.route == f.route;
        nav.matched(o.lat, o.lon, o.head, f.mps, o.onRoute, same, o.limit);
        glide.onFix(f.t, o.lat, o.lon, f.mps, true, o.head, true, o.pathLat, o.pathLon, o.onRoute, o.start, f.lag, f.accel, o.gate);
        if (three != null) {
            three.render().setAhead(o.pathLat, o.pathLon);
            if (same && o.onRoute) three.render().setNear(o.pathLat, o.pathLon, o.jump);
            else three.render().setNear(null, null, 0);
        }
    }

    /** Sans les données de navigation : collage sur la route de la carte (ou sur l'itinéraire). */
    private void place(Fix f, RoadSnap.Result res) {
        if (three != null) { three.render().setNear(null, null, 0); three.render().setAhead(res == null ? null : res.pathLat, res == null ? null : res.pathLon); }
        // navigation en cours : la voiture suit l'itinéraire prévu (elle tourne là où il tourne)
        // (d'après la position GPS elle-même : une autre route toute proche ne « vole » pas la voiture)
        double[][] np = f.mps >= Glide.STOP_MPS ? App.I.nav.pathAhead(f.lat, f.lon, aheadM(f.mps), f.bearingOk ? f.bearing : Double.NaN) : null;
        // nettement plus près d'une autre route que de l'itinéraire : la voiture a pris un autre
        // chemin, on la montre tout de suite sur la route où elle est vraiment
        // (plus tôt si le cap du GPS dit aussi qu'on ne va pas dans le sens de l'itinéraire : virage pas pris)
        if (np != null && res != null) {
            double d = App.I.nav.aheadD;
            if (res.dist + 10 < d || (d > 5 && res.dist + 3 < d && f.bearingOk && f.mps > 3 && Math.abs(Glide.wrap(startHeading(np) - f.bearing)) > 50)) np = null;
        }
        if (np != null) {
            snapped++;
            glide.onFix(f.t, np[0][0], np[1][0], f.mps, f.measured, f.bearing, f.bearingOk, np[0], np[1], true, 0, f.lag, f.accel, Double.NaN);
        } else if (res != null) {
            snapped++;
            boolean go = f.mps >= Glide.STOP_MPS;
            glide.onFix(f.t, res.lat, res.lon, f.mps, f.measured, f.bearing, f.bearingOk,
                    go ? res.pathLat : null, go ? res.pathLon : null, false, 0, f.lag, f.accel, Double.NaN);
        } else raw(f);
    }

    /** Direction (°) du début d'une route (ses premiers mètres). */
    static double startHeading(double[][] p) {
        double kx = 111320.0 * Math.cos(Math.toRadians(p[0][0])), dx = 0, dy = 0;
        for (int i = 1; i < p[0].length; i++) {
            dx = (p[1][i] - p[1][0]) * kx;
            dy = (p[0][i] - p[0][0]) * 110540.0;
            if (dx * dx + dy * dy > 9) break;
        }
        return Math.toDegrees(Math.atan2(dx, dy));
    }

    private void startThread() {
        thread = new HandlerThread("carte", Process.THREAD_PRIORITY_LESS_FAVORABLE);
        thread.start();
        bgH = new Handler(thread.getLooper());
    }

    /** Prépare le moteur de dessin de Mapsforge (une seule fois). */
    static void ensureGraphics() {
        if (!graphicsReady) {
            AndroidGraphicFactory.createInstance(App.I);
            Parameters.NUMBER_OF_THREADS = 2;
            graphicsReady = true;
        }
    }

    static org.mapsforge.core.graphics.Paint paint(int color, float width, boolean stroke) {
        org.mapsforge.core.graphics.Paint p = AndroidGraphicFactory.INSTANCE.createPaint();
        p.setColor(color);
        p.setStyle(stroke ? org.mapsforge.core.graphics.Style.STROKE : org.mapsforge.core.graphics.Style.FILL);
        p.setStrokeWidth(width);
        p.setStrokeCap(org.mapsforge.core.graphics.Cap.ROUND);
        p.setStrokeJoin(org.mapsforge.core.graphics.Join.ROUND);
        return p;
    }

    private static Router.Route flown;

    /** Couleur de chaque point de l'itinéraire : 0 ville, 1 route, 2 autoroute (null si inconnue). */
    private static byte[] kinds(Router.Route r) {
        try {
            NavGraph g = App.I.navData.graphIfOpen();
            if (g == null || r.edges == null || r.edgeFirstPoint == null) return null;
            byte[] k = new byte[r.lat.length];
            for (int i = 0; i < r.edges.length; i++) {
                int e = r.edges[i] >> 1, a = r.edgeFirstPoint[i], b = i + 1 < r.edges.length ? r.edgeFirstPoint[i + 1] : k.length, lim = g.limit(e, r.edges[i] & 1);
                byte c = (byte) (g.rank(e) == 0 || lim >= 110 ? 2 : lim >= 70 || lim == 0 && g.rank(e) <= 1 ? 1 : 0);
                for (int p = a; p < b && p < k.length; p++) k[p] = c;
            }
            return k;
        } catch (Throwable t) {
            CrashLog.soft("couleurs de l'itinéraire", t);
            return null;
        }
    }

    /** Dessine (ou enlève) l'itinéraire de la navigation en cours, s'il a changé. */
    void syncRoute() {
        if (three == null && (mv == null || routeLine == null)) return;
        Nav nav = App.I.nav;
        if (nav.version == routeVersion) return;
        routeVersion = nav.version;
        Router.Route r = nav.active ? nav.route : null;
        if (three != null) {
            cut3d.set(r);
            if (r == null) { three.render().setRoute(null, null, null); three.render().setDest(null, 0, 0); }
            else {
                three.render().setRoute(r.lat, r.lon, r.cum, P.routeColors() ? kinds(r) : null);
                if (r != flown) { // nouveau trajet demandé (pas un nouveau calcul en route) : petit survol
                    if (nav.reroutes == 0 && App.I.speed() < 8) three.render().overview();
                    flown = r;
                }
                three.render().setDest(nav.dest.name, nav.dest.lat, nav.dest.lon);
            }
            startAnimation();
            return;
        }
        routeLine.set(r);
        if (destDot != null) {
            mv.getLayerManager().getLayers().remove(destDot);
            destDot = null;
        }
        if (r != null) {
            cutRoute(); // la partie déjà parcourue n'apparaît pas (carte ouverte en cours de route)
            destDot = new FixedPixelCircle(new LatLong(nav.dest.lat, nav.dest.lon), U.f(9),
                    paint(0xFFE5484D, 0, false), paint(0xFFFFFFFF, U.f(3.5f), true));
            int at = mv.getLayerManager().getLayers().indexOf(routeLine) + 1;
            mv.getLayerManager().getLayers().add(at, destDot);
        }
    }

    /** La ligne de l'itinéraire commence à la voiture affichée : ce qui est derrière elle disparaît. */
    private void cutRoute() {
        if (routeLine == null || !glide.ready()) return;
        Nav nav = App.I.nav;
        if (!nav.active || nav.version != routeVersion) return;
        routeLine.cut(glide.lat(), glide.lon(), glide.heading(), nav.segment());
    }

    /** Distance depuis le départ où commence la ligne affichée (tests), -1 sans carte ou sans itinéraire. */
    static double routeCut() {
        MiniMap m = live;
        return m == null ? -1 : m.three != null ? m.cut3d.cutAlong() : m.routeLine == null ? -1 : m.routeLine.cutAlong();
    }

    /** Appelé chaque seconde par l'écran de conduite : zoom selon la vitesse, nom de la rue, et relance du mouvement. */
    void follow(double lat, double lon, float kmh) {
        if (!on()) return;
        syncRoute();
        if (lat == 0 && lon == 0) return;
        // Zoom selon la vitesse, avec une marge pour ne pas changer sans arrêt autour de 50 ou 90 km/h
        byte z = followZoom == 0 ? (kmh > 90 ? (byte) 14 : kmh > 55 ? (byte) 15 : (byte) 16) : followZoom;
        if (z == 16 && kmh > 62) z = 15;
        else if (z == 15 && kmh < 45) z = 16;
        else if (z == 15 && kmh > 97) z = 14;
        else if (z == 14 && kmh < 82) z = 15;
        if (z != followZoom && mv != null) {
            followZoom = z;
            try {
                if (mv.getModel().mapViewPosition.getZoomLevel() != z) mv.getModel().mapViewPosition.setZoomLevel(z, true);
            } catch (Throwable ignored) { }
        }
        // Nom de la rue : celui de la route où la voiture est collée, sinon la rue la plus proche
        if (android.os.SystemClock.uptimeMillis() - snapNameAt < 3000 && !snapName.isEmpty()) {
            App.I.loc.street = snapName;
        } else {
            lookupStreet(lat, lon);
        }
        startAnimation();
    }

    // ---------- Animation, au rythme de l'écran ----------

    private void startAnimation() {
        if (!on()) return;
        if (three != null) { three.wake(); return; } // la vue 3D s'anime sur son propre fil
        if (animating) return;
        animating = true;
        lastFrameNs = 0;
        Choreographer.getInstance().postFrameCallback(frame);
    }

    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            try {
                frameBody(this, frameTimeNanos);
            } catch (Throwable t) {
                // une image ratée ne doit pas arrêter l'appli : l'animation reprendra à la position suivante
                CrashLog.soft("carte (image)", t);
                animating = false;
                lastFrameNs = 0;
            }
        }
    };

    private void frameBody(Choreographer.FrameCallback self, long frameTimeNanos) {
        if (!on()) { animating = false; return; }
        if (lastFrameNs != 0) {
            frames++;
            if (frameTimeNanos - lastFrameNs > 25_000_000L) slowFrames++;
        }
        lastFrameNs = frameTimeNanos;
        boolean busy = glide.step(frameTimeNanos / 1e6);
        boolean placed = render();
        if (busy || !placed || mv.getModel().mapViewPosition.animationInProgress()) {
            Choreographer.getInstance().postFrameCallback(self);
        } else {
            animating = false; // voiture arrêtée et carte immobile : plus rien ne tourne
            lastFrameNs = 0;
        }
    }

    /** Place la carte : la voiture au centre de la vue, la route devant elle en haut. Faux si pas encore possible. */
    private boolean render() {
        if (!glide.ready()) return true;
        float w = mv.getWidth(), h = mv.getHeight();
        if (w <= 0 || h <= 0) return false; // vue pas encore mesurée : on réessaie à l'image suivante
        try {
            MapViewPosition pos = mv.getModel().mapViewPosition;
            double lat = glide.lat(), lon = glide.lon();
            double head = view == VIEW_NORTH ? 0 : glide.heading();
            if (pos.animationInProgress()) {
                // changement de zoom en cours : Mapsforge l'anime ; on suit la voiture comme avant
                anchored = false;
                clearShift();
                cutRoute();
                pos.setCenter(new LatLong(lat, lon));
                if (view != VIEW_NORTH) pos.setRotation(new Rotation((float) -head, w * 0.5f, h * 0.5f));
            } else {
                byte z = pos.getZoomLevel();
                long size = MercatorProjection.getMapSize(z, mv.getModel().displayModel.getTileSize());
                double px = MercatorProjection.longitudeToPixelX(lon, size), py = MercatorProjection.latitudeToPixelY(lat, size);
                if (!anchored || z != aZoom) anchor(pos, px, py, head, z, size, w, h);
                double[] d = shift(px, py, head);
                if (Math.hypot(d[0], d[1]) > MAX_SHIFT_PX || Math.abs(d[2]) > MAX_TURN) {
                    anchor(pos, px, py, head, z, size, w, h);
                    d = shift(px, py, head);
                }
                // Le reste du mouvement (moins de quelques pixels et degrés) est fait par la carte graphique :
                // la vue tourne autour du point de la voiture et glisse pour le ramener au centre.
                float cx = w * 0.5f, cy = h * 0.5f;
                mv.setPivotX(cx + (float) d[0]);
                mv.setPivotY(cy + (float) d[1]);
                mv.setTranslationX((float) -d[0]);
                mv.setTranslationY((float) -d[1]);
                mv.setRotation((float) -d[2]);
            }
        } catch (Throwable ignored) { }
        if (headingListener != null) headingListener.onHeading((float) glide.heading());
        return true;
    }

    /** Redessine la carte centrée sur un point exact de la grille des pixels (pas de tremblement d'un demi-pixel). */
    private void anchor(MapViewPosition pos, double px, double py, double head, byte z, long size, float w, float h) {
        cutRoute(); // redessinée avec la carte : la ligne part de la voiture
        ax = Math.round(px);
        ay = Math.round(py);
        aRot = view == VIEW_NORTH ? 0 : head;
        aZoom = z;
        LatLong ll = new LatLong(MercatorProjection.pixelYToLatitude(ay, size), MercatorProjection.pixelXToLongitude(ax, size));
        if (view == VIEW_NORTH) pos.setMapPosition(new MapPosition(ll, z), false);
        else pos.setMapPosition(new MapPosition(ll, z, new Rotation((float) -aRot, w * 0.5f, h * 0.5f)), false);
        anchored = true;
        redraws++;
    }

    /** Écart entre la carte dessinée et la position affichée : glissement x, y (pixels de la vue) et rotation (°). */
    private double[] shift(double px, double py, double head) {
        double dx = px - ax, dy = py - ay;
        double r = Math.toRadians(-aRot); // la carte dessinée est tournée de -aRot (sens horaire positif)
        double c = Math.cos(r), s = Math.sin(r);
        return new double[]{dx * c - dy * s, dx * s + dy * c, Glide.wrap(head - aRot)};
    }

    private void clearShift() {
        if (mv == null) return;
        mv.setPivotX(mv.getWidth() * 0.5f);
        mv.setPivotY(mv.getHeight() * 0.5f);
        mv.setTranslationX(0);
        mv.setTranslationY(0);
        mv.setRotation(0);
    }

    /** Mesures depuis l'ouverture de la carte (mode test). */
    String stats() {
        double s = Math.max(0.001, (System.nanoTime() - statStart) / 1e9);
        if (three != null) return three.stats() + String.format(Locale.ROOT, " | écran %.0f/s, positions %d, collées %d", frames / s, fixes, snapped);
        return String.format(Locale.ROOT, "images %d (%.0f/s), lentes %d, redessins %d (%.1f/s), positions %d, collées %d",
                frames, frames / s, slowFrames, redraws, redraws / s, fixes, snapped);
    }

    // ---------- Nom de la rue (si la voiture n'est pas collée à une route nommée) ----------

    /** Nom de la rue la plus proche, lu dans la carte (sur le fil de la carte, au plus tous les 25 m). */
    private void lookupStreet(final double lat, final double lon) {
        if (looking || bgH == null) return;
        if (Math.abs(lat - lastLookLat) < 0.00022 && Math.abs(lon - lastLookLon) < 0.00035) return;
        // Sens de la marche : depuis la recherche précédente (25 m à 300 m plus tôt), sinon le cap du GPS.
        double ux = 0, uy = 0;
        if (lastLookLat != 0 || lastLookLon != 0) {
            double dx = (lon - lastLookLon) * 111320.0 * Math.cos(Math.toRadians(lat)), dy = (lat - lastLookLat) * 110540.0;
            double n = Math.sqrt(dx * dx + dy * dy);
            if (n > 10 && n < 300) { ux = dx / n; uy = dy / n; }
        }
        if (ux == 0 && uy == 0 && App.I.loc.speedKmh > 8) {
            double b = Math.toRadians(App.I.loc.bearing);
            ux = Math.sin(b);
            uy = Math.cos(b);
        }
        final double dirX = ux, dirY = uy;
        lastLookLat = lat;
        lastLookLon = lon;
        looking = true;
        bgH.post(new Runnable() {
            @Override public void run() {
                String best = "";
                if (destroyed) { looking = false; return; } // mode conduite déjà quitté : on n'ouvre plus la carte
                try {
                    if (readFile == null) {
                        readFile = new MapFile(file(App.I), "fr");
                        snap = new RoadSnap(readFile);
                    }
                    byte zoom = 16;
                    int tx = MercatorProjection.longitudeToTileX(lon, zoom), ty = MercatorProjection.latitudeToTileY(lat, zoom);
                    Tile a = new Tile(Math.max(0, tx - 1), Math.max(0, ty - 1), zoom, 256);
                    Tile b = new Tile(tx + 1, ty + 1, zoom, 256);
                    MapReadResult r = readFile.readNamedItems(a, b);
                    double bestS = Double.MAX_VALUE;
                    StringBuilder debug = new StringBuilder();
                    if (r != null && r.ways != null) {
                        for (Way w : r.ways) {
                            String name = null;
                            boolean road = false;
                            for (Tag t : w.tags) {
                                if ("name".equals(t.key)) name = t.value;
                                else if ("highway".equals(t.key) && !isPath(t.value)) road = true;
                            }
                            if (!road || name == null || name.isEmpty() || w.latLongs == null) continue;
                            for (LatLong[] seg : w.latLongs) {
                                double dist = distance(lat, lon, seg);
                                if (dist > 45) continue; // rue trop loin (mètres)
                                double sc = score(lat, lon, seg, dirX, dirY);
                                if (BuildConfig.TEST_HOOKS) debug.append(String.format(Locale.ROOT, " | %s %.0fm note %.0f", name, dist, sc));
                                if (sc < bestS) { bestS = sc; best = name; }
                            }
                        }
                    }
                    if (BuildConfig.TEST_HOOKS) {
                        android.util.Log.i("Test208", String.format(Locale.ROOT, "rue %.5f,%.5f sens %.2f,%.2f -> %s%s",
                                lat, lon, dirX, dirY, best, debug.length() > 600 ? debug.substring(0, 600) : debug));
                    }
                } catch (Throwable ignored) {
                }
                final String street = best;
                looking = false;
                App.I.main.post(new Runnable() {
                    @Override public void run() { App.I.loc.street = street; }
                });
            }
        });
    }

    private static boolean isPath(String v) {
        return "footway".equals(v) || "path".equals(v) || "steps".equals(v) || "cycleway".equals(v) || "bridleway".equals(v);
    }

    /**
     * Note d'une rue (plus petite = meilleure) : distance en mètres, plus une pénalité jusqu'à 25 m si la rue
     * part en travers du sens de la marche. Ainsi, à un carrefour, c'est la rue qu'on suit qui gagne,
     * pas la rue qui la croise. Sans sens connu (ux = uy = 0), c'est simplement la distance.
     */
    static double score(double lat, double lon, LatLong[] line, double ux, double uy) {
        boolean dir = ux != 0 || uy != 0;
        double kx = 111320.0 * Math.cos(Math.toRadians(lat)), ky = 110540.0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i + 1 < line.length; i++) {
            double ax = (line[i].longitude - lon) * kx, ay = (line[i].latitude - lat) * ky;
            double bx = (line[i + 1].longitude - lon) * kx, by = (line[i + 1].latitude - lat) * ky;
            double dx = bx - ax, dy = by - ay;
            double l2 = dx * dx + dy * dy;
            double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / l2));
            double px = ax + t * dx, py = ay + t * dy;
            double d = Math.sqrt(px * px + py * py);
            if (dir) {
                double align = l2 == 0 ? 0 : Math.abs(dx * ux + dy * uy) / Math.sqrt(l2); // 1 = même sens, 0 = en travers
                d += 25 * (1 - align);
            }
            best = Math.min(best, d);
        }
        if (line.length == 1) best = distance(lat, lon, line) + (dir ? 25 : 0);
        return best;
    }

    /** Distance (m) d'un point à une ligne, approximation plane suffisante à cette échelle. */
    static double distance(double lat, double lon, LatLong[] line) {
        double kx = 111320.0 * Math.cos(Math.toRadians(lat)), ky = 110540.0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i + 1 < line.length; i++) {
            double ax = (line[i].longitude - lon) * kx, ay = (line[i].latitude - lat) * ky;
            double bx = (line[i + 1].longitude - lon) * kx, by = (line[i + 1].latitude - lat) * ky;
            double dx = bx - ax, dy = by - ay;
            double l2 = dx * dx + dy * dy;
            double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / l2));
            double px = ax + t * dx, py = ay + t * dy;
            best = Math.min(best, Math.sqrt(px * px + py * py));
        }
        if (line.length == 1) {
            double ax = (line[0].longitude - lon) * kx, ay = (line[0].latitude - lat) * ky;
            best = Math.sqrt(ax * ax + ay * ay);
        }
        return best;
    }

    void destroy() {
        destroyed = true;
        if (live == this) {
            lastStats = stats();
            live = null;
        }
        try { App.I.loc.removeFix(fixListener); } catch (Throwable ignored) { }
        try { Choreographer.getInstance().removeFrameCallback(frame); } catch (Throwable ignored) { }
        animating = false;
        // destroyAll() ferme aussi la carte et vide le cache des tuiles qui lui ont été confiés
        try { if (three != null) three.close(); } catch (Throwable ignored) { }
        three = null;
        try { if (mv != null) mv.destroyAll(); } catch (Throwable ignored) { }
        if (!attached) {
            try { if (cache != null) cache.destroy(); } catch (Throwable ignored) { }
            try { if (mapFile != null) mapFile.close(); } catch (Throwable ignored) { }
        }
        attached = false;
        mv = null;
        cache = null;
        mapFile = null;
        // la carte de lecture est fermée sur son propre fil, donc après la dernière lecture (jamais pendant)
        final HandlerThread t = thread;
        final Handler hd = bgH;
        thread = null;
        bgH = null;
        if (hd != null) {
            hd.post(new Runnable() {
                @Override public void run() {
                    MapFile rf = readFile;
                    readFile = null;
                    snap = null;
                    if (rf != null) try { rf.close(); } catch (Throwable ignored) { }
                    if (t != null) t.quitSafely();
                }
            });
        }
        try { if (graphicsReady) AndroidGraphicFactory.clearResourceMemoryCache(); } catch (Throwable ignored) { }
    }
}
