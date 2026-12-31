package be.pa.launcher208;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sur quelle route roule la voiture ? Suit plusieurs possibilités en même temps (méthode de Viterbi sur le réseau
 * routier, comme les vrais GPS) : à chaque position, chaque route proche est notée d'après la distance au GPS, le cap,
 * et surtout la façon d'y arriver — la distance par les routes depuis la possibilité précédente doit correspondre à la
 * distance vraiment parcourue, en respectant les sens uniques et les interdictions de tourner. Une route parallèle ou
 * une rue qu'on croise ne « vole » donc plus la voiture, et un virage est reconnu dès que le GPS le montre.
 *
 * Un état = un tronçon parcouru dans un sens (2e : de u vers v, 2e+1 : de v vers u) et la distance depuis son début.
 * Aucun lien avec Android. Utilisé par un seul fil à la fois.
 */
final class RoadMatch {
    /** Une possibilité. */
    static final class Hyp {
        int s;                 // tronçon et sens
        double along;          // distance depuis le début du tronçon, dans le sens de la marche (m)
        double cost;           // plus petit = plus probable
        double side;           // écart du GPS à la ligne de la carte, + = à droite (m)
        double lat, lon, head; // point de la ligne et direction de la route à cet endroit
        int[] trail = NONE;    // tronçons parcourus juste avant (du plus récent au plus ancien)
        double hang;           // écart de cap avec le GPS (°)
    }

    private static final int[] NONE = new int[0];
    static final int KEEP = 24, TRAIL = 14;

    /** Un tronçon dans un sens : points et distances. */
    static final class Geo {
        double[] lat, lon, cum;
        double len() { return cum[cum.length - 1]; }
    }

