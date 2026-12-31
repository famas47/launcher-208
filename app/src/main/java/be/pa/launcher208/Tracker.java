package be.pa.launcher208;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Le cœur du GPS : pour chaque position reçue, trouve la route (RoadMatch) et la bande (LaneFilter) où roule la voiture,
 * et prépare la ligne qu'elle suit : le milieu de sa bande, un peu derrière elle et loin devant, sur l'itinéraire de la
 * navigation s'il y en a un. L'affichage (Glide) fait ensuite avancer la voiture sur cette ligne, image par image.
 * Aucun lien avec Android : vérifié par le banc d'essai (outils/tests/Precision.java) sur les vraies rues de Mons.
 * Utilisé par un seul fil à la fois.
 */
final class Tracker {
    /** Résultat pour une position. */
    static final class Out {
        double lat, lon;            // position dans la bande
        double[] pathLat, pathLon;  // ligne suivie, du derrière vers le devant
        double start;               // la voiture est à cette distance du début de la ligne (m)
        boolean onRoute;            // la ligne est celle de l'itinéraire
        double gate = Double.NaN;   // prochain carrefour où l'on ne sait pas si la voiture tourne (m) ; négatif : elle y tourne forcément
        int state, lane, lanes;     // tronçon (et sens), bande (0 = à gauche), nombre de bandes
        double along;               // distance depuis le début du tronçon (m)
        double roadLat, roadLon, head; // point de la ligne de la carte, direction de la route
        double offset;              // place de la bande par rapport à cette ligne (m, + = à droite)
        double sure;
        double jump;                // la bande vient de changer : de combien (m, + = à droite)
        Lanes.Info info;
        String name = "";           // nom de la rue et limitation (remplis par la carte)
        int limit;
    }

