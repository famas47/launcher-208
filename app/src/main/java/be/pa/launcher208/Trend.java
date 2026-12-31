package be.pa.launcher208;

/**
 * Vitesse, accélération et cap de la voiture à un moment donné, avec un GPS qui répond en retard.
 *
 * Mesuré dans la voiture (vidéo du 31 décembre, compteur et écran côte à côte) : la vitesse donnée par la puce a environ
 * 2,1 s de retard, mais la position seulement 0,8 s. La vitesse calculée d'une position à l'autre est donc moins précise,
 * mais plus fraîche. Les deux sont combinées, chacune à son vrai moment (filtre de Kalman : vitesse et accélération),
 * puis prolongées jusqu'à maintenant : une accélération en cours continue un peu, puis s'éteint.
 *
 * L'écart entre les deux retards est vérifié en roulant (chaque accélération et chaque freinage le montrent) et corrigé
 * si la puce se comporte autrement. Aucun lien avec Android.
 */
final class Trend {
    /** Retards habituels (s) : position, et vitesse en plus de la position. */
    static final double LAG_POS = 0.9, LAG_MORE = 1.2;
    double lagPos = LAG_POS, lagMore = LAG_MORE;

    private static final int CAP = 48;
    private final double[] t = new double[CAP], v = new double[CAP], sd = new double[CAP]; // mesures, dans l'ordre du temps
    private int n;
    private double kt = Double.NaN, kv, ka;      // état estimé au moment de la mesure la plus récente
    private boolean stopped;
    private double pMs = Double.NaN, pLat, pLon;

    synchronized void reset() {
        n = 0;
        kt = ht = pMs = Double.NaN;
        ka = kv = rate = 0;
        stopped = false;
        ln = 0;
        pend.clear();
    }

    /**
     * Nouvelle position : vitesse de la puce et position, arrivées au moment ms.
     * @param measured vrai si la vitesse vient de la puce ; faux si elle a été calculée à partir des positions
     */
    synchronized void fix(double ms, double lat, double lon, double mps, boolean measured, double acc) {
        if (bad(ms) || bad(mps) || bad(lat) || bad(lon) || Math.abs(lat) > 85 || Math.abs(lon) > 180) return;
        mps = Math.max(0, Math.min(90, mps));
        if (!Double.isNaN(pMs) && (ms < pMs || ms - pMs > 6000)) { double a = lagPos, b = lagMore; reset(); lagPos = a; lagMore = b; }
        stopped = mps < 0.3;
        if (measured) {
            insert(ms - (lagPos + lagMore) * 1000, mps, 0.12);
            learnV(ms, mps);
        }
        if (Double.isNaN(pMs)) { pMs = ms; pLat = lat; pLon = lon; }
        else if (ms - pMs >= 750) {
            double dt = (ms - pMs) / 1000, d = Math.hypot((lon - pLon) * 111320 * Math.cos(Math.toRadians(lat)), (lat - pLat) * 110540);
            double x = d / dt, mid = ms - dt * 500;
            // à l'arrêt ou presque, le « bougé » du GPS ressemble à une petite vitesse : on ne s'en sert pas
            boolean good = dt < 2.5 && x < 70 && mps > 1.5 && !(acc > 15);
            if (good) {
                double ref = n > 0 ? at(mid - lagPos * 1000) : x, gap = Math.abs(x - ref);
                insert(mid - lagPos * 1000, x, (measured ? 0.55 : 0.35) + Math.max(0, gap - 1.5) * 0.7);
            }
            if (measured) learnP(mid, good ? x : Double.NaN);
            pMs = ms;
            pLat = lat;
            pLon = lon;
        }
        solve();
    }

    private static boolean bad(double x) { return Double.isNaN(x) || Double.isInfinite(x); }

    private void insert(double ms, double x, double s) {
        if (n == CAP) { System.arraycopy(t, 8, t, 0, n - 8); System.arraycopy(v, 8, v, 0, n - 8); System.arraycopy(sd, 8, sd, 0, n - 8); n -= 8; }
        int i = n;
        while (i > 0 && t[i - 1] > ms) { t[i] = t[i - 1]; v[i] = v[i - 1]; sd[i] = sd[i - 1]; i--; }
        t[i] = ms;
        v[i] = x;
        sd[i] = s;
        n++;
    }

    /** Filtre de Kalman rejoué sur les 9 dernières secondes : vitesse et accélération (qui s'éteint avec le temps). */
    private void solve() {
        if (n == 0) return;
        int i0 = 0;
        while (i0 < n - 1 && t[n - 1] - t[i0] > 9000) i0++;
        double x = v[i0], a = 0, p00 = 1, p01 = 0, p11 = 2, last = t[i0];
        for (int i = i0; i < n; i++) {
            double dt = (t[i] - last) / 1000;
            last = t[i];
            if (dt > 0) {
                double f = Math.exp(-dt / TAU), g = TAU * (1 - f), q = Q * dt;
                x += a * g;
                a *= f;
                double n00 = p00 + 2 * g * p01 + g * g * p11 + q * dt * dt / 3 + 0.004 * dt, n01 = (p01 + g * p11) * f + q * dt / 2, n11 = f * f * p11 + q;
                p00 = n00;
                p01 = n01;
                p11 = n11;
            }
            double s = p00 + sd[i] * sd[i], k0 = p00 / s, k1 = p01 / s, r = v[i] - x;
            x += k0 * r;
            a += k1 * r;
            p11 -= k1 * p01;
            p01 -= k0 * p01;
            p00 -= k0 * p00;
        }
        kt = last;
        kv = Math.max(0, x);
        ka = Math.max(-7, Math.min(5, a));
    }

