package be.pa.launcher208;

import java.util.Calendar;
import java.util.Locale;
import java.util.Random;
import java.util.TimeZone;

/**
 * Essais de solidité sur ordinateur (sans Android) : on envoie aux calculs du GPS des millions de valeurs
 * normales, bizarres et absurdes, et on vérifie que rien ne lance d'erreur et que tout ce qui sort reste un
 * nombre valable. Plus quelques situations réelles : tunnel, saut du GPS, retour après un parking couvert.
 *
 * javac -d /tmp/fuzz app/src/main/java/be/pa/launcher208/{Speedo,Glide,Nmea,JumpFilter}.java outils/tests/Fuzz.java
 * java -cp /tmp/fuzz be.pa.launcher208.Fuzz
 */
public class Fuzz {
    static int fails, checks;
    static final StringBuilder out = new StringBuilder();

    static void ok(boolean c, String what) {
        checks++;
        if (!c) {
            fails++;
            if (fails < 60) say("  ÉCHEC : " + what);
        }
    }

    static void say(String s) {
        System.out.println(s);
        out.append(s).append('\n');
    }

    static boolean finite(double d) { return !Double.isNaN(d) && !Double.isInfinite(d); }

    public static void main(String[] a) {
        long t0 = System.currentTimeMillis();
        nmea();
        jumps();
        speedo();
        glide();
        tunnel();
        say(String.format(Locale.ROOT, "%n%d vérifications, %d échecs (%.1f s)", checks, fails, (System.currentTimeMillis() - t0) / 1000.0));
        say(fails == 0 ? "RÉSULTAT : OK" : "RÉSULTAT : ÉCHEC");
        if (fails > 0) System.exit(1);
    }