    final NavGraph g;
    private final LinkedHashMap<Integer, Geo> geos = new LinkedHashMap<Integer, Geo>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, Geo> e) { return size() > 800; }
    };
    private List<Hyp> hyps = new ArrayList<>();
    private double offCost = 3;            // « pas sur une route » (parking, chemin privé)
    private double lastMs = Double.NaN, lastV;
    private Hyp best;
    private boolean off = true;
    // itinéraire de la navigation : place de chaque tronçon
    private final HashMap<Integer, Integer> onRoute = new HashMap<>();
    private int[] route;

    RoadMatch(NavGraph g) { this.g = g; }

    /** Itinéraire suivi (tronçons de Router.Route.edges), ou null. La route prévue est un peu plus probable. */
    void setRoute(int[] edges) {
        if (edges == route) return;
        route = edges;
        onRoute.clear();
        if (edges != null) for (int i = edges.length - 1; i >= 0; i--) onRoute.put(edges[i], i);
    }

    boolean hasRoute() { return route != null; }

    int routeIndex(int s) { Integer i = onRoute.get(s); return i == null ? -1 : i; }

    int[] route() { return route; }

    void reset() {
        hyps = new ArrayList<>();
        best = null;
        off = true;
        offCost = 3;
        lastMs = Double.NaN;
    }

    /** La route la plus probable, ou null si la voiture n'est sans doute sur aucune route. */
    Hyp best() { return off ? null : best; }

    int count() { return hyps.size(); }

    /** Les autres possibilités (mode test) : cap de la route et note. */
    String second() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(3, hyps.size()); i++) b.append(String.format(java.util.Locale.ROOT, "%.0f°:%.1f ", Glide.norm(hyps.get(i).head), hyps.get(i).cost));
        return b.append(String.format(java.util.Locale.ROOT, "hors route:%.1f", offCost)).toString();
    }

    Geo geo(int s) {
        Geo r = geos.get(s);
        if (r != null) return r;
        int[] p = g.points(s >> 1);
        int n = p.length / 2;
        r = new Geo();
        r.lat = new double[n];
        r.lon = new double[n];
        r.cum = new double[n];
        double kx = 111320.0 * Math.cos(Math.toRadians(p[0] / 1e6));
        for (int i = 0; i < n; i++) {
            int j = (s & 1) == 0 ? i : n - 1 - i;
            r.lat[i] = p[2 * j] / 1e6;
            r.lon[i] = p[2 * j + 1] / 1e6;
            if (i > 0) r.cum[i] = r.cum[i - 1] + Math.max(0.01, Math.hypot((r.lon[i] - r.lon[i - 1]) * kx, (r.lat[i] - r.lat[i - 1]) * 110540.0));
        }
        geos.put(s, r);
        return r;
    }

    int startNode(int s) { return (s & 1) == 0 ? g.eu.get(s >> 1) : g.ev.get(s >> 1); }

    int endNode(int s) { return (s & 1) == 0 ? g.ev.get(s >> 1) : g.eu.get(s >> 1); }

    /** Sens autorisé ? */
    boolean allowed(int s) { return (s & 1) == 0 ? g.fwd(s >> 1) : g.bwd(s >> 1); }

    double startHead(int s) { return head(geo(s), 0, 6); }

    double endHead(int s) { Geo q = geo(s); return head(q, q.len() - 6, q.len()); }

    /** Direction moyenne entre deux distances. */
    static double head(Geo q, double a, double b) {
        double[] u = new double[3], v = new double[3];
        point(q, a, u);
        point(q, b, v);
        double kx = Math.cos(Math.toRadians(u[0]));
        double dx = (v[1] - u[1]) * kx, dy = (v[0] - u[0]) * 0.993;
        if (Math.abs(dx) + Math.abs(dy) < 1e-9) return u[2];
        return Math.toDegrees(Math.atan2(dx, dy));
    }

    /** Point à la distance d : lat, lon, direction. */
    static void point(Geo q, double d, double[] out) {
        int n = q.cum.length, i = 1;
        d = Math.max(0, Math.min(q.cum[n - 1], d));
        while (i < n - 1 && q.cum[i] < d) i++;
        double t = (d - q.cum[i - 1]) / (q.cum[i] - q.cum[i - 1]);
        out[0] = q.lat[i - 1] + t * (q.lat[i] - q.lat[i - 1]);
        out[1] = q.lon[i - 1] + t * (q.lon[i] - q.lon[i - 1]);
        out[2] = Math.toDegrees(Math.atan2((q.lon[i] - q.lon[i - 1]) * Math.cos(Math.toRadians(q.lat[i])), (q.lat[i] - q.lat[i - 1]) * 0.993));
    }

    /**
     * Nouvelle position.
     * @param mps     vitesse au moment de la position (m/s)
     * @param heading cap du GPS (°), NaN s'il n'est pas fiable
     * @param acc     précision annoncée (m), négative si inconnue
     * @param be,bn   erreur habituelle du GPS apprise en roulant (m vers l'est et le nord), à retirer
     */
    Hyp update(double ms, double lat, double lon, double mps, double heading, double acc, double be, double bn) {
        double dt = Double.isNaN(lastMs) ? 99 : (ms - lastMs) / 1000.0;
        if (dt <= 0) return best();
        if (dt > 30) { hyps = new ArrayList<>(); offCost = 3; best = null; }
        double kx = 111320.0 * Math.cos(Math.toRadians(lat)), ky = 110540.0;
        lat -= bn / ky;
        lon -= be / kx;
        double sd = Math.max(4.5, Math.min(12, acc > 0 ? acc * 0.6 : 5)), R = Math.min(60, 25 + 3 * sd);
        // 1. Routes proches, dans chaque sens autorisé
        ArrayList<Hyp> cand = new ArrayList<>();
        int[] near = g.near(lat, lon, 1);
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        for (int e : near) {
            if (!seen.add(e)) continue;
            // rejet rapide : trop loin de son début pour passer par ici
            int u = g.eu.get(e);
            if (Math.hypot((g.lon(u) - lon) * kx, (g.lat(u) - lat) * ky) > g.len(e) + R + 5) continue;
            for (int dir = 0; dir < 2; dir++) {
                int s = 2 * e + dir;
                boolean ok = allowed(s);
                Hyp c = project(s, lat, lon, kx, ky, R);
                if (c == null) break;
                double over = Math.hypot((c.lon - lon) * kx, (c.lat - lat) * ky), emi = over * over / (2 * sd * sd);
                if (!Double.isNaN(heading) && mps > 1.5) {
                    c.hang = Math.abs(Glide.wrap(c.head - heading));
                    double sh = 7 + 22 / mps;
                    emi += Math.min(14, c.hang * c.hang / (2 * sh * sh));
                }
                if (!ok) emi += 8;                       // à contresens
                int rank = g.rank(e);
                emi += rank == 7 ? 1.1 : 0;              // chemin de service, zone résidentielle
                if (g.isolated(e)) emi += 1.2;
                if (route != null && onRoute.containsKey(s)) emi -= 1.6;
                c.cost = emi;
                cand.add(c);
            }
        }
        // 2. Comment y est-on arrivé ? Distance par les routes depuis chaque possibilité précédente
        double d = Math.min(400, Math.max(0, (mps + lastV) / 2 * Math.min(dt, 30)));
        double ss = 2.5 + 0.22 * d;
        double min = Double.MAX_VALUE;
        for (Hyp h : hyps) min = Math.min(min, h.cost);
        boolean fresh = hyps.isEmpty();
        double minAll = Math.min(min, offCost);
        double[] trans = new double[cand.size()];
        Arrays.fill(trans, fresh ? 0 : minAll + 9);
        Hyp[] from = new Hyp[cand.size()];
        int[][] trail = new int[cand.size()][];
        if (!fresh) {
            HashMap<Integer, List<Integer>> byState = new HashMap<>();
            for (int i = 0; i < cand.size(); i++) {
                List<Integer> l = byState.get(cand.get(i).s);
                if (l == null) byState.put(cand.get(i).s, l = new ArrayList<>());
                l.add(i);
            }
            for (Hyp h : hyps) if (h.cost < min + 14) spread(h, d, ss, byState, cand, trans, from, trail);
            // on quitte un parking : n'importe quelle route proche, sans saut de distance à justifier
            for (int i = 0; i < trans.length; i++) if (offCost + 2.5 < trans[i]) { trans[i] = offCost + 2.5; from[i] = null; trail[i] = NONE; }
        }
        ArrayList<Hyp> next = new ArrayList<>();
        double nmin = Double.MAX_VALUE;
        for (int i = 0; i < cand.size(); i++) {
            Hyp c = cand.get(i);
            c.cost += trans[i];
            c.trail = trail[i] == null ? NONE : trail[i];
            next.add(c);
            nmin = Math.min(nmin, c.cost);
        }
        // hors de toute route : note fixe, moins bonne qu'une route raisonnable
        double noff = Math.min(offCost, min == Double.MAX_VALUE ? offCost : min + 3) + 3.1;
        double base = Math.min(nmin, noff);
        java.util.Collections.sort(next, new java.util.Comparator<Hyp>() {
            @Override public int compare(Hyp a, Hyp b) { return Double.compare(a.cost, b.cost); }
        });
        while (next.size() > KEEP) next.remove(next.size() - 1);
        for (Hyp h : next) h.cost -= base;
        offCost = noff - base;
        // 3. La meilleure ; pour changer d'avis, il faut une différence nette (pas de va-et-vient entre deux rues)
        Hyp b = next.isEmpty() ? null : next.get(0);
        if (b != null && best != null && !off) {
            Hyp cont = null;
            for (Hyp h : next) if (h.s == best.s || (h.trail.length > 0 && contains(h.trail, best.s))) { cont = h; break; }
            if (cont != null && cont != b && cont.cost - b.cost < 0.5) b = cont;
        }
        off = b == null || offCost + (off ? 0 : 1.0) < b.cost;
        best = b;
        hyps = next;
        lastMs = ms;
        lastV = mps;
        return best();
    }

    private static boolean contains(int[] a, int s) { for (int x : a) if (x == s) return true; return false; }

    /** Point du tronçon le plus proche du GPS, ou null à plus de R mètres. */
    private Hyp project(int s, double lat, double lon, double kx, double ky, double R) {
        Geo q = geo(s);
        double bd = R, ba = -1, bs = 0, bla = 0, blo = 0, bh = 0;
        for (int i = 0; i + 1 < q.lat.length; i++) {
            double ax = (q.lon[i] - lon) * kx, ay = (q.lat[i] - lat) * ky, bx = (q.lon[i + 1] - lon) * kx, by = (q.lat[i + 1] - lat) * ky;
            double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
            if (l2 < 1e-6) continue;
            double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), px = ax + t * sx, py = ay + t * sy, dd = Math.hypot(px, py);
            if (dd >= bd) continue;
            bd = dd;
            ba = q.cum[i] + t * (q.cum[i + 1] - q.cum[i]);
            double l = Math.sqrt(l2);
            bs = (py * sx - px * sy) / l; // + : le GPS est à droite de la ligne
            bla = lat + py / ky;
            blo = lon + px / kx;
            bh = Math.toDegrees(Math.atan2(sx, sy));
        }
        if (ba < 0) return null;
        Hyp h = new Hyp();
        h.s = s;
        h.along = ba;
        h.side = bs;
        h.lat = bla;
        h.lon = blo;
        h.head = bh;
        return h;
    }

    // recherche des tronçons atteignables (petite : quelques dizaines de tronçons)
    private final double[] qd = new double[256];
    private final int[] qs = new int[256], qp = new int[256];

    private void spread(Hyp h, double d, double ss, HashMap<Integer, List<Integer>> byState, List<Hyp> cand,
                        double[] trans, Hyp[] from, int[][] trail) {
        double max = d + 3.2 * ss + 12;
        // même tronçon (un petit recul est l'erreur du GPS)
        List<Integer> l = byState.get(h.s);
        if (l != null) for (int i : l) {
            double nd = cand.get(i).along - h.along;
            if (nd < -15) continue;
            relax(i, h.cost + move(nd, d, ss), h, h.trail, trans, from, trail);
        }
        // demi-tour sur place
        l = byState.get(h.s ^ 1);
        if (l != null) for (int i : l) relax(i, h.cost + 6 + move(0, Math.min(d, 6), ss), h, push(h.trail, h.s), trans, from, trail);
        int n = 0, done = 0;
        qs[n] = h.s;
        qp[n] = -1;
        qd[n++] = geo(h.s).len() - h.along; // distance jusqu'à la fin de ce tronçon
        while (done < n) {
            // le plus proche d'abord
            int k = done;
            for (int i = done + 1; i < n; i++) if (qd[i] < qd[k]) k = i;
            swap(k, done);
            int cur = done++;
            if (qd[cur] > max) break;
            int s = qs[cur], node = endNode(s), e = s >> 1;
            boolean blocked = g.blocked(node);
            int a = g.firstOut.get(node), b = g.firstOut.get(node + 1), deg = g.deg(node);
            for (int k2 = a; k2 < b; k2++) {
                int o = g.out.get(k2);
                boolean uturn = o >> 1 == e;
                if (uturn && deg > 1) continue;
                double extra = (blocked ? 4 : 0) + (uturn ? 3 : 0) + (g.nBans > 0 && g.banned(node, e, o >> 1) ? 5 : 0);
                double nd = qd[cur];
                l = byState.get(o);
                if (l != null) {
                    int[] tr = null;
                    for (int i : l) {
                        double c = h.cost + extra + move(nd + cand.get(i).along, d, ss);
                        if (c < trans[i]) {
                            if (tr == null) tr = path(cur, h);
                            relax(i, c, h, tr, trans, from, trail);
                        }
                    }
                }
                double end = nd + geo(o).len();
                if (end > max || n >= qs.length || extra > 0) continue;
                boolean dup = false;
                for (int i = 0; i < n; i++) if (qs[i] == o) { dup = true; if (i >= done && end < qd[i]) { qd[i] = end; qp[i] = cur; } break; }
                if (dup) continue;
                qs[n] = o;
                qp[n] = cur;
                qd[n++] = end;
            }
        }
    }

    private void swap(int a, int b) {
        if (a == b) return;
        int s = qs[a], p = qp[a];
        double d = qd[a];
        qs[a] = qs[b]; qp[a] = qp[b]; qd[a] = qd[b];
        qs[b] = s; qp[b] = p; qd[b] = d;
        // (les parents sont toujours déjà traités : leurs places ne bougent plus)
    }

    /** Tronçons parcourus, du plus récent au plus ancien. */
    private int[] path(int cur, Hyp h) {
        int[] r = new int[TRAIL];
        int n = 0;
        for (int i = cur; i >= 0 && n < TRAIL; i = qp[i]) r[n++] = qs[i];
        for (int i = 0; i < h.trail.length && n < TRAIL; i++) r[n++] = h.trail[i];
        return Arrays.copyOf(r, n);
    }

    private static int[] push(int[] t, int s) {
        int[] r = new int[Math.min(TRAIL, t.length + 1)];
        r[0] = s;
        System.arraycopy(t, 0, r, 1, r.length - 1);
        return r;
    }

    private static double move(double nd, double d, double ss) {
        double x = (nd - d) / ss;
        return Math.min(8, x * x / 2);
    }

    private static void relax(int i, double c, Hyp h, int[] tr, double[] trans, Hyp[] from, int[][] trail) {
        if (c >= trans[i]) return;
        trans[i] = c;
        from[i] = h;
        trail[i] = tr;
    }

    // ---------- La route devant (et un peu derrière) ----------

    /** Tronçon suivant : celui de l'itinéraire, sinon tout droit (moins de 50°), sinon la seule rue possible, ou -1. */
    int next(int s, boolean followRoute) {
        int node = endNode(s), e = s >> 1;
        if (followRoute) {
            int i = routeIndex(s);
            if (i >= 0) return i + 1 < route.length ? route[i + 1] : -1;
        }
        int a = g.firstOut.get(node), b = g.firstOut.get(node + 1);
        double in = endHead(s), bestA = 50;
        int res = -1;
        int name = g.ename.get(e);
        for (int k = a; k < b; k++) {
            int o = g.out.get(k);
            if (o >> 1 == e || (g.nBans > 0 && g.banned(node, e, o >> 1))) continue;
            double t = Math.abs(Glide.wrap(startHead(o) - in));
            if (g.ename.get(o >> 1) == name && name > 0) t -= 12;          // la même rue continue
            t += 3 * Math.max(0, g.rank(o >> 1) - g.rank(e));               // une rue plus petite : moins probable
            if (t < bestA) { bestA = t; res = o; }
        }
        if (res >= 0) return res;
        // rien tout droit (sens interdit, rue qui finit) : s'il n'y a qu'une vraie rue possible, la voiture la prendra
        int one = -1, n = 0, svc = -1, m = 0;
        for (int k = a; k < b; k++) {
            int o = g.out.get(k);
            if (o >> 1 == e || (g.nBans > 0 && g.banned(node, e, o >> 1)) || Math.abs(Glide.wrap(startHead(o) - in)) > 150) continue;
            if (g.rank(o >> 1) < 7) { one = o; n++; } else { svc = o; m++; }
        }
        return n == 1 ? one : n == 0 && m == 1 ? svc : -1;
    }

    /** Au bout de s, la voiture peut-elle prendre une autre route que « n » (pas une simple allée si n est une vraie rue) ? */
    boolean choice(int s, int n) {
        int node = endNode(s), e = s >> 1, rk = n < 0 ? 7 : g.rank(n >> 1);
        for (int k = g.firstOut.get(node), b = g.firstOut.get(node + 1); k < b; k++) {
            int o = g.out.get(k);
            if (o >> 1 != e && o != n && (g.rank(o >> 1) < 7 || rk == 7)) return true;
        }
        return false;
    }

    /** Le tronçon mène-t-il à un vrai carrefour (au moins une rue de côté praticable) ? */
    boolean junction(int s) {
        int node = endNode(s), e = s >> 1, n = 0;
        for (int k = g.firstOut.get(node), b = g.firstOut.get(node + 1); k < b; k++) {
            int o = g.out.get(k);
            if (o >> 1 != e && g.rank(o >> 1) < 7) n++;
        }
        return n >= 2;
    }
}
