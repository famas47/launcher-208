package be.pa.launcher208;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Banc de fluidité du mouvement (sur ordinateur) : une vraie voiture parcourt un vrai trajet de Mons (virages,
 * arrêts, redémarrages), un GPS réaliste la voit une ou plusieurs fois par seconde, et on mesure image par image
 * ce que fait la voiture affichée : à-coups d'accélération, rotation, marche arrière, écart avec la réalité.
 *   java ... be.pa.launcher208.Mouvement trajet-mons.txt
 */
public class Mouvement {
    static double[] X, Y, C;          // vraie ligne (m), arrondie comme la vraie route
    static double[][] raw;            // points de la carte (lat, lon, cumul)
    static double lat0, lon0, kx;
    static final boolean DBG = System.getProperty("dbg") != null;

    static double[] at(double s) {
        int lo = 0, hi = C.length - 2;
        while (lo < hi) { int m = (lo + hi + 1) / 2; if (C[m] <= s) lo = m; else hi = m - 1; }
        double f = (s - C[lo]) / Math.max(1e-9, C[lo + 1] - C[lo]);
        return new double[]{X[lo] + f * (X[lo + 1] - X[lo]), Y[lo] + f * (Y[lo + 1] - Y[lo]), Math.toDegrees(Math.atan2(X[Math.min(X.length - 1, lo + 12)] - X[Math.max(0, lo - 12)], Y[Math.min(X.length - 1, lo + 12)] - Y[Math.max(0, lo - 12)]))};
    }

    static double pct(List<Double> l, double p) { ArrayList<Double> c = new ArrayList<>(l); Collections.sort(c); return c.isEmpty() ? 0 : c.get(Math.min(c.size() - 1, (int) (c.size() * p))); }
    static double rms(List<Double> l) { double s = 0; for (double d : l) s += d * d; return Math.sqrt(s / Math.max(1, l.size())); }

    public static void main(String[] a) throws Exception {
        List<String> l = Files.readAllLines(new File(a[0]).toPath());
        raw = new double[3][l.size()];
        for (int i = 0; i < l.size(); i++) { String[] q = l.get(i).split(" "); raw[0][i] = Double.parseDouble(q[0]); raw[1][i] = Double.parseDouble(q[1]); }
        lat0 = raw[0][0]; lon0 = raw[1][0]; kx = 111320 * Math.cos(Math.toRadians(lat0));
        double[] x = new double[l.size()], y = new double[l.size()];
        for (int i = 0; i < x.length; i++) { x[i] = (raw[1][i] - lon0) * kx; y[i] = (raw[0][i] - lat0) * 110540; if (i > 0) raw[2][i] = raw[2][i - 1] + Math.hypot(x[i] - x[i - 1], y[i] - y[i - 1]); }
        // vraie trajectoire : la ligne de la carte adoucie sur une dizaine de mètres
        double L = raw[2][x.length - 1];
        int n = (int) (L * 4);
        double[] ux = new double[n], uy = new double[n];
        for (int i = 0, k = 0; i < n; i++) { double s = i / 4.0; while (k + 2 < x.length && raw[2][k + 1] < s) k++; double f = (s - raw[2][k]) / Math.max(1e-9, raw[2][k + 1] - raw[2][k]); ux[i] = x[k] + f * (x[k + 1] - x[k]); uy[i] = y[k] + f * (y[k + 1] - y[k]); }
        X = new double[n]; Y = new double[n]; C = new double[n];
        for (int i = 0; i < n; i++) { double sx = 0, sy = 0, w = 0; for (int j = -24; j <= 24; j++) { int q = Math.max(0, Math.min(n - 1, i + j)); double g = Math.exp(-j * j / 200.0); sx += g * ux[q]; sy += g * uy[q]; w += g; } X[i] = sx / w; Y[i] = sy / w; if (i > 0) C[i] = C[i - 1] + Math.hypot(X[i] - X[i - 1], Y[i] - Y[i - 1]); }
        boolean ok = true;
        for (double hz : new double[]{1, 5}) for (int m = 0; m < 4; m++) ok &= run(hz, m);
        System.out.println(ok ? "RÉSULTAT : OK" : "RÉSULTAT : ÉCHEC");
        if (!ok) System.exit(1);
    }