    // ---------------------------------------------------------------- NMEA
    static String rmc(long utcMs, double lat, double lon, double mps, double course) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.setTimeInMillis(utcMs);
        double alat = Math.abs(lat), alon = Math.abs(lon);
        int dlat = (int) alat, dlon = (int) alon;
        String body = String.format(Locale.ROOT, "GPRMC,%02d%02d%02d.%02d,A,%02d%07.4f,%s,%03d%07.4f,%s,%.2f,%.1f,%02d%02d%02d,,,A",
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND), c.get(Calendar.MILLISECOND) / 10,
                dlat, (alat - dlat) * 60, lat >= 0 ? "N" : "S", dlon, (alon - dlon) * 60, lon >= 0 ? "E" : "W",
                mps / 0.514444, course, c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.MONTH) + 1, c.get(Calendar.YEAR) % 100);
        int cs = 0;
        for (int i = 0; i < body.length(); i++) cs ^= body.charAt(i);
        return "$" + body + String.format(Locale.ROOT, "*%02X", cs);
    }

    static void nmea() {
        say("== Trames GPS (NMEA) ==");
        Random r = new Random(208);
        // 1. trames correctes : bien lues
        int good = 0;
        for (int i = 0; i < 20000; i++) {
            long t = 1735689600000L + (long) (r.nextDouble() * 4e10);
            t -= t % 10;
            double v = r.nextDouble() * 60;
            double[] p = Nmea.rmc(rmc(t, 50.45 + r.nextGaussian(), 3.95 + r.nextGaussian(), v, r.nextDouble() * 360));
            boolean g = p != null && Math.abs(p[0] - t) < 1 && Math.abs(p[1] * 0.514444 - v) < 0.01;
            if (g) good++;
            else ok(false, "trame correcte mal lue : " + rmc(t, 50.45, 3.95, v, 0));
        }
        ok(good == 20000, "trames correctes lues : " + good + "/20000");
        say("  20000 trames correctes : " + good + " bien lues");
        // 2. trames abîmées de toutes les façons : jamais d'erreur, et jamais de valeur impossible
        String base = rmc(1767052800000L, 50.4542, 3.9567, 13.9, 90);
        String alpha = "$GPRMC,.-+*0123456789ANSEWVNaInfity\u0000\u00e9 \n";
        int n = 0, read = 0;
        for (int i = 0; i < 400000; i++) {
            String m;
            switch (i % 5) {
                case 0: { // caractères au hasard
                    StringBuilder b = new StringBuilder();
                    int len = r.nextInt(120);
                    for (int k = 0; k < len; k++) b.append(alpha.charAt(r.nextInt(alpha.length())));
                    m = b.toString();
                    break;
                }
                case 1: { // trame correcte, quelques caractères changés
                    char[] c = base.toCharArray();
                    for (int k = 0, nn = 1 + r.nextInt(4); k < nn; k++) c[r.nextInt(c.length)] = alpha.charAt(r.nextInt(alpha.length()));
                    m = new String(c);
                    break;
                }
                case 2: // trame coupée
                    m = base.substring(0, r.nextInt(base.length() + 1));
                    break;
                case 3: { // un champ remplacé (sans somme de contrôle : elle n'est pas obligatoire)
                    String[] f = base.substring(0, base.indexOf('*')).split(",", -1);
                    String[] w = {"", "NaN", "Infinity", "-Infinity", "-1", "1e400", "999999999999", "0x1F", "  ", "1,2", "٣"};
                    f[r.nextInt(f.length)] = w[r.nextInt(w.length)];
                    StringBuilder b = new StringBuilder();
                    for (int k = 0; k < f.length; k++) b.append(k > 0 ? "," : "").append(f[k]);
                    m = b.toString();
                    break;
                }
                default: { // trame énorme
                    StringBuilder b = new StringBuilder("$GPRMC");
                    for (int k = 0, nn = r.nextInt(3000); k < nn; k++) b.append(',').append(r.nextInt(10));
                    m = b.toString();
                }
            }
            n++;
            try {
                double[] p = Nmea.rmc(m);
                if (p != null) {
                    read++;
                    ok(p.length == 2 && finite(p[0]) && finite(p[1]) && p[1] >= 0 && p[1] <= 200, "valeur impossible lue dans « " + m + " »");
                }
            } catch (Throwable t) {
                ok(false, "erreur " + t + " sur « " + m + " »");
            }
        }
        String[] mustFail = {null, "", "$", "$GPRMC", base.replace(",27.02,", ",x,"), "$GPRMC,,V,,,,,,,,,,N*53",
                "$GPRMC,120000.00,A,5027.0000,N,00357.0000,E,NaN,90.0,301226,,,A",
                "$GPRMC,120000.00,A,5027.0000,N,00357.0000,E,Infinity,90.0,301226,,,A",
                "$GPRMC,120000.00,A,5027.0000,N,00357.0000,E,-3,90.0,301226,,,A",
                "$GPRMC,999999.99,A,5027.0000,N,00357.0000,E,10,90.0,301226,,,A",
                "$GPRMC,120000.00,A,5027.0000,N,00357.0000,E,10,90.0,991399,,,A",
                base.substring(0, base.length() - 2) + "00"};
        for (String m : mustFail) ok(Nmea.rmc(m) == null, "trame fausse acceptée : " + m);
        say("  " + n + " trames abîmées : aucune erreur, " + read + " encore lisibles (valeurs vérifiées), " + mustFail.length + " cas connus refusés");
    }

    // ---------------------------------------------------------------- sauts du GPS
    static double[] moveM(double lat, double lon, double north, double east) {
        return new double[]{lat + north / 110540.0, lon + east / (111320.0 * Math.cos(Math.toRadians(lat)))};
    }

    static void jumps() {
        say("== Positions folles (sauts du GPS) ==");
        double la = 50.4542, lo = 3.9567;
        // conduite normale à 130 km/h, 1 et 10 positions/s : rien d'écarté
        for (int hz : new int[]{1, 10}) {
            JumpFilter f = new JumpFilter();
            int rej = 0;
            for (int i = 0; i < 600; i++) {
                double[] p = moveM(la, lo, i * 36.1 / hz, 0);
                if (f.reject(i * 1000.0 / hz, p[0], p[1], 5, 36.1)) rej++;
            }
            ok(rej == 0, "autoroute " + hz + " Hz : " + rej + " positions écartées à tort");
        }
        // un saut de 500 m au milieu : écarté, la suivante acceptée
        JumpFilter f = new JumpFilter();
        for (int i = 0; i < 10; i++) f.reject(i * 1000, moveM(la, lo, i * 14, 0)[0], lo, 5, 14);
        double[] j = moveM(la, lo, 140, 500);
        ok(f.reject(10000, j[0], j[1], 5, 14), "saut de 500 m accepté");
        ok(!f.reject(11000, moveM(la, lo, 154, 0)[0], lo, 5, 14), "bonne position après un saut écartée");
        // très imprécise juste après une bonne : écartée ; 11 s plus tard : acceptée
        ok(f.reject(12000, moveM(la, lo, 168, 0)[0], lo, 900, 14), "position à ±900 m acceptée juste après une bonne");
        ok(!f.reject(23500, moveM(la, lo, 330, 0)[0], lo, 900, 14), "position imprécise refusée même 11 s après la dernière bonne");
        // la position d'avant était fausse (puce qui démarre) : 3 positions d'accord ailleurs → acceptée
        JumpFilter g = new JumpFilter();
        g.reject(0, la, lo, 30, 0);
        double[] other = moveM(la, lo, 0, 2000);
        boolean r1 = g.reject(1000, other[0], other[1], 5, 0), r2 = g.reject(2000, other[0], other[1], 5, 0),
                r3 = g.reject(3000, other[0], other[1], 5, 0);
        ok(r1 && r2 && !r3, "nouvelle position confirmée 3 fois : " + r1 + "," + r2 + "," + r3);
        // sortie de tunnel / parking couvert : 300 m après 25 s sans GPS → acceptée
        JumpFilter h = new JumpFilter();
        h.reject(0, la, lo, 5, 12);
        double[] out = moveM(la, lo, 300, 0);
        ok(!h.reject(25000, out[0], out[1], 8, 12), "sortie de tunnel écartée à tort");
        // première position : toujours acceptée
        ok(!new JumpFilter().reject(5, -33.9, 18.4, 5000, Double.NaN), "première position écartée");
        // n'importe quoi : jamais d'erreur
        Random r = new Random(2026);
        JumpFilter z = new JumpFilter();
        double[] wild = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1, 0, 1e300, -1e300};
        int n = 0;
        for (int i = 0; i < 300000; i++) {
            double t = r.nextInt(8) == 0 ? wild[r.nextInt(wild.length)] : i * 100.0 + r.nextGaussian() * 500;
            double lat = r.nextInt(20) == 0 ? wild[r.nextInt(wild.length)] : la + r.nextGaussian() * 0.01;
            double lon = r.nextInt(20) == 0 ? wild[r.nextInt(wild.length)] : lo + r.nextGaussian() * 0.01;
            double acc = r.nextInt(5) == 0 ? wild[r.nextInt(wild.length)] : r.nextDouble() * 300;
            double v = r.nextInt(5) == 0 ? wild[r.nextInt(wild.length)] : r.nextDouble() * 50;
            try { z.reject(t, lat, lon, acc, v); n++; } catch (Throwable e) { ok(false, "erreur " + e); }
            if (r.nextInt(5000) == 0) z.reset();
        }
        ok(n == 300000, "positions au hasard sans erreur : " + n);
        say("  conduite normale, saut, imprécision, nouvelle position, tunnel, " + n + " positions au hasard : vérifiés");
    }

    // ---------------------------------------------------------------- vitesse affichée
    static void speedo() {
        say("== Vitesse affichée (valeurs absurdes) ==");
        Random r = new Random(47);
        double[] wild = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -5, 0, 1e9, 500};
        int calls = 0;
        for (int run = 0; run < 200; run++) {
            Speedo s = new Speedo();
            s.react(run % 3);
            double t = r.nextDouble() * 1e7, v = 10;
            for (int i = 0; i < 2000; i++) {
                int k = r.nextInt(40);
                if (k == 0) t -= r.nextDouble() * 10000;           // horloge qui recule
                else if (k == 1) t += r.nextDouble() * 60000;      // longue coupure
                else t += r.nextInt(4) == 0 ? 100 : 1000;
                v = Math.max(0, Math.min(55, v + r.nextGaussian()));
                double ms = r.nextInt(50) == 0 ? wild[r.nextInt(wild.length)] : t;
                double mps = r.nextInt(30) == 0 ? wild[r.nextInt(wild.length)] : v + r.nextGaussian() * 0.3;
                try {
                    s.onFix(ms, mps);
                    if (r.nextInt(10) == 0) s.retime(ms, ms - r.nextDouble() * 300);
                    double now = r.nextInt(30) == 0 ? wild[r.nextInt(wild.length)] : t + r.nextDouble() * 1500;
                    double e = s.mps(now);
                    int sh = s.shown(now, r.nextInt(7) - 1);
                    calls++;
                    ok(finite(e) && (e == -1 || (e >= 0 && e <= 130)), "vitesse impossible " + e + " (entrée " + mps + " à " + ms + ")");
                    ok(sh >= -1 && sh <= 480, "chiffre impossible " + sh);
                    ok(finite(s.noise()) && s.noise() >= 0, "bruit impossible " + s.noise());
                } catch (Throwable ex) {
                    ok(false, "erreur " + ex);
                }
                if (r.nextInt(3000) == 0) s.reset();
            }
        }
        say("  " + calls + " calculs avec horloge qui recule, coupures, NaN, valeurs énormes : vérifiés");
    }

    // ---------------------------------------------------------------- voiture sur la carte
    static void glide() {
        say("== Voiture sur la carte (positions et routes bizarres) ==");
        Random r = new Random(5);
        int steps = 0;
        for (int run = 0; run < 300; run++) {
            Glide g = new Glide();
            double la = 50.45 + r.nextGaussian() * 0.5, lo = 3.95 + r.nextGaussian() * 0.5;
            double t = 1000, head = r.nextDouble() * 360, v = r.nextDouble() * 35;
            for (int i = 0; i < 120; i++) {
                double dt = r.nextInt(15) == 0 ? r.nextDouble() * 40 : (r.nextBoolean() ? 1 : 0.1);
                if (r.nextInt(40) == 0) dt = -r.nextDouble() * 5; // mesure en retard
                t += dt * 1000;
                v = Math.max(0, Math.min(40, v + r.nextGaussian() * 2));
                head += r.nextGaussian() * 20;
                double[] p = moveM(la, lo, Math.cos(Math.toRadians(head)) * v * Math.max(0, dt), Math.sin(Math.toRadians(head)) * v * Math.max(0, dt));
                if (r.nextInt(30) == 0) p = moveM(la, lo, r.nextGaussian() * 3000, r.nextGaussian() * 3000); // saut
                if (r.nextInt(80) == 0) p = moveM(la, lo, 0.5 * 110540, 0); // très loin (nouvelle origine)
                la = p[0];
                lo = p[1];
                double[][] path = randomPath(r, la, lo, head);
                try {
                    g.onFix(t, la, lo, r.nextInt(20) == 0 ? 0 : v, r.nextBoolean(), head, r.nextBoolean(),
                            path == null ? null : path[0], path == null ? null : path[1]);
                    for (int k = 0, nn = r.nextInt(40); k < nn; k++) {
                        double now = t + k * 16.7 + (r.nextInt(50) == 0 ? -5000 : 0);
                        g.step(now);
                        g.estimating(now);
                        steps++;
                        boolean fin = finite(g.lat()) && finite(g.lon()) && finite(g.heading()) && finite(g.speed());
                        ok(fin, "voiture hors carte : " + g.lat() + "," + g.lon() + " cap " + g.heading() + " vitesse " + g.speed());
                        if (!fin) break;
                        ok(Math.abs(g.lat()) <= 90 && Math.abs(g.lon()) <= 180, "position impossible " + g.lat() + "," + g.lon());
                    }
                } catch (Throwable ex) {
                    ok(false, "erreur " + ex + " (essai " + run + ", position " + i + ")");
                    break;
                }
            }
        }
        say("  " + steps + " images avec sauts, routes vides, points en double, demi-tours, retards : vérifiées");
    }

    /** Route devant la voiture : normale, vide, un seul point, points en double, zigzag, très longue, ou rien. */
    static double[][] randomPath(Random r, double la, double lo, double head) {
        int kind = r.nextInt(8);
        if (kind == 0) return null;
        if (kind == 1) return new double[][]{{}, {}};
        if (kind == 2) return new double[][]{{la}, {lo}};
        if (kind == 3) return new double[][]{{la, la, la}, {lo, lo, lo}};
        if (kind == 4) return new double[][]{{la, la + 0.001}, {lo}}; // longueurs différentes
        int n = kind == 7 ? 400 : 2 + r.nextInt(20);
        double[] pl = new double[n], po = new double[n];
        double h = head, x = 0, y = 0;
        for (int i = 0; i < n; i++) {
            double[] p = moveM(la, lo, y, x);
            pl[i] = p[0];
            po[i] = p[1];
            if (kind == 5 && r.nextInt(3) == 0) continue; // point en double
            h += kind == 6 ? (i % 2 == 0 ? 170 : -170) : r.nextGaussian() * 15;
            double len = kind == 7 ? 5 : r.nextDouble() * 60;
            x += Math.sin(Math.toRadians(h)) * len;
            y += Math.cos(Math.toRadians(h)) * len;
        }
        return new double[][]{pl, po};
    }

    // ---------------------------------------------------------------- tunnel
    static void tunnel() {
        tunnel(false);
        tunnel(true);
        tunnelCorner();
        tunnelCurve();
        // à l'arrêt ou sans route connue : la voiture ne part pas toute seule
        double la = 50.4542, lo = 3.9567;
        Glide s = new Glide();
        s.onFix(0, la, lo, 0, true, 0, false, null, null);
        for (int f = 0; f < 600; f++) s.step(f * 50.0);
        double moved = Math.hypot((s.lat() - la) * 110540.0, (s.lon() - lo) * 111320.0 * Math.cos(Math.toRadians(la)));
        ok(moved < 1, String.format(Locale.ROOT, "voiture à l'arrêt partie seule de %.1f m", moved));
        say(String.format(Locale.ROOT, "  à l'arrêt sans GPS pendant 30 s : déplacement %.2f m", moved));
    }

    /**
     * GPS perdu juste avant un carrefour, sans navigation : la route la plus droite tourne à angle droit à
     * 100 m. La voiture affichée ne doit pas prendre ce virage au hasard : elle s'arrête au plus au carrefour.
     * Avec la navigation (la route est l'itinéraire), elle le prend.
     */
    static void tunnelCorner() {
        say("== GPS perdu avant un carrefour (route qui tourne à 90° à 100 m) ==");
        double la = 50.4542, lo = 3.9567, v = 13.9;
        for (boolean nav : new boolean[]{false, true}) {
            Glide g = new Glide();
            double maxN = 0, maxE = 0;
            for (int i = 0; i <= 8; i++) {
                double s = i * v - 111.2; // à i = 8 : 0 m, le carrefour est 100 m plus loin
                int n = 40;
                double[] pl = new double[n], po = new double[n];
                for (int k = 0; k < n; k++) {
                    double d = s + k * 10; // le long de la route : nord jusqu'à 100 m, puis est
                    double[] p = d <= 100 ? moveM(la, lo, d, 0) : moveM(la, lo, 100, d - 100);
                    pl[k] = p[0];
                    po[k] = p[1];
                }
                g.onFix(i * 1000.0, pl[0], po[0], v, true, 0, true, pl, po, nav);
                for (int f = 0; f < 60; f++) g.step(i * 1000.0 + f * 16.7);
            }
            for (int f = 0; f < 60 * 20; f++) {
                g.step(8000 + f * 16.7);
                maxN = Math.max(maxN, (g.lat() - la) * 110540.0);
                maxE = Math.max(maxE, (g.lon() - lo) * 111320.0 * Math.cos(Math.toRadians(la)));
            }
            if (!nav) {
                ok(maxN <= 101 && maxE < 1, String.format(Locale.ROOT, "sans navigation, la voiture a pris le virage : %.0f m au nord, %.0f m à l'est", maxN, maxE));
                ok(maxN > 90, String.format(Locale.ROOT, "sans navigation, la voiture s'est arrêtée trop tôt : %.0f m", maxN));
            } else {
                ok(maxE > 50, String.format(Locale.ROOT, "avec la navigation, la voiture n'a pas suivi l'itinéraire : %.0f m à l'est", maxE));
            }
            say(String.format(Locale.ROOT, "  %s : avancée jusqu'à %.0f m au nord, %.0f m à l'est", nav ? "avec la navigation" : "sans navigation", maxN, maxE));
        }
    }

    /** Tunnel en longue courbe douce (90° sur 300 m), sans navigation : la voiture doit continuer dans la courbe. */
    static void tunnelCurve() {
        say("== Tunnel en courbe douce (90° sur 300 m), sans navigation ==");
        double la = 50.4542, lo = 3.9567, v = 13.9, r = 300 / (Math.PI / 2);
        Glide g = new Glide();
        double start = 0;
        for (int i = 0; i <= 5; i++) {
            double s0 = i * v - 5 * v; // à i = 5 : début de la courbe
            int n = 60;
            double[] pl = new double[n], po = new double[n];
            for (int k = 0; k < n; k++) {
                double d = s0 + k * 6, nn, ee;
                if (d <= 0) { nn = d; ee = 0; }
                else { double a = Math.min(d, 300) / r; nn = r * Math.sin(a); ee = r * (1 - Math.cos(a)); if (d > 300) ee += d - 300; }
                double[] p = moveM(la, lo, nn, ee);
                pl[k] = p[0];
                po[k] = p[1];
            }
            g.onFix(i * 1000.0, pl[0], po[0], v, true, 0, true, pl, po, false);
            for (int f = 0; f < 60; f++) g.step(i * 1000.0 + f * 16.7);
            start = Math.hypot((g.lat() - la) * 110540.0, (g.lon() - lo) * 111320.0 * Math.cos(Math.toRadians(la)));
        }
        for (int f = 0; f < 60 * 15; f++) g.step(5000 + f * 16.7);
        double nn = (g.lat() - la) * 110540.0, ee = (g.lon() - lo) * 111320.0 * Math.cos(Math.toRadians(la));
        double along = Math.atan2(nn, r - ee) * r; // distance parcourue dans la courbe
        ok(along > 150, String.format(Locale.ROOT, "dans la courbe, la voiture s'est arrêtée à %.0f m", along));
        say(String.format(Locale.ROOT, "  15 s sans GPS : %.0f m parcourus dans la courbe (vraie voiture : %.0f m)", along, 15 * v));
    }

    /** Vraie distance parcourue (m) au temps t (s) : 50 km/h, ou bouchon (ralentit à 7 km/h) dans le tunnel. */
    static double truthAt(double t, boolean jam) {
        double v = 13.9;
        if (!jam || t <= 10) return v * t;
        // freine à 2 m/s en 6 s, puis roule au pas
        double tb = Math.min(t - 10, 6), d = v * 10 + v * tb - (v - 2) / 12.0 * tb * tb;
        return d + 2 * Math.max(0, t - 16);
    }

    static void tunnel(boolean jam) {
        say(jam ? "== Tunnel avec bouchon : la voiture ralentit à 7 km/h sans GPS =="
                : "== Tunnel : 15 s sans GPS à 50 km/h sur une route connue ==");
        double la = 50.4542, lo = 3.9567, v = 13.9;
        // route droite vers le nord : 600 m
        int n = 61;
        double[] pl = new double[n], po = new double[n];
        Glide g = new Glide();
        double t = 0, lastAlong = -1, worstBack = 0, errEnd = 0, maxErr = 0;
        double ahead = 0, err2 = 0;
        int backSteps = 0;
        StringBuilder after = new StringBuilder();
        for (int i = 0; i <= 40; i++) {
            double s = truthAt(i, jam); // vraie distance parcourue au temps i (s)
            double vi = jam && i > 10 ? Math.max(2, (truthAt(i + 0.5, true) - truthAt(i - 0.5, true))) : v;
            if (i < 10 || i >= 25) {
                for (int k = 0; k < n; k++) {
                    double[] p = moveM(la, lo, s + k * 10, 0);
                    pl[k] = p[0];
                    po[k] = p[1];
                }
                double[] p = moveM(la, lo, s, 0);
                g.onFix(i * 1000.0, p[0], p[1], vi, true, 0, true, pl.clone(), po.clone());
            }
            for (int f = 0; f < 60; f++) {
                t = i * 1000.0 + f * 16.7;
                g.step(t);
                double along = (g.lat() - la) * 110540.0, truth = truthAt(t / 1000.0, jam);
                if (lastAlong >= 0 && along < lastAlong) {
                    worstBack = Math.max(worstBack, lastAlong - along);
                    if (lastAlong - along > 0.5) backSteps++;
                }
                if (f == 0 && i == 27) err2 = along - truth;
                lastAlong = along;
                if (t >= 10000 && t < 25000) ahead = Math.max(ahead, along - truth);
                if (f == 0 && (i == 27 || i == 30 || i == 35 || i == 40)) after.append(String.format(Locale.ROOT, " %d s : %+.0f m", i - 25, along - truth));
                if (t >= 10000 && t < 25000) {
                    maxErr = Math.max(maxErr, Math.abs(along - truth));
                    if (t > 24000) errEnd = along - truth;
                    ok(g.estimating(t) || t < 12000, "la voiture devrait avancer seule dans le tunnel à " + Math.round(t / 1000) + " s");
                }
            }
        }
        if (!jam) {
            ok(worstBack < 0.5, String.format(Locale.ROOT, "la voiture recule de %.1f m", worstBack));
            ok(maxErr < 60, String.format(Locale.ROOT, "écart trop grand dans le tunnel : %.0f m", maxErr));
        } else {
            // la voiture affichée était trop loin : elle revient d'un coup à sa vraie place (une seule fois)
            ok(Math.abs(err2) < 5, String.format(Locale.ROOT, "toujours %.0f m d'écart 2 s après la sortie", err2));
            ok(backSteps <= 1, "la voiture recule " + backSteps + " fois");
        }
        say(String.format(Locale.ROOT, "  pendant le tunnel : écart max %.0f m (au plus %.0f m devant), à la sortie %.0f m (négatif = en retard) ; recul max %.2f m",
                maxErr, Math.max(0, ahead), errEnd, worstBack));
        say("  après la sortie :" + after);
    }
}