    private static final double TAU = 2.3, Q = 3.0;

    synchronized boolean ready() { return !Double.isNaN(kt); }

    /** Accélération attendue au moment ms (m/s²). */
    synchronized double accel(double ms) { return Double.isNaN(kt) || stopped && ka <= 0 ? 0 : ka * Math.exp(-Math.max(0, ms - kt) / 1000 / TAU); }

    /** Vitesse estimée au moment ms (m/s). */
    synchronized double at(double ms) {
        if (Double.isNaN(kt)) return 0;
        double d = Math.min(5, (ms - kt) / 1000);
        double x = d <= 0 ? kv + ka * Math.max(-3, d) : kv + ka * TAU * (1 - Math.exp(-d / TAU));
        return Math.max(0, Math.min(90, x));
    }

    /** La puce dit que la voiture est arrêtée. */
    synchronized boolean stopped() { return stopped; }

    // ---------- Cap : même idée, avec la vitesse de rotation ----------
    private double ht = Double.NaN, h, rate;

    /** Cap reçu (°) au moment ms ; ok est faux s'il n'est pas fiable (voiture presque arrêtée). */
    synchronized void heading(double ms, double deg, boolean ok) {
        ms -= (lagPos + lagMore) * 1000;
        double dt = (ms - ht) / 1000.0;
        if (!ok || bad(deg) || bad(ms)) { ht = Double.NaN; rate = 0; return; }
        rate = dt > 0.05 && dt < 2.2 ? Math.max(-45, Math.min(45, Glide.wrap(deg - h) / dt)) : 0;
        h = deg;
        ht = ms;
    }

    /** Cap au moment ms (°), NaN si inconnu : une rotation en cours continue un peu. */
    synchronized double headingAt(double ms) {
        if (Double.isNaN(ht)) return Double.NaN;
        double d = Math.max(0, Math.min(1.5, (ms - ht) / 1000.0));
        return Glide.norm(h + (Math.abs(rate) > 5 ? rate * d * 0.8 : 0));
    }

    // ---------- Apprentissage de l'écart entre les deux retards ----------
    private static final int LN = 24, SH = 26; // décalages essayés : 0 à 2,5 s
    private final double[] lt = new double[LN], lv = new double[LN];
    private int ln;
    private final double[] cost = new double[SH];
    private double weight;           // quantité d'accélérations déjà observées
    private final java.util.ArrayDeque<double[]> pend = new java.util.ArrayDeque<>();

    private void learnV(double ms, double mps) {
        if (ln == LN) { System.arraycopy(lt, 1, lt, 0, LN - 1); System.arraycopy(lv, 1, lv, 0, LN - 1); ln--; }
        lt[ln] = ms;
        lv[ln++] = mps;
        while (!pend.isEmpty() && pend.peek()[0] + (SH - 1) * 100 <= ms) compare(pend.poll());
    }

    private void learnP(double mid, double x) { if (!Double.isNaN(x) && pend.size() < 20) pend.add(new double[]{mid, x}); }

    private void compare(double[] p) {
        double[] e = new double[SH];
        double lo = 1e9, hi = -1e9;
        for (int k = 0; k < SH; k++) {
            double u = chip(p[0] + k * 100);
            if (Double.isNaN(u)) return;
            lo = Math.min(lo, u);
            hi = Math.max(hi, u);
            double d = Math.min(3, Math.abs(p[1] - u));
            e[k] = d * d;
        }
        if (hi - lo < 1.2) return; // vitesse stable : rien à apprendre
        double w = 0.985;
        weight = weight * w + 1;
        for (int k = 0; k < SH; k++) cost[k] = cost[k] * w + e[k];
        if (weight < 12) return;
        int b = 0;
        double[] c = new double[SH];
        for (int k = 0; k < SH; k++) {
            double z = (k * 0.1 - LAG_MORE) / 0.7; // on part de la valeur mesurée dans la voiture
            c[k] = cost[k] / 0.6 + z * z;
            if (c[k] < c[b]) b = k;
        }
        double x = b;
        if (b > 0 && b < SH - 1) {
            double q = c[b - 1] - 2 * c[b] + c[b + 1];
            if (q > 1e-9) x = b + 0.5 * (c[b - 1] - c[b + 1]) / q;
        }
        lagMore += 0.05 * (Math.max(0, Math.min(2.4, x * 0.1)) - lagMore);
    }

    private double chip(double ms) {
        for (int i = ln - 1; i > 0; i--) if (lt[i - 1] <= ms && ms <= lt[i] && lt[i] - lt[i - 1] < 1700) return lv[i - 1] + (ms - lt[i - 1]) / (lt[i] - lt[i - 1]) * (lv[i] - lv[i - 1]);
        return Double.NaN;
    }

    /** Quantité d'accélérations observées (mode test). */
    synchronized double learned() { return weight; }
}