    static final double BEHIND = 70;
    private static final int ROUND = 2;
    final RoadMatch match;
    final LaneFilter lane = new LaneFilter();
    private final Lanes lanes;
    private final NavGraph g;
    private final LinkedHashMap<Integer, Lanes.Info> infos = new LinkedHashMap<Integer, Lanes.Info>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, Lanes.Info> e) { return size() > 400; }
    };
    private double lastMs = Double.NaN;
    private int lastS = -1;
    private Lanes.Info lastInfo;

    Tracker(NavGraph g, Lanes lanes) {
        this.g = g;
        this.lanes = lanes;
        match = new RoadMatch(g);
    }

    void setRoute(int[] edges) { match.setRoute(edges); }

    void reset() {
        match.reset();
        lane.reset();
        lastMs = Double.NaN;
        lastS = -1;
    }

    /** Bandes d'un tronçon parcouru dans un sens (au milieu du tronçon). */
    Lanes.Info info(int s) {
        Lanes.Info i = infos.get(s);
        if (i != null) return i;
        RoadMatch.Geo q = match.geo(s);
        double[] m = new double[3];
        RoadMatch.point(q, q.len() / 2, m);
        int e = s >> 1;
        boolean one = !(g.fwd(e) && g.bwd(e));
        i = lanes == null ? Lanes.usual(g.rank(e), one, g.link(e)) : lanes.at(m[0], m[1], m[2], g.rank(e), one, g.link(e));
        if (g.roundabout(e) && !i.known) { i = Lanes.usual(5, true, true); }
        infos.put(s, i);
        return i;
    }

    /**
     * Nouvelle position.
     * @param ms      moment de la mesure
     * @param mps     vitesse à ce moment
     * @param heading cap, NaN s'il n'est pas fiable
     * @param acc     précision annoncée (m), négative si inconnue
     * @param ahead   longueur de route voulue devant (m)
     * @return null si la voiture n'est sur aucune route connue
     */
    Out fix(double ms, double lat, double lon, double mps, double heading, double acc, double ahead) {
        if (!ok(ms) || !ok(lat) || !ok(lon) || Math.abs(lat) > 85 || Math.abs(lon) > 180) return null;
        mps = ok(mps) ? Math.max(0, Math.min(90, mps)) : 0;
        if (!ok(heading)) heading = Double.NaN;
        if (!ok(acc)) acc = -1;
        double dt = Double.isNaN(lastMs) ? 1 : (ms - lastMs) / 1000.0;
        if (dt > 25) lane.forget();
        // erreur habituelle du GPS : retirée seulement si elle est bien connue
        double trust = Math.max(0, Math.min(0.8, 1 - lane.biasSd / 3.5)), be = lane.biasE * trust, bn = lane.biasN * trust;
        RoadMatch.Hyp h = match.update(ms, lat, lon, mps, heading, acc, be, bn);
        if (dt <= 0) return null;
        lastMs = ms;
        if (h == null) { lastS = -1; return null; }
        Out o = new Out();
        o.state = h.s;
        o.along = h.along;
        o.roadLat = h.lat;
        o.roadLon = h.lon;
        RoadMatch.Geo q = match.geo(h.s);
        o.head = RoadMatch.head(q, h.along - 12, h.along + 12);
        o.info = info(h.s);
        o.lanes = o.info.n;
        // virage pris depuis la dernière position ?
        double turned = 0;
        if (lastS >= 0 && lastS != h.s) {
            int next = h.s;
            for (int k = 0; k < h.trail.length; k++) {
                turned += Glide.wrap(match.startHead(next) - match.endHead(h.trail[k]));
                if (h.trail[k] == lastS) break;
                next = h.trail[k];
                if (k > 5) { turned = 0; break; }
            }
        }
        boolean fresh = lastS < 0;
        lastS = h.s;
        // prochain carrefour sur l'itinéraire : à gauche, tout droit ou à droite ?
        boolean onR = match.routeIndex(h.s) >= 0;
        int move = 0;
        double dist = q.len() - h.along;
        if (onR) {
            int s = h.s;
            for (int k = 0; k < 8 && dist < 160; k++) {
                int n = match.next(s, true);
                if (n < 0) break;
                double a = Glide.wrap(match.startHead(n) - match.endHead(s));
                if (a > 35) { move = Lanes.RIGHT; break; }
                if (a < -35) { move = Lanes.LEFT; break; }
                if (match.junction(s)) { move = Lanes.THROUGH; break; }
                dist += match.geo(n).len();
                s = n;
            }
        }
        double kx = 111320.0 * Math.cos(Math.toRadians(lat));
        double hr = Math.toRadians(o.head), rx = Math.cos(hr), ry = -Math.sin(hr);
        double y = (lon - h.lon) * kx * rx + (lat - h.lat) * 110540.0 * ry; // écart brut du GPS, vers la droite
        double side = Double.NaN;
        if (!Double.isNaN(heading) && mps > 5 && h.hang < 25) side = mps * Math.sin(Math.toRadians(Glide.wrap(heading - o.head)));
        Lanes.Info was = lastInfo;
        int before = lane.fromRight();
        lastInfo = o.info;
        if (mps > 0.7) lane.update(o.info, y, o.head, side, mps, acc, fresh ? 1 : dt, turned, move, dist);
        o.lane = Math.max(0, Math.min(o.lanes - 1, lane.lane()));
        o.sure = lane.sure();
        if (o.info.same(was) && Math.abs(turned) < 40) o.jump = (before - lane.fromRight()) * o.info.lw;
        o.offset = o.info.center(Math.min(o.lane, o.info.n - 1));
        o.lat = h.lat + o.offset * ry / 110540.0;
        o.lon = h.lon + o.offset * rx / kx;
        line(o, h, onR, Math.max(60, ahead));
        return o;
    }

    private static boolean ok(double x) { return !Double.isNaN(x) && !Double.isInfinite(x); }

    // ---------- La ligne suivie ----------

    private static final class Pts {
        double[] x = new double[256], y = new double[256], s = new double[256], off = new double[256];
        int n;
        void add(double px, double py, double o) {
            if (n > 0) {
                double d = Math.hypot(px - x[n - 1], py - y[n - 1]);
                if (d < 0.05) { off[n - 1] = o; return; }
                if (n == x.length) {
                    x = java.util.Arrays.copyOf(x, 2 * n); y = java.util.Arrays.copyOf(y, 2 * n);
                    s = java.util.Arrays.copyOf(s, 2 * n); off = java.util.Arrays.copyOf(off, 2 * n);
                }
                s[n] = s[n - 1] + d;
            }
            x[n] = px;
            y[n] = py;
            off[n++] = o;
        }
    }

    private int right;   // bande suivie, comptée depuis la droite, pendant la construction de la ligne

    private double laneOff(Lanes.Info in) {
        int i = Math.max(0, in.n - 1 - right);
        while (i < in.n - 1 && in.bus(i)) i++;
        while (i > 0 && in.bus(i)) i--;
        return in.center(i);
    }

    private void line(Out o, RoadMatch.Hyp h, boolean onR, double ahead) {
        final double la0 = h.lat, lo0 = h.lon, kx = 111320.0 * Math.cos(Math.toRadians(la0)), ky = 110540.0;
        Pts p = new Pts();
        right = lane.fromRight();
        // derrière
        ArrayList<Integer> back = new ArrayList<>();
        double b = h.along;
        for (int k = 0; k < h.trail.length && b < BEHIND; k++) {
            int next = k == 0 ? h.s : h.trail[k - 1];
            if (match.endNode(h.trail[k]) != match.startNode(next)) break;
            back.add(h.trail[k]);
            b += match.geo(h.trail[k]).len();
        }
        int turnedBack = -1;
        for (int k = 0; k < back.size(); k++) { // bande gardée derrière, sauf avant un virage (elle ne compte plus)
            double a = Math.abs(Glide.wrap(match.startHead(k == 0 ? h.s : back.get(k - 1)) - match.endHead(back.get(k))));
            if (a > 40) { turnedBack = k; break; }
        }
        for (int k = back.size() - 1; k >= 0; k--) {
            Lanes.Info in = info(back.get(k));
            double off = laneOff(in);
            if (turnedBack >= 0 && k >= turnedBack) off = in.center(in.n - 1);
            RoadMatch.Geo q = match.geo(back.get(k));
            for (int i = 0; i < q.lat.length; i++) p.add((q.lon[i] - lo0) * kx, (q.lat[i] - la0) * ky, off);
        }
        // le tronçon où l'on est
        RoadMatch.Geo q = match.geo(h.s);
        double off = laneOff(o.info), startS = -1;
        for (int i = 0; i < q.lat.length; i++) {
            if (startS < 0 && q.cum[i] >= h.along) { p.add(0, 0, off); startS = p.s[p.n - 1]; }
            p.add((q.lon[i] - lo0) * kx, (q.lat[i] - la0) * ky, off);
        }
        if (startS < 0) startS = p.s[p.n - 1];
        // devant
        int s = h.s;
        double d = q.len() - h.along;
        java.util.HashSet<Integer> used = new java.util.HashSet<>();
        used.add(s >> 1);
        boolean follow = onR;
        for (int k = 0; k < 60 && d < ahead; k++) {
            int n = match.next(s, follow);
            if (!onR && Double.isNaN(o.gate) && match.choice(s, n)) o.gate = d;
            if (n < 0) { if (Double.isNaN(o.gate) || o.gate > d - 1) o.gate = -Math.max(0.5, d); break; } // la route finit ici : ne pas aller plus loin
            if (!used.add(n >> 1)) break;
            double a = Glide.wrap(match.startHead(n) - match.endHead(s));
            Lanes.Info in = info(n);
            if (a > 40) right = 0;
            else if (a < -40) right = in.n - 1;
            off = laneOff(in);
            q = match.geo(n);
            for (int i = 0; i < q.lat.length; i++) p.add((q.lon[i] - lo0) * kx, (q.lat[i] - la0) * ky, off);
            d += q.len();
            s = n;
        }
        o.onRoute = onR;
        shift(o, p, startS, Math.min(p.s[p.n - 1], startS + ahead), la0, lo0, kx, ky);
    }

    /**
     * Décale la ligne de la carte jusqu'au milieu de la bande : un point tous les 3 m près de la voiture, chacun poussé
     * sur le côté (la direction est prise sur quelques mètres : la ligne tourne en courbe, comme une voiture).
     */
    private static void shift(Out o, Pts p, double at, double end, double la0, double lo0, double kx, double ky) {
        double from = Math.max(0, at - BEHIND);
        ArrayList<double[]> r = new ArrayList<>();
        double px = 0, py = 0;
        int car = 0;
        boolean placed = false;
        double[] a = new double[3], b = new double[3], c = new double[3];
        double d = from;
        for (int guard = 0; guard < 1500; guard++) {
            sample(p, d, c);
            sample(p, d - 4, a);
            sample(p, d + 4, b);
            double dx = b[0] - a[0], dy = b[1] - a[1], l = Math.hypot(dx, dy);
            if (l < 0.5) { sample(p, d - 1, a); dx = b[0] - a[0]; dy = b[1] - a[1]; l = Math.max(0.01, Math.hypot(dx, dy)); }
            // passage d'une largeur à l'autre en douceur : sur 42 m en ligne droite, sur 24 m près d'un virage
            int w = 4;
            while (w < 7 && straight(p, d + 3 * w, dx / l, dy / l, a, b) && straight(p, d - 3 * w - 3, dx / l, dy / l, a, b)) w++;
            double off = 0;
            for (int i = -w; i <= w; i++) { sample(p, d + i * 3, a); off += a[2] / (2 * w + 1); }
            double x = c[0] + dy / l * off, y = c[1] - dx / l * off;
            boolean fwd = r.isEmpty() || (x - px) * dx + (y - py) * dy > 0; // jamais de repli à l'intérieur d'un virage
            if (fwd) {
                r.add(new double[]{x, y});
                px = x;
                py = y;
            }
            if (!placed && d >= at - 1e-6) { placed = true; car = r.size() - 1; }
            if (d >= end) break;
            double step = d < at + 150 ? 3 : 8, n = d + step;
            if (d < at - 1e-6 && n > at) n = at;
            d = Math.min(end, n);
        }
        // petits angles de la carte arrondis : une voiture tourne en courbe
        int n = r.size();
        double[][] q = r.toArray(new double[0][]);
        for (int k = 0; k < ROUND; k++) {
            double ax = q[0][0], ay = q[0][1];
            for (int i = 1; i + 1 < n; i++) {
                double bx = q[i][0], by = q[i][1];
                q[i][0] = (ax + 2 * bx + q[i + 1][0]) / 4;
                q[i][1] = (ay + 2 * by + q[i + 1][1]) / 4;
                ax = bx;
                ay = by;
            }
        }
        o.start = 0;
        o.pathLat = new double[n];
        o.pathLon = new double[n];
        for (int i = 0; i < n; i++) {
            o.pathLat[i] = la0 + q[i][1] / ky;
            o.pathLon[i] = lo0 + q[i][0] / kx;
            if (i > 0 && i <= car) o.start += Math.hypot(q[i][0] - q[i - 1][0], q[i][1] - q[i - 1][1]);
        }
        o.lat = o.pathLat[car];
        o.lon = o.pathLon[car];
    }

    /** Point à la distance d : x, y, décalage de la bande. */
    /** Les 3 m après d vont-ils dans la direction (ux, uy), à 35° près ? */
    private static boolean straight(Pts p, double d, double ux, double uy, double[] a, double[] b) {
        sample(p, d, a);
        sample(p, d + 3, b);
        double dx = b[0] - a[0], dy = b[1] - a[1];
        return dx * ux + dy * uy > 0.82 * Math.hypot(dx, dy);
    }

    private static void sample(Pts p, double d, double[] out) {
        int hi = p.n - 1, lo = 0;
        if (hi == 0) { out[0] = p.x[0]; out[1] = p.y[0]; out[2] = p.off[0]; return; }
        double dd = Math.max(0, Math.min(p.s[hi], d));
        hi--;
        while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (p.s[m] <= dd) lo = m; else hi = m - 1; }
        double l = Math.max(1e-6, p.s[lo + 1] - p.s[lo]), t = (d == dd ? dd : d) - p.s[lo];
        t /= l; // au-delà des bouts : tout droit
        out[0] = p.x[lo] + t * (p.x[lo + 1] - p.x[lo]);
        out[1] = p.y[lo] + t * (p.y[lo + 1] - p.y[lo]);
        out[2] = t > 0.5 ? p.off[lo + 1] : p.off[lo];
    }
}
