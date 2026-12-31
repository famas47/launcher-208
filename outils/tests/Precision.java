package be.pa.launcher208;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Banc d'essai de la précision (sur ordinateur) : des trajets sur les vraies rues de Mons, avec de vraies bandes, des
 * changements de bande, des feux, et un GPS réaliste : une position par seconde, une erreur de quelques mètres qui
 * dérive lentement, et surtout du RETARD (mesuré sur une vidéo dans la voiture : la vitesse arrive 2 s trop tard).
 * On compare la voiture affichée avec la vraie : bonne bande, bon côté de la route, bonne rue, retard dans les virages.
 *
 *   java ... be.pa.launcher208.Precision mons-routes.bin bandes.bin [nombre de trajets]
 */
public class Precision {
    interface Sys {
        void start(NavGraph g, Lanes l, double lagP, double lagV);
        void route(Router.Route r);
        void fix(double arrivalMs, double lat, double lon, double mps, double bearing, boolean bOk, double acc);
        boolean show(double ms, double[] out); // lat, lon, cap
        String info();
        double speed(double ms);
    }

    static NavGraph g;
    static Lanes lanes;
    static double lat0, lon0, kx, ky = 110540;

    /** Vraie voiture. */
    static final class Truth {
        double[] x, y, s, cx, cy;     // trajectoire vraie (tous les mètres), et ligne de la carte
        double[] vm, t;               // vitesse et moment à chaque mètre
        double[] lane;                // milieu de la vraie bande par rapport à la carte
        int[] n, right;               // bandes dans mon sens, bande comptée depuis la droite
        boolean[] two;                // route à double sens
        double[] lw;
        double[] stop;                // durée d'arrêt à ce mètre
        double end;
        double[] at(double time) {    // x, y, cap, vitesse, indice
            int lo = 0, hi = t.length - 2;
            if (time <= 0) time = 0;
            while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (t[m] <= time) lo = m; else hi = m - 1; }
            double d = t[lo + 1] - t[lo] - stop[lo], f = d <= 0 ? 0 : Math.max(0, Math.min(1, (time - t[lo] - stop[lo]) / d));
            boolean halted = time < t[lo] + stop[lo] || time >= t[t.length - 1];
            int a = Math.max(0, lo - 3), b = Math.min(x.length - 1, lo + 4);
            return new double[]{x[lo] + f * (x[lo + 1] - x[lo]), y[lo] + f * (y[lo + 1] - y[lo]),
                    Math.toDegrees(Math.atan2(x[b] - x[a], y[b] - y[a])), halted ? 0 : vm[lo] + f * (vm[lo + 1] - vm[lo]), lo + f};
        }
    }

    static Lanes.Info info(int s) {
        RoadMatch m = new RoadMatch(g);
        RoadMatch.Geo q = m.geo(s);
        double[] c = new double[3];
        RoadMatch.point(q, q.len() / 2, c);
        int e = s >> 1;
        return lanes.at(c[0], c[1], c[2], g.rank(e), !(g.fwd(e) && g.bwd(e)), g.link(e));
    }

    static Truth truth(Router.Route r, Random rnd) {
        // 1. ligne de la carte, un point par mètre
        int n = (int) r.meters;
        double[] cx = new double[n], cy = new double[n];
        int[] ed = new int[n];
        for (int i = 0, k = 0, e = 0; i < n; i++) {
            while (k + 2 < r.cum.length && r.cum[k + 1] < i) k++;
            while (e + 1 < r.edges.length && r.edgeFirstPoint[e + 1] <= k) e++;
            double f = (i - r.cum[k]) / Math.max(1e-6, r.cum[k + 1] - r.cum[k]);
            cx[i] = (r.lon[k] + f * (r.lon[k + 1] - r.lon[k]) - lon0) * kx;
            cy[i] = (r.lat[k] + f * (r.lat[k + 1] - r.lat[k]) - lat0) * ky;
            ed[i] = e;
        }
        cx = smooth(cx, 5);
        cy = smooth(cy, 5);
        Truth t = new Truth();
        t.cx = cx; t.cy = cy;
        t.x = new double[n]; t.y = new double[n]; t.s = new double[n]; t.lane = new double[n]; t.n = new int[n];
        t.right = new int[n]; t.two = new boolean[n]; t.lw = new double[n];
        // 2. bande : à droite le plus souvent, celle qu'il faut avant un virage, quelques changements
        Lanes.Info[] in = new Lanes.Info[r.edges.length];
        for (int e = 0; e < in.length; e++) in[e] = info(r.edges[e]);
        RoadMatch rm = new RoadMatch(g);
        int right = 0;
        double[] off = new double[n];
        double wander = 0;
        int lastE = -1, hold = 0;
        for (int i = 0; i < n; i++) {
            int e = ed[i];
            Lanes.Info q = in[e];
            if (e != lastE) {
                if (lastE >= 0) {
                    double a = 0;
                    for (int k = lastE; k < e; k++) a += Glide.wrap(rm.startHead(r.edges[k + 1]) - rm.endHead(r.edges[k]));
                    if (a > 40) right = q.n > 1 && rnd.nextDouble() < 0.2 ? 1 : 0;
                    else if (a < -40) right = q.n > 1 && rnd.nextDouble() < 0.5 ? 1 : 0;
                    else if (in[lastE].n == 1 && q.n > 1) right = rnd.nextDouble() < 0.4 ? 1 : 0;
                }
                lastE = e;
            }
            if (--hold < 0 && q.n > 1 && rnd.nextDouble() < 1 / 350.0) { right = Math.max(0, Math.min(q.n - 1, right + (rnd.nextBoolean() ? 1 : -1))); hold = 80; }
            // manœuvre dans moins de 120 m : une bande qui la permet
            int move = 0;
            for (int k = e; k + 1 < in.length && move == 0; k++) {
                double end = r.cum[r.edgeFirstPoint[k + 1]];
                if (end > i + 120) break;
                double a = Glide.wrap(rm.startHead(r.edges[k + 1]) - rm.endHead(r.edges[k]));
                move = a > 35 ? Lanes.RIGHT : a < -35 ? Lanes.LEFT : rm.junction(r.edges[k]) ? Lanes.THROUGH : 0;
            }
            right = Math.min(right, q.n - 1);
            if (move != 0 && !q.allows(q.n - 1 - right, move)) {
                int b = -1;
                for (int k = 0; k < q.n; k++) if (q.allows(k, move) && !q.bus(k) && (b < 0 || Math.abs(q.n - 1 - k - right) < Math.abs(b - right))) b = q.n - 1 - k;
                if (b >= 0) right = b;
            }
            while (right < q.n - 1 && q.bus(q.n - 1 - right)) right++;
            t.n[i] = q.n;
            t.right[i] = right;
            t.two[i] = q.opp > 0;
            t.lw[i] = q.lw;
            t.lane[i] = q.center(q.n - 1 - right);
            off[i] = t.lane[i];
        }
        off = smooth(smooth(off, 14), 14); // un changement de bande dure 40 à 50 m
        // 3. trajectoire : décalée, un peu de flottement dans la bande, et la carte n'est jamais parfaite
        double mapE = 0.5 * rnd.nextGaussian(), mapN = 0.5 * rnd.nextGaussian();
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - 3), b = Math.min(n - 1, i + 3);
            double dx = cx[b] - cx[a], dy = cy[b] - cy[a], l = Math.max(0.01, Math.hypot(dx, dy));
            wander = wander * 0.98 + 0.05 * rnd.nextGaussian();
            t.x[i] = cx[i] + dy / l * (off[i] + wander) + mapE;
            t.y[i] = cy[i] - dx / l * (off[i] + wander) + mapN;
        }
        t.x = smooth(t.x, 3);
        t.y = smooth(t.y, 3);
        for (int i = 1; i < n; i++) t.s[i] = t.s[i - 1] + Math.hypot(t.x[i] - t.x[i - 1], t.y[i] - t.y[i - 1]);
        // 4. vitesse : limitation, virages, feux
        double[] v = new double[n];
        t.stop = new double[n];
        for (int i = 0; i < n; i++) {
            int e = r.edges[ed[i]] >> 1, lim = g.limit(e, r.edges[ed[i]] & 1);
            v[i] = Math.min(lim > 0 ? lim : 50, 90) / 3.6 * 0.93;
            int a = Math.max(0, i - 6), b = Math.min(n - 1, i + 6);
            double k = Math.abs(Math.toRadians(Glide.wrap(Math.toDegrees(Math.atan2(t.x[b] - t.x[i], t.y[b] - t.y[i]) - Math.atan2(t.x[i] - t.x[a], t.y[i] - t.y[a]))))) / 6;
            if (k > 1e-3 && a < i && b > i) v[i] = Math.min(v[i], Math.max(3, Math.sqrt(2.3 / k)));
            if (i > 40 && ed[i] != ed[i - 1] && rm.junction(r.edges[ed[i - 1]])) {
                double u = rnd.nextDouble();
                if (u < 0.12) { v[Math.max(0, i - 7)] = 0; t.stop[Math.max(0, i - 7)] = 4 + 16 * rnd.nextDouble(); }
                else if (u < 0.35) for (int j = Math.max(0, i - 8); j < i; j++) v[j] = Math.min(v[j], 5 + 3 * rnd.nextDouble()); // priorité de droite
            }
        }
        v[0] = 0;
        v[n - 1] = 0;
        for (int i = 1; i < n; i++) v[i] = Math.min(v[i], Math.sqrt(v[i - 1] * v[i - 1] + 2 * 1.7));
        for (int i = n - 2; i >= 0; i--) v[i] = Math.min(v[i], Math.sqrt(v[i + 1] * v[i + 1] + 2 * 1.9));
        t.vm = v;
        t.t = new double[n];
        for (int i = 1; i < n; i++) t.t[i] = t.t[i - 1] + t.stop[i - 1] + (t.s[i] - t.s[i - 1]) / Math.max(0.35, (v[i] + v[i - 1]) / 2);
        t.end = t.t[n - 1];
        return t;
    }

    static double[] smooth(double[] u, int h) {
        int n = u.length;
        double[] r = new double[n], c = new double[n + 1];
        for (int i = 0; i < n; i++) c[i + 1] = c[i] + u[i];
        for (int i = 0; i < n; i++) { int k = Math.min(h, Math.min(i, n - 1 - i)); r[i] = (c[i + k + 1] - c[i - k]) / (2 * k + 1); }
        return r;
    }

    static double pct(List<Double> l, double p) { if (l.isEmpty()) return 0; Collections.sort(l); return l.get(Math.min(l.size() - 1, (int) (l.size() * p))); }

    static double lagP = 0.9, lagV = 2.1;
    static boolean VERBOSE;
    static double LANE;
    static final java.util.TreeMap<String, Integer> CONF = new java.util.TreeMap<>();

    /** nav : 0 navigation, 1 sans itinéraire, 2 itinéraire différent de la vraie route (virage raté). */
    static String run(Sys sys, int nav, int count, double sigma, long seed) {
        long mult = 0, okLane = 0, two = 0, okSide = 0, all = 0, offRoad = 0, jump = 0;
        ArrayList<Double> al = new ArrayList<>(), si = new ArrayList<>(), td = new ArrayList<>(), sa = new ArrayList<>();
        Router ro = new Router(g);
        Random rs = new Random(seed);
        double sec = 0, vs = 0;
        long vn = 0;
        int trips = 0, turns = 0, missed = 0;
        while (trips < count) {
            Random rnd = new Random(rs.nextLong());
            Router.Route r = randomRoute(ro, rnd);
            if (r == null) continue;
            trips++;
            Truth t = truth(r, rnd);
            Router.Route shown = nav == 0 ? r : null;
            if (nav == 2) { // l'appli suit un autre itinéraire : la voiture ne tourne pas où il tourne
                shown = detour(ro, r, rnd);
                if (shown == null) { trips--; continue; }
            }
            sys.start(g, lanes, lagP, lagV);
            sys.route(shown);
            double be = sigma * rnd.nextGaussian(), bn = sigma * rnd.nextGaussian(), ph = rnd.nextDouble();
            double q = Math.exp(-1 / 90.0), qq = sigma * Math.sqrt(1 - q * q);
            ArrayList<double[]> hist = new ArrayList<>();
            double[] o = new double[3], prev = null;
            double next = ph;
            for (double c = 0; c < t.end + 1; c += 0.05) {
                while (next <= c) {
                    double[] p = t.at(next - lagP), vv = t.at(next - lagV);
                    be = be * q + qq * rnd.nextGaussian();
                    bn = bn * q + qq * rnd.nextGaussian();
                    double mps = Math.max(0, vv[3] + 0.1 * rnd.nextGaussian());
                    if (mps < 0.5) mps = 0;
                    double b = vv[2] + (0.6 + 4 / Math.max(1, vv[3])) * rnd.nextGaussian();
                    sys.fix(next * 1000 + 1e6, lat0 + (p[1] + bn + 0.35 * rnd.nextGaussian()) / ky, lon0 + (p[0] + be + 0.35 * rnd.nextGaussian()) / kx,
                            mps, Glide.norm(b), mps > 0.9, 4 + rnd.nextDouble() * 2);
                    next += 1;
                }
                if (!sys.show(c * 1000 + 1e6, o)) continue;
                double x = (o[1] - lon0) * kx, y = (o[0] - lat0) * ky;
                double[] p = t.at(c);
                if (prev != null && Math.hypot(x - prev[0], y - prev[1]) > 4) jump++;
                prev = new double[]{x, y};
                hist.add(new double[]{c, o[2], p[2], p[4]});
                if (System.getProperty("trace") != null && Math.abs(c * 2 - Math.round(c * 2)) < 0.02) System.out.printf(Locale.ROOT, "t=%.1f vrai cap %.0f v %.1f | affiché %.0f à %.1f m%n", c, Glide.norm(p[2]), p[3], o[2], Math.hypot(x - p[0], y - p[1]));
                if (c < 12) continue; // les premières secondes : le GPS apprend
                // écart avec la vraie trajectoire : le long, et de côté
                int i0 = (int) p[4], bi = i0;
                double bd = 1e9;
                for (int i = Math.max(1, i0 - 45); i < Math.min(t.x.length - 1, i0 + 45); i++) {
                    double d = Math.hypot(t.x[i] - x, t.y[i] - y);
                    if (d < bd) { bd = d; bi = i; }
                }
                double dx = t.x[bi + 1 < t.x.length ? bi + 1 : bi] - t.x[bi - 1], dy = t.y[bi + 1 < t.x.length ? bi + 1 : bi] - t.y[bi - 1], l = Math.max(0.01, Math.hypot(dx, dy));
                double side = ((x - t.x[bi]) * dy - (y - t.y[bi]) * dx) / l;
                if (p[3] < 0.5) continue;
                all++;
                double sv = sys.speed(c * 1000 + 1e6);
                if (sv >= 0) { double z = (sv - p[3]) * 3.6; vs += z * z; vn++; }
                sec += 0.05;
                al.add(Math.abs(t.s[bi] - t.s[i0]));
                sa.add(t.s[bi] - t.s[i0]);
                si.add(Math.abs(side));
                if (bd > 7) offRoad++;
                boolean steady = bi > 25 && bi + 25 < t.n.length && t.n[bi - 25] == t.n[bi + 25] && t.right[bi - 25] == t.right[bi + 25];
                if (t.n[bi] > 1 && steady) {
                    mult++;
                    if (Math.abs(side) < t.lw[bi] / 2) okLane++;
                    if (VERBOSE) { String key = t.n[bi] + " bandes" + (t.two[bi] ? " +face" : "") + ", vraie " + t.right[bi] + " → affichée " + Math.round(t.right[bi] - side / t.lw[bi]); Integer z = CONF.get(key); CONF.put(key, z == null ? 1 : z + 1); }
                }
                if (t.two[bi] && steady) {
                    two++;
                    double ddx = t.cx[Math.min(t.cx.length - 1, bi + 2)] - t.cx[Math.max(0, bi - 2)], ddy = t.cy[Math.min(t.cx.length - 1, bi + 2)] - t.cy[Math.max(0, bi - 2)], ll = Math.max(0.01, Math.hypot(ddx, ddy));
                    double off = ((x - t.cx[bi]) * ddy - (y - t.cy[bi]) * ddx) / ll;
                    if (off > 0.4) okSide++;
                }
            }
            // virages : quand le cap affiché atteint-il la moitié du virage, par rapport à la vraie voiture ?
            for (int i = 200; i + 60 < hist.size(); i++) {
                double a = Glide.wrap(at(hist, i + 40)[2] - at(hist, i - 40)[2]);
                if (Math.abs(a) < 60) continue;
                // milieu du vrai virage
                double h0 = at(hist, i - 40)[2], mid = h0 + a / 2;
                int m = i - 40;
                while (m < i + 40 && Math.abs(Glide.wrap(at(hist, m)[2] - h0)) < Math.abs(a) / 2) m++;
                double best = Double.NaN;
                for (int k = Math.max(1, m - 80); k < Math.min(hist.size(), m + 200); k++)
                    if (Glide.wrap(at(hist, k)[1] - mid) * Math.signum(a) >= 0 && Glide.wrap(at(hist, k)[1] - mid) * Math.signum(a) < 90) { best = (k - m) * 0.05; break; }
                turns++;
                if (Double.isNaN(best)) missed++; else td.add(best);
                i += 160;
            }
            if (VERBOSE && System.getProperty("bandes") == null) System.out.println("  trajet " + trips + " " + sys.info());
        }
        LANE = 100.0 * okLane / Math.max(1, mult);
        return String.format(Locale.ROOT, "bonne bande %3.0f %% | bon côté %3.0f %% | hors de sa rue %4.1f %% | le long : moyenne %+.1f m, écart 50%% %.1f 95%% %.1f m | de côté 50%% %.1f 95%% %.1f m | virages : retard 50%% %+.1f s 90%% %+.1f s (%d) | sauts %d | vitesse ±%.1f km/h",
                100.0 * okLane / Math.max(1, mult), 100.0 * okSide / Math.max(1, two), 100.0 * offRoad / Math.max(1, all), mean(sa), pct(al, .5), pct(al, .95), pct(si, .5), pct(si, .95), pct(td, .5), pct(td, .9), turns, jump, Math.sqrt(vs / Math.max(1, vn)));
    }

    static double mean(List<Double> l) { double s = 0; for (double d : l) s += d; return s / Math.max(1, l.size()); }

    static double[] at(List<double[]> h, int i) { return h.get(Math.max(0, Math.min(h.size() - 1, i))); }

    static Router.Route randomRoute(Router ro, Random rnd) {
        for (int k = 0; k < 40; k++) {
            // la moitié des trajets passent par les boulevards (plusieurs bandes)
            double la = 50.4535 + 0.011 * rnd.nextGaussian(), lo = 3.955 + 0.017 * rnd.nextGaussian();
            double a = rnd.nextDouble() * 6.28, d = 1500 + 2500 * rnd.nextDouble();
            Router.Snap f = ro.snap(la, lo, 120, Double.NaN), t = ro.snap(la + d * Math.cos(a) / ky, lo + d * Math.sin(a) / kx, 200, Double.NaN);
            if (f == null || t == null || f.edge == t.edge) continue;
            Router.Route r = ro.route(f, t, Double.NaN);
            if (r != null && r.meters > 1200 && r.meters < 6000) return r;
        }
        return null;
    }

    /** Un itinéraire vers ailleurs, qui quitte la vraie route après quelques centaines de mètres. */
    static Router.Route detour(Router ro, Router.Route r, Random rnd) {
        for (int k = 0; k < 20; k++) {
            int i = r.lat.length / 3 + rnd.nextInt(Math.max(1, r.lat.length / 3));
            double a = rnd.nextDouble() * 6.28;
            Router.Snap f = ro.snap(r.lat[0], r.lon[0], 30, Double.NaN), t = ro.snap(r.lat[i] + 700 * Math.cos(a) / ky, r.lon[i] + 700 * Math.sin(a) / kx, 200, Double.NaN);
            if (f == null || t == null) continue;
            Router.Route q = ro.route(f, t, Double.NaN);
            if (q == null || q.edges.length < 6) continue;
            int c = 0;
            while (c < q.edges.length && c < r.edges.length && q.edges[c] == r.edges[c]) c++;
            if (c >= 4 && c < q.edges.length - 1 && c < r.edges.length - 6 && r.cum[r.edgeFirstPoint[c]] > 300) return q;
        }
        return null;
    }

    public static void main(String[] a) throws Exception {
        g = new NavGraph(new File(a[0]));
        lanes = Lanes.read(new FileInputStream(a[1]));
        int n = a.length > 2 ? Integer.parseInt(a[2]) : 40;
        if (a.length > 3) lagP = Double.parseDouble(a[3]);
        if (a.length > 4) lagV = Double.parseDouble(a[4]);
        VERBOSE = System.getProperty("v") != null;
        lat0 = 50.4535;
        lon0 = 3.955;
        kx = 111320 * Math.cos(Math.toRadians(lat0));
        Sys s = (Sys) Class.forName("be.pa.launcher208." + System.getProperty("sys", "Precision$Nouveau")).getDeclaredConstructor().newInstance();
        if (System.getProperty("bandes") != null) { // réglage des bandes : seulement ce chiffre
            StringBuilder b = new StringBuilder();
            for (double q : new double[]{1.5, 2.5, 4}) { run(s, 0, n, q, 77); b.append(String.format(Locale.ROOT, " %.1f", LANE)); }
            System.out.println(b);
            for (java.util.Map.Entry<String, Integer> e : CONF.entrySet()) System.out.println("  " + e.getKey() + " : " + e.getValue() / 20 + " s");
            return;
        }
        String[] names = {"navigation", "sans itinéraire", "virage raté"};
        double[] sg = {1.5, 2.5, 4};
        for (int k = Integer.getInteger("de", 0); k < 3; k++)
            for (double q : k == 0 ? sg : new double[]{2.5})
                System.out.printf(Locale.ROOT, "%-16s GPS ±%.1f m : %s%n", names[k], q, run(s, k, n, q, 208 + k));
    }

    /** L'appli actuelle. */
    public static final class Nouveau implements Sys {
        Glide gl;
        Tracker tr;
        Trend v;
        static Trend keep = System.getProperty("apprend") != null ? new Trend() : null; // garder le retard appris d'un trajet à l'autre
        double[] rd = new double[5];
        Router.Route r;
        Tracker.Out last;
        NavGraph g;
        Lanes l;
        @Override public void start(NavGraph g, Lanes l, double a, double b) {
            this.g = g; this.l = l;
            gl = new Glide(); tr = new Tracker(g, l); v = keep == null ? new Trend() : keep; v.reset(); sp.reset(); if (keep == null) { v.lagPos = a; v.lagMore = Trend.LAG_MORE; } last = null;
        }
        @Override public void route(Router.Route r) { this.r = r; tr.setRoute(r == null ? null : r.edges); }
        @Override public void fix(double ms, double lat, double lon, double mps, double b, boolean bOk, double acc) {
            sp.onFix(ms, mps);
            v.fix(ms, lat, lon, mps, true, acc);
            v.heading(ms, b, bOk);
            double t = ms - v.lagPos * 1000, vt = mps == 0 ? 0 : v.at(t);
            Tracker.Out o = tr.fix(t, lat, lon, vt, v.headingAt(t), acc, Math.max(250, Math.min(700, vt * 25)));
            last = o;
            if (System.getProperty("trace") != null) System.out.printf(Locale.ROOT, "   t=%.1f v=%.1f a=%.1f cap GPS %.0f | route %.0f écart cap %.0f, gate %.0f, %d possibilités, coût suivant %s%n", (ms - 1e6) / 1000, vt, v.accel(t), b, o == null ? -1 : Glide.norm(o.head), tr.match.best() == null ? -1 : tr.match.best().hang, o == null ? -1 : o.gate, tr.match.count(), tr.match.second());
            if (o == null) gl.onFix(t, lat, lon, vt, true, b, bOk, null, null, false, 0, v.lagPos, v.accel(t), Double.NaN);
            else gl.onFix(t, o.lat, o.lon, vt, true, o.head, true, o.pathLat, o.pathLon, o.onRoute, o.start, v.lagPos, v.accel(t), o.gate);
        }
        @Override public boolean show(double ms, double[] o) {
            gl.step(ms);
            if (!gl.read(rd)) return false;
            o[0] = rd[0]; o[1] = rd[1]; o[2] = rd[2];
            return true;
        }
        Speedo sp = new Speedo();
        /** Comme App.speedNow. */
        @Override public double speed(double ms) {
            double calm = sp.mps(ms);
            if (calm < 0 || !v.ready()) return calm;
            double k = Math.max(0, Math.min(1, (Math.abs(v.accel(ms - 1500)) - 0.25) / 0.45));
            return v.stopped() ? 0 : (1 - k) * calm + k * v.at(ms);
        }
        @Override public String info() { return String.format(Locale.ROOT, "biais %.1f %.1f ±%.1f, écart des retards %.2f s (%.0f)", tr.lane.biasE, tr.lane.biasN, tr.lane.biasSd, v.lagMore, v.learned()); }
    }
}
