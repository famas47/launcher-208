package be.pa.launcher208;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.util.Log;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Filet de sécurité contre les plantages.
 *
 *  - Erreur dans un fil d'arrière-plan (chargement de carte, calcul, Internet...) : le fil s'arrête, mais
 *    l'appli continue. L'erreur est notée (« erreur évitée ») et visible dans le mode test.
 *  - Erreur sur le fil principal (l'écran) : Android arrête l'appli et la relance aussitôt (c'est l'écran
 *    d'accueil). Le plantage est noté juste avant : date, version, où, et les premières lignes du détail.
 *  - Deux plantages en moins de 5 minutes : « mode sans échec ». La partie en cause (la carte, ou la
 *    navigation) est mise en pause pour que l'écran d'accueil reste utilisable, avec un bandeau pour la
 *    réactiver. Une boucle de plantages ne peut donc jamais bloquer l'autoradio.
 *
 * Tout est écrit de façon synchrone et sans jamais lancer d'erreur soi-même.
 */
@SuppressLint("ApplySharedPref") // écrit tout de suite : l'appli peut s'arrêter juste après
final class CrashLog {
    static final String AREA_MAP = "carte", AREA_NAV = "navigation", AREA_OTHER = "autre";
    private static final String PREFS = "plantages";
    private static final long LOOP_MS = 5L * 60000L;
    private static final long SOFT_SAME_MS = 30000L;

    private static SharedPreferences sp;
    private static volatile String lastSoftKey = "";
    private static volatile long lastSoftAt;

    private CrashLog() { }

    /** À appeler tout au début de l'appli. */
    static void install(Context c) {
        try {
            sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) { }
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                boolean main = t == Looper.getMainLooper().getThread();
                if (!main && !isOom(e)) {
                    // fil d'arrière-plan : on le laisse s'arrêter, l'appli continue
                    soft("fil « " + t.getName() + " »", e);
                    return;
                }
                fatal(t, e);
                if (prev != null) prev.uncaughtException(t, e);
                else System.exit(10);
            }
        });
        checkLoop();
    }

    private static boolean isOom(Throwable e) {
        for (Throwable x = e; x != null; x = x.getCause()) if (x instanceof OutOfMemoryError) return true;
        return false;
    }

    // ---------- Plantages ----------

    private static void fatal(Thread t, Throwable e) {
        try {
            if (sp == null) return;
            long now = System.currentTimeMillis();
            String area = area(e);
            String text = stamp(now) + " · version " + BuildConfig.VERSION_NAME + " · " + area + " · fil « " + t.getName() + " »\n" + trace(e, 2500);
            int n = sp.getInt("n", 0) + 1;
            // heures des 3 derniers plantages (pour reconnaître une boucle)
            String times = now + "," + sp.getString("times", "");
            String[] tt = times.split(",");
            StringBuilder keep = new StringBuilder();
            for (int i = 0; i < tt.length && i < 3; i++) if (!tt[i].isEmpty()) keep.append(i > 0 ? "," : "").append(tt[i]);
            sp.edit().putInt("n", n).putString("last", text).putString("lastArea", area)
                    .putLong("lastAt", now).putString("times", keep.toString()).commit();
        } catch (Throwable ignored) { }
    }

    /** Erreur rattrapée (l'appli continue) : notée, au plus une fois toutes les 30 s pour la même. */
    static void soft(String where, Throwable e) {
        try {
            String key = where + "|" + (e == null ? "" : e.getClass().getName());
            long now = System.currentTimeMillis();
            Log.e("Launcher208", "erreur évitée (" + where + ")", e);
            if (key.equals(lastSoftKey) && now - lastSoftAt < SOFT_SAME_MS) return;
            lastSoftKey = key;
            lastSoftAt = now;
            if (sp == null) return;
            String text = stamp(now) + " · " + where + "\n" + trace(e, 1200);
            sp.edit().putInt("soft", sp.getInt("soft", 0) + 1).putString("lastSoft", text).apply();
        } catch (Throwable ignored) { }
    }

    /** Partie de l'appli en cause, d'après le détail de l'erreur. */
    static String area(Throwable e) {
        for (Throwable x = e; x != null; x = x.getCause()) {
            StackTraceElement[] st = x.getStackTrace();
            if (st == null) continue;
            for (StackTraceElement el : st) {
                String a = areaOf(el.getClassName());
                if (a != null) return a;
            }
        }
        return AREA_OTHER;
    }

    static String areaOf(String cls) {
        if (cls == null) return null;
        if (cls.startsWith("org.mapsforge.")) return AREA_MAP;
        if (!cls.startsWith("be.pa.launcher208.")) return null;
        String s = cls.substring("be.pa.launcher208.".length());
        int d = s.indexOf('$');
        if (d > 0) s = s.substring(0, d);
        switch (s) {
            case "MiniMap": case "Glide": case "RoadSnap": case "RouteLayer": case "RouteCut": case "MapDl":
            case "Drive3D": case "Render3D": case "World3D": case "Data3D":
                return AREA_MAP;
            case "Nav": case "NavData": case "NavGraph": case "NavFile": case "Router": case "Guide":
            case "AddrIndex": case "NavSearch": case "NavVoice": case "NavViews":
                return AREA_NAV;
            default:
                return null; // on regarde la ligne suivante du détail
        }
    }

    private static String stamp(long t) {
        return new SimpleDateFormat("dd/MM HH:mm:ss", Locale.FRANCE).format(new Date(t));
    }

    static String trace(Throwable e, int max) {
        if (e == null) return "";
        StringWriter w = new StringWriter();
        e.printStackTrace(new PrintWriter(w));
        String s = w.toString();
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    // ---------- Mode sans échec ----------

    /**
     * Au démarrage : deux plantages en moins de 5 minutes, le dernier il y a moins de 5 minutes, et dans
     * la carte ou la navigation (ou on ne sait pas où) : cette partie est mise en pause.
     */
    private static void checkLoop() {
        try {
            if (sp == null) return;
            String[] tt = sp.getString("times", "").split(",");
            if (tt.length < 2 || tt[0].isEmpty() || tt[1].isEmpty()) return;
            long t0 = Long.parseLong(tt[0]), t1 = Long.parseLong(tt[1]), now = System.currentTimeMillis();
            if (now - t0 > LOOP_MS || t0 - t1 > LOOP_MS || t0 < t1) return;
            if (sp.getLong("loopHandled", 0) == t0) return; // déjà traité pour ce plantage
            String area = sp.getString("lastArea", AREA_OTHER);
            SharedPreferences.Editor ed = sp.edit().putLong("loopHandled", t0);
            if (!AREA_NAV.equals(area)) ed.putBoolean("pauseMap", true);
            if (!AREA_MAP.equals(area)) ed.putBoolean("pauseNav", true);
            ed.commit();
        } catch (Throwable ignored) { }
    }

    static boolean mapPaused() { return sp != null && sp.getBoolean("pauseMap", false); }
    static boolean navPaused() { return sp != null && sp.getBoolean("pauseNav", false); }
    static boolean safeMode() { return mapPaused() || navPaused(); }

    /** Ce qui est en pause, en mots simples. */
    static String pausedText() {
        boolean m = mapPaused(), n = navPaused();
        return m && n ? "la carte et la navigation" : m ? "la carte" : n ? "la navigation" : "";
    }

    /** « Réactiver » : tout remarche, l'historique des boucles repart de zéro. */
    static void resume() {
        try {
            if (sp != null) sp.edit().putBoolean("pauseMap", false).putBoolean("pauseNav", false).putString("times", "").commit();
        } catch (Throwable ignored) { }
    }

    // ---------- Pour le mode test ----------

    static int count() { return sp == null ? 0 : sp.getInt("n", 0); }
    static int softCount() { return sp == null ? 0 : sp.getInt("soft", 0); }
    static String last() { return sp == null ? "" : sp.getString("last", ""); }
    static String lastSoft() { return sp == null ? "" : sp.getString("lastSoft", ""); }

    /** Première ligne utile du dernier plantage (date, version, partie, erreur). */
    static String lastShort() {
        String s = last();
        if (s.isEmpty()) return "";
        String[] l = s.split("\n");
        return l.length > 1 ? l[0] + " · " + l[1].trim() : l[0];
    }

    static void clear() {
        try { if (sp != null) sp.edit().clear().commit(); } catch (Throwable ignored) { }
    }
}