    static boolean run(double hz, int nav) {
        Random r = new Random(208);
        Glide g = new Glide();
        double s = 2, v = 0, t = 0, nx = 0, ny = 0, stopAt = 420, wait = 0, end = C[C.length - 1] - 60;
        ArrayList<double[]> pend = new ArrayList<>();
        double nextFix = 0, px = 0, py = 0, pvx = 0, pvy = 0, pax = 0, pay = 0, ph = 0, phv = 0, tpvx = 0, tpvy = 0, tpx = 0, tpy = 0, tph = 0, tphv = 0;
        List<Double> da = new ArrayList<>(), jerk = new ArrayList<>(), tj = new ArrayList<>(), dw = new ArrayList<>(), err = new ArrayList<>(), side = new ArrayList<>(), wa = new ArrayList<>(), twa = new ArrayList<>();
        int back = 0, k = 0;
        double worstA = 0, worstT = 0;
        while (s < end && t < 900) {
            // conducteur : 50 km/h, ralentit dans les virages, s'arrête 5 s tous les 420 m environ
            double h0 = at(s)[2], hc = Math.abs(Glide.wrap(at(Math.min(end, s + 14))[2] - h0));
            double want = Math.min(13.9, hc > 6 ? Math.sqrt(2.2 * 14 / Math.toRadians(hc)) : 13.9);
            double ds = stopAt - s;
            if (ds < 60) want = Math.min(want, Math.sqrt(2 * 2.0 * Math.max(0, ds - 0.5)));
            if (ds < 1.0 && wait < 5) { want = 0; wait += 1 / 60.0; if (wait >= 5) { stopAt += 420; wait = 0; } }
            double acc = Math.max(-2.6, Math.min(1.9, (want - v) * 1.6));
            v = Math.max(0, v + acc / 60);
            s += v / 60;
            t += 1 / 60.0;
            double[] p = at(s);
            if (t >= nextFix) {
                nextFix += 1 / hz;
                double al = Math.pow(0.75, 1 / hz), q = 2.5 * Math.sqrt(1 - al * al);
                nx = al * nx + q * r.nextGaussian();
                ny = al * ny + q * r.nextGaussian();
                double dv = Math.max(0, v + r.nextGaussian() * 0.15);
                pend.add(new double[]{t + 0.12 + r.nextDouble() * 0.12, t, p[0] + nx, p[1] + ny, dv < 0.35 ? 0 : dv, p[2]});
            }
            while (!pend.isEmpty() && pend.get(0)[0] <= t) fix(g, pend.remove(0), nav);
            g.step(t * 1000);
            if (!g.ready()) continue;
            double x = (g.lon() - lon0) * kx, y = (g.lat() - lat0) * 110540, h = g.heading();
            if (++k > 1) {
                double vx = (x - px) * 60, vy = (y - py) * 60, tvx = (p[0] - tpx) * 60, tvy = (p[1] - tpy) * 60;
                double hv = Glide.wrap(h - ph) * 60, thv = Glide.wrap(p[2] - tph) * 60;
                if (k > 200) {
                    double ax = (vx - pvx) * 60, ay = (vy - pvy) * 60, A = Math.hypot(ax, ay);
                    // accélération dans le sens de la marche, et rotation, comparées à la vraie voiture
                    double al = (Math.hypot(vx, vy) - Math.hypot(pvx, pvy)) * 60, tal = (Math.hypot(tvx, tvy) - Math.hypot(tpvx, tpvy)) * 60;
                    if (DBG && Math.abs(al) > 9) System.out.printf("  t=%.2f a=%.0f v=%.1f vaff=%.1f dist %.1f cap %.0f vrai %.0f  %s%n", t, al, v, Math.hypot(vx, vy), Math.hypot(x - p[0], y - p[1]), h, p[2], g.debug());
                    da.add(Math.abs(al - tal));
                    if (Math.abs(al) > worstA) { worstA = Math.abs(al); worstT = t; }
                    jerk.add(Math.hypot(ax - pax, ay - pay) * 60);
                    dw.add(Math.abs(hv - thv));
                    wa.add(Math.abs(hv - phv) * 60);
                    twa.add(Math.abs(thv - tphv) * 60);
                    err.add(Math.hypot(x - p[0], y - p[1]));
                    double c = Math.cos(Math.toRadians(p[2])), sn = Math.sin(Math.toRadians(p[2]));
                    side.add(Math.abs((x - p[0]) * c - (y - p[1]) * sn));
                    double hr = Math.toRadians(h);
                    if (vx * Math.sin(hr) + vy * Math.cos(hr) < -0.05) back++;
                    pax = ax; pay = ay;
                }
                pvx = vx; pvy = vy; tpvx = tvx; tpvy = tvy; phv = hv; tphv = thv;
            }
            px = x; py = y; tpx = p[0]; tpy = p[1]; ph = h; tph = p[2];
        }
        System.out.printf(Locale.ROOT, "%-14s %.0f position(s)/s : à-coups %.2f m/s² (95%% sous %.2f, pire %.1f à %.0f s) | secousse 95%% %.1f, 99%% %.1f m/s³ | rotation : écart 95%% %.1f °/s, saccade 95%% %.0f (vraie %.0f) °/s² | recul %d | écart %.1f m (95%% %.1f), côté 95%% %.1f m%n",
                nav == 0 ? "navigation" : nav == 1 ? "rue collée" : nav == 2 ? "sans carte" : "virage raté", hz, rms(da), pct(da, .95), worstA, worstT, pct(jerk, .95), pct(jerk, .99), pct(dw, .95), pct(wa, .95), pct(twa, .95), back, rms(err), pct(err, .95), pct(side, .95));
        // sans itinéraire, l'appli peut croire que la voiture va tout droit : elle doit alors revenir du carrefour
        return (back == 0 || nav % 2 == 1 && back < 500) && worstA < 60 && pct(jerk, .95) < (nav == 3 ? 120 : 30) && pct(da, .95) < (nav == 3 ? 12 : 4.5) && pct(err, .95) < (nav == 3 ? 25 : 10);
    }

