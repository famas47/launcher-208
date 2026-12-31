package be.pa.launcher208;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Point de départ : objets partagés, créés une seule fois et rapidement. */
public class App extends Application {
    static App I;
    static long processStart;     // démarrage du processus (pour mesurer le démarrage)
    static long firstFrameMs = -1; // temps jusqu'au premier écran affiché
    static long appReady;          // fin de la préparation de l'appli (uptime)

    final Handler main = new Handler(Looper.getMainLooper());
    final ExecutorService bg = Executors.newSingleThreadExecutor();

    TripStore trips;
    LocationTracker loc;
    Weather weather;
    AppsRepo apps;
    Volume vol;
    Media media;
    Doors doors;
    Night night;
    MapDl mapdl;
    Updater upd;
    final NavData navData = new NavData();
    final Data3D data3d = new Data3D();
    final Nav nav = new Nav();
    volatile float simSpeed = -1; // mode test : vitesse simulée (-1 = non)
    final Speedo speedo = new Speedo(); // vitesse stable, comme le compteur
    final Trend trend = new Trend();    // vitesse et cap « maintenant », malgré le retard du GPS

    private Lanes lanes;
    private boolean lanesTried;

    /** Passages pour piétons et lignes d'arrêt (fichier livré avec l'appli). Pas sur le fil de l'écran. */
    synchronized void marks() {
        if (World3D.marks != null) return;
        try {
            World3D.marks = Marks.read(getAssets().open("routes/marquages.bin"));
        } catch (Throwable t) {
            CrashLog.soft("marquages au sol", t);
        }
    }

    /** Parkings, stations, églises... (fichier livré avec l'appli). Pas sur le fil de l'écran. */
    synchronized void places() {
        if (World3D.places != null) return;
        try {
            World3D.places = Places.read(getAssets().open("routes/lieux.bin"));
        } catch (Throwable t) {
            CrashLog.soft("parkings et lieux", t);
        }
    }

    /** Bandes de circulation (fichier livré avec l'appli), ou null s'il est illisible. Pas sur le fil de l'écran. */
    synchronized Lanes lanes() {
        if (!lanesTried) {
            lanesTried = true;
            try {
                lanes = Lanes.read(getAssets().open("routes/bandes.bin"));
                World3D.lanes = lanes;
            } catch (Throwable t) {
                CrashLog.soft("bandes de circulation", t);
            }
        }
        return lanes;
    }

    // Contact mis : allumage de l'autoradio (ou réveil après sa veille). SystemClock.elapsedRealtime().
    volatile long contactAt;
    volatile boolean droveThisContact; // le mode conduite a déjà été affiché depuis ce contact

    @Override public void onCreate() {
        super.onCreate();
        I = this;
        // en tout premier : le filet de sécurité contre les plantages (et le mode sans échec)
        CrashLog.install(this);
        processStart = Build.VERSION.SDK_INT >= 24 ? Process.getStartUptimeMillis() : SystemClock.uptimeMillis();
        // Lancé dans les 10 minutes après l'allumage : on compte depuis l'allumage. Sinon (appli relancée
        // pendant que l'autoradio tournait déjà, ou au réveil), on compte depuis maintenant.
        long up = SystemClock.elapsedRealtime();
        contactAt = up < 10L * 60000L ? 0 : up;
        P.init(this);
        // le plus tôt possible : allumer le Bluetooth pour que l'iPhone se connecte tout de suite
        if (P.btAuto()) BtPower.ensureOn(this);
        U.init(this);
        trips = new TripStore(this);
        loc = new LocationTracker(this, trips);
        weather = new Weather();
        apps = new AppsRepo(this);
        vol = new Volume(this);
        media = new Media(this);
        doors = new Doors();
        night = new Night(getContentResolver());
        mapdl = new MapDl();
        upd = new Updater();
        // limitations de vitesse et navigation suivent le GPS (sauf si elles sont en pause après des plantages)
        if (!CrashLog.navPaused()) nav.init();
        appReady = SystemClock.uptimeMillis();
        mark("application prête");
    }

    /** Chronométrage du démarrage, seulement dans l'APK de test (rien dans l'APK de la voiture). */
    static void mark(String what) {
        if (BuildConfig.TEST_HOOKS) {
            android.util.Log.i("Test208", "temps " + what + " " + (SystemClock.uptimeMillis() - processStart) + " ms");
        }
    }

    /** L'autoradio se réveille (contact remis) : nouveau départ pour « Activer après le contact ». */
    void contactOn() {
        contactAt = SystemClock.elapsedRealtime();
        droveThisContact = false;
    }

    long sinceContact() { return SystemClock.elapsedRealtime() - contactAt; }

    /** Une vitesse est disponible (GPS qui capte, ou vitesse simulée). */
    boolean speedKnown() { return simSpeed >= 0 || loc.hasFix(); }

    /** Vitesse utilisée par l'écran (GPS, ou simulée en mode test). */
    float speed() {
        float s = simSpeed;
        return s >= 0 ? s : loc.speedKmh;
    }

    /** Vitesse à afficher (km/h), comme le compteur de la voiture (écart réglable), -1 si inconnue. */
    int speedShown() {
        float s = simSpeed;
        if (s >= 0) return (int) Math.round(Speedo.dash(s, P.speedOffset()));
        double now = System.nanoTime() / 1e6;
        return speedo.shown(speedNow(now), now, P.speedOffset());
    }

    /** Vitesse de la voiture maintenant (m/s), malgré le retard du GPS ; négative si inconnue. */
    double speedNow(double now) {
        double calm = speedo.mps(now);
        if (calm < 0 || !trend.ready()) return calm;
        // vitesse stable : la moyenne, bien calme ; accélération ou freinage : la vitesse prévue maintenant
        double k = Math.max(0, Math.min(1, (Math.abs(trend.accel(now - 1500)) - 0.25) / 0.45));
        return trend.stopped() ? 0 : (1 - k) * calm + k * trend.at(now);
    }

    /** Enregistre un récepteur d'annonces, compatible avec toutes les versions d'Android. */
    static void reg(Context c, BroadcastReceiver r, IntentFilter f) {
        if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
        else c.registerReceiver(r, f);
    }
}
