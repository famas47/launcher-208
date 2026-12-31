package be.pa.launcher208;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.Random;

/**
 * Essais de solidité du suivi (route, bande, retard du GPS) : positions folles, trous, valeurs impossibles, fichiers abîmés.
 * Rien ne doit planter, et ce qui est donné à l'affichage doit toujours être un nombre valable.
 * Arguments : fichier des routes, fichier des bandes.
 */
public final class FuzzSuivi {
    static long checks, fails;

    static void ok(boolean b, String what) {
        checks++;
        if (!b && fails++ < 20) System.out.println("ÉCHEC : " + what);
    }

    static boolean num(double... v) { for (double x : v) if (Double.isNaN(x) || Double.isInfinite(x)) return false; return true; }

    public static void main(String[] z) throws Exception {
        long t0 = System.nanoTime();
        NavGraph g = new NavGraph(new File(z[0]));
        byte[] raw = Files.readAllBytes(new File(z[1]).toPath());
        Lanes lanes = Lanes.read(new ByteArrayInputStream(raw));
        Random r = new Random(5);
        double[] bad = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0, -1, 1e9, 95, -200};
        double slow = 0;
        for (int trip = 0; trip < 60; trip++) {
            Tracker tr = new Tracker(g, trip % 7 == 6 ? null : lanes);
            Trend v = new Trend();
            Glide gl = new Glide();
            Router ro = new Router(g);
            double lat = 50.4545 + (r.nextDouble() - 0.5) * 0.03, lon = 3.952 + (r.nextDouble() - 0.5) * 0.05, head = r.nextDouble() * 360, mps = 10, ms = 1e6;
            double[] rd = new double[5];
            Router.Route route = null;
            for (int i = 0; i < 400; i++) {
                double dt = r.nextInt(40) == 0 ? r.nextDouble() * 60 : r.nextInt(60) == 0 ? -r.nextDouble() * 3 : r.nextInt(30) == 0 ? 0 : 1;
                ms += dt * 1000;
                head += r.nextGaussian() * 25;
                mps = Math.max(0, Math.min(45, mps + r.nextGaussian() * 3));
                double kx = 111320 * Math.cos(Math.toRadians(lat));
                lat += Math.cos(Math.toRadians(head)) * mps / 110540;
                lon += Math.sin(Math.toRadians(head)) * mps / kx;
                if (Math.abs(lat - 50.4545) > 0.03 || Math.abs(lon - 3.952) > 0.05) { lat = 50.4545; lon = 3.952; }
                double la = lat, lo = lon, sp = mps, he = Glide.norm(head), ac = 5;
                switch (r.nextInt(40)) {
                    case 0: la = bad[r.nextInt(bad.length)]; break;
                    case 1: lo = bad[r.nextInt(bad.length)]; break;
                    case 2: sp = bad[r.nextInt(bad.length)]; break;
                    case 3: he = bad[r.nextInt(bad.length)]; break;
                    case 4: ac = bad[r.nextInt(bad.length)]; break;
                    default:
                }
                if (i % 90 == 50) {
                    Router.Snap a = ro.snap(lat, lon, 300, Double.NaN), b = ro.snap(50.4545 + (r.nextDouble() - 0.5) * 0.02, 3.952 + (r.nextDouble() - 0.5) * 0.03, 600, Double.NaN);
                    route = a == null || b == null || r.nextInt(4) == 0 ? null : ro.route(a, b, Double.NaN);
                    tr.setRoute(route == null ? null : route.edges);
                    if (route != null) for (Guide.Lane w : Guide.lanes(g, lanes, route, Guide.build(g, route))) ok(w.ok.length == w.turns.length && w.ok.length > 1 && num(w.at), "bandes à prendre");
                }
                if (r.nextInt(150) == 0) tr.reset();
                try {
                    v.fix(ms, la, lo, sp, r.nextInt(5) > 0, ac);
                    v.heading(ms, he, r.nextInt(8) > 0);
                    double t = ms - v.lagPos * 1000, vt = v.at(t), a = v.accel(t);
                    ok(num(vt, a) && vt >= 0 && vt < 200, "vitesse " + vt + " accélération " + a);
                    ok(v.lagMore >= 0 && v.lagMore <= 2.5, "retard " + v.lagMore);
                    long n0 = System.nanoTime();
                    Tracker.Out o = tr.fix(t, la, lo, vt, v.headingAt(t), ac, 400);
                    slow = Math.max(slow, i < 5 && trip == 0 ? 0 : (System.nanoTime() - n0) / 1e6);
                    if (o != null) {
                        ok(num(o.lat, o.lon, o.head, o.start, o.offset, o.sure, o.jump) && !Double.isInfinite(o.gate), "résultat");
                        ok(o.lane >= 0 && o.lane < o.lanes, "bande " + o.lane + "/" + o.lanes);
                        ok(o.pathLat.length == o.pathLon.length && o.pathLat.length > 1, "ligne " + o.pathLat.length);
                        for (int k = 0; k < o.pathLat.length; k++) ok(num(o.pathLat[k], o.pathLon[k]) && Math.abs(o.pathLat[k] - o.lat) < 0.05, "point " + k);
                        gl.onFix(t, o.lat, o.lon, vt, true, o.head, true, o.pathLat, o.pathLon, o.onRoute, o.start, v.lagPos, a, o.gate);
                    } else gl.onFix(t, la, lo, vt, true, he, true, null, null, false, 0, v.lagPos, a, Double.NaN);
                    for (int k = 0; k < 6; k++) {
                        gl.step(ms + k * 160);
                        if (gl.read(rd)) ok(num(rd), "affichage");
                    }
                } catch (RuntimeException e) {
                    fails++;
                    if (fails < 20) { System.out.println("ERREUR : " + e); e.printStackTrace(System.out); }
                }
            }
        }
        // fichier des bandes abîmé : une erreur propre, ou des valeurs utilisables
        int refused = 0;
        for (int i = 0; i < 60; i++) {
            byte[] b = raw.clone();
            int n = 1 + r.nextInt(30);
            for (int k = 0; k < n; k++) b[i % 2 == 0 ? r.nextInt(b.length) : r.nextInt(64)] = (byte) r.nextInt(256);
            if (i % 5 == 0) b = java.util.Arrays.copyOf(b, r.nextInt(b.length));
            try {
                Lanes l = Lanes.read(new ByteArrayInputStream(b));
                for (int k = 0; k < 300; k++) {
                    Lanes.Info in = l.at(50.4545 + (r.nextDouble() - 0.5) * 0.03, 3.952 + (r.nextDouble() - 0.5) * 0.05, r.nextDouble() * 360, 2, false, false);
                    ok(in != null && in.n >= 1 && in.n < 20 && num(in.center(0), in.lw), "bandes");
                }
            } catch (java.io.IOException e) { refused++;
            } catch (RuntimeException | OutOfMemoryError e) { refused++; if (!(e instanceof RuntimeException)) { fails++; System.out.println("mémoire : " + e); } }
        }
        System.out.printf("suivi : %d vérifications, %d échecs, calcul le plus long %.1f ms, %d fichiers abîmés refusés (%.1f s)%nRÉSULTAT : %s%n", checks, fails, slow, refused,
                (System.nanoTime() - t0) / 1e9, fails == 0 ? "OK" : "ÉCHEC");
        if (fails > 0) System.exit(1);
    }
}
