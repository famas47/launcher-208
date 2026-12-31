package be.pa.launcher208;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * Données de la navigation : réseau routier et adresses de Belgique (deux fichiers, environ 150 Mo en tout),
 * téléchargés une fois en Wi-Fi depuis la page du projet (fabriqués à partir d'OpenStreetMap).
 * Aussi : les dernières destinations choisies.
 */
final class NavData extends FileDl {
    static final String BASE = "https://github.com/famas47/launcher-208/releases/download/nav-donnees/";
    static final String[] FILES = {"belgique-routes.bin", "belgique-adresses.bin"};

    NavData() { super(BASE, FILES, "navigation"); }

    @Override void onReady() { forget(); }

    private NavGraph graph;
    private Router router;
    private AddrIndex index;
    private volatile String openError = "";


    static File file(Context c, int i) { return new File(dir(c), FILES[i]); }

    static boolean available(Context c) {
        for (int i = 0; i < FILES.length; i++) if (!file(c, i).exists() || file(c, i).length() < 1000) return false;
        return true;
    }

    static long size(Context c) {
        long s = 0;
        for (int i = 0; i < FILES.length; i++) s += file(c, i).length();
        return s;
    }

    /** Ouvre les fichiers (une seule fois). À appeler hors du fil de l'écran. Null si impossible. */
    synchronized Router router() {
        if (router == null && open()) router = new Router(graph);
        return router;
    }

    /** Le réseau routier (pour suivre la voiture), ou null si les données ne sont pas téléchargées. */
    synchronized NavGraph graph() {
        if (graph == null && available(App.I)) open();
        return graph;
    }

    /** Le réseau routier s'il est déjà ouvert (ne bloque jamais). */
    NavGraph graphIfOpen() { return graph; }

    synchronized AddrIndex index() {
        if (index == null) open();
        return index;
    }

    String error() { return openError; }

    private boolean open() {
        if (graph != null && index != null) return true;
        try {
            if (!available(App.I)) { openError = "données non téléchargées"; return false; }
            if (graph == null) graph = new NavGraph(file(App.I, 0));
            if (index == null) index = new AddrIndex(file(App.I, 1));
            openError = "";
            return true;
        } catch (Throwable t) {
            openError = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " : " + t.getMessage());
            graph = null;
            index = null;
            return false;
        }
    }

    /** Après un nouveau téléchargement : on relira les fichiers. */
    private synchronized void forget() {
        graph = null;
        router = null;
        index = null;
    }

    // ---------- Dernières destinations ----------

    /** Une destination : nom, précision (ville, catégorie), position. */
    static final class Place {
        String name, sub;
        double lat, lon;

        Place(String name, String sub, double lat, double lon) {
            this.name = name;
            this.sub = sub;
            this.lat = lat;
            this.lon = lon;
        }
    }

    static java.util.ArrayList<Place> recents() {
        java.util.ArrayList<Place> l = new java.util.ArrayList<>();
        try {
            JSONArray a = new JSONArray(P.s(P.NAV_RECENT, "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                l.add(new Place(o.getString("n"), o.optString("s"), o.getDouble("la"), o.getDouble("lo")));
            }
        } catch (Exception ignored) { }
        return l;
    }

    static void addRecent(Place p) {
        java.util.ArrayList<Place> l = recents();
        JSONArray a = new JSONArray();
        try {
            a.put(new JSONObject().put("n", p.name).put("s", p.sub).put("la", p.lat).put("lo", p.lon));
            int k = 1;
            for (Place o : l) {
                if (k >= 8) break;
                if (o.name.equals(p.name) && o.sub.equals(p.sub)) continue;
                a.put(new JSONObject().put("n", o.name).put("s", o.sub).put("la", o.lat).put("lo", o.lon));
                k++;
            }
        } catch (Exception ignored) { }
        P.put(P.NAV_RECENT, a.toString());
    }
}