    /** Comme l'appli : la position est collée sur la ligne de la carte, avec la suite de la route. */
    static void fix(Glide g, double[] f, int nav) {
        double best = 1e9, bs = 0;
        int bi = 0;
        double bt = 0;
        for (int i = 0; i + 1 < raw[0].length; i++) {
            double ax = (raw[1][i] - lon0) * kx - f[2], ay = (raw[0][i] - lat0) * 110540 - f[3], bx = (raw[1][i + 1] - lon0) * kx - f[2], by = (raw[0][i + 1] - lat0) * 110540 - f[3];
            double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
            if (l2 < 1e-6 || Math.abs(Glide.wrap(Math.toDegrees(Math.atan2(sx, sy)) - f[5])) > 70) continue;
            double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), d = Math.hypot(ax + t * sx, ay + t * sy);
            if (d < best) { best = d; bi = i; bt = t; }
        }
        double la = raw[0][bi] + bt * (raw[0][bi + 1] - raw[0][bi]), lo = raw[1][bi] + bt * (raw[1][bi + 1] - raw[1][bi]);
        int n = 1;
        double s0 = raw[2][bi] + bt * (raw[2][bi + 1] - raw[2][bi]);
        while (bi + n < raw[0].length && raw[2][bi + n] < s0 + 250) n++;
        double[] pa = new double[n], po = new double[n];
        pa[0] = la; po[0] = lo;
        for (int i = 1; i < n; i++) { pa[i] = raw[0][bi + i]; po[i] = raw[1][bi + i]; }
        if (f[4] < 0.7 || n < 2) { pa = null; po = null; }
        if (nav == 3 && pa != null) {
            // l'itinéraire tournait à gauche tous les 250 m, mais la voiture continue tout droit : l'appli suit
            // l'itinéraire jusqu'à ce que la voiture en soit nettement plus loin que de sa rue, avec un cap différent (3 à 5 m)
            double b = Math.floor((s0 + 235) / 250) * 250, past = s0 - b;
            int q = 0;
            while (q + 2 < raw[2].length && raw[2][q + 1] < b) q++;
            double fb = (b - raw[2][q]) / Math.max(1e-9, raw[2][q + 1] - raw[2][q]);
            double bla = raw[0][q] + fb * (raw[0][q + 1] - raw[0][q]), blo = raw[1][q] + fb * (raw[1][q + 1] - raw[1][q]);
            double hb = Math.atan2((raw[1][q + 1] - raw[1][q]) * kx, (raw[0][q + 1] - raw[0][q]) * 110540) - Math.PI / 2;
            double ela = bla + 200 * Math.cos(hb) / 110540, elo = blo + 200 * Math.sin(hb) / kx;
            if (b > 100 && past < 4 && past > -200) {
                ArrayList<double[]> pts = new ArrayList<>();
                if (past < -0.5) {
                    pts.add(new double[]{la, lo});
                    for (int i = 1; i < n && raw[2][bi + i] < b; i++) pts.add(new double[]{pa[i], po[i]});
                }
                pts.add(new double[]{bla, blo});
                pts.add(new double[]{ela, elo});
                pa = new double[pts.size()];
                po = new double[pts.size()];
                for (int i = 0; i < pa.length; i++) { pa[i] = pts.get(i)[0]; po[i] = pts.get(i)[1]; }
                la = pa[0];
                lo = po[0];
            }
        }
        if (nav == 1 && pa != null) {
            // sans navigation : l'appli ne connaît que la route tout droit ; au premier vrai virage, elle se trompe
            for (int i = 2; i < n; i++) {
                double h0 = Math.atan2((po[i - 1] - po[i - 2]) * kx, (pa[i - 1] - pa[i - 2]) * 110540), h1 = Math.atan2((po[i] - po[i - 1]) * kx, (pa[i] - pa[i - 1]) * 110540);
                if (Math.abs(Glide.wrap(Math.toDegrees(h1 - h0))) < 45) continue;
                pa = java.util.Arrays.copyOf(pa, i + 1);
                po = java.util.Arrays.copyOf(po, i + 1);
                pa[i] = pa[i - 1] + 200 * Math.cos(h0) / 110540;
                po[i] = po[i - 1] + 200 * Math.sin(h0) / kx;
                break;
            }
        }
        if (nav != 2) g.onFix(f[1] * 1000, la, lo, f[4], true, f[5], f[4] > 0.8, pa, po, nav == 0 || nav == 3);
        else g.onFix(f[1] * 1000, lat0 + f[3] / 110540, lon0 + f[2] / kx, f[4], true, f[5], f[4] > 0.8, null, null);
    }
}
