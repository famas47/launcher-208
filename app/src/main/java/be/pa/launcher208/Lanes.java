package be.pa.launcher208;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Inflater;

/**
 * Les bandes de circulation (fichier bandes.bin livré avec l'appli, fabriqué par outils/bandes à partir d'OpenStreetMap) :
 * combien dans mon sens, combien en face, où elles se trouvent par rapport à la ligne de la carte, et les flèches
 * peintes au sol. Les routes absentes du fichier sont ordinaires : une bande par sens (voir {@link #usual}).
 * Aucun lien avec Android. Utilisable par plusieurs fils.
 */
final class Lanes {
    static final int LEFT = 1, THROUGH = 2, RIGHT = 4, MERGE = 8, BUS = 128;
    private static final int CLAT = 20000, CLON = 30000;

    /** Une route de la carte et ses bandes. */
    static final class Way {
        int rank, f, b, m;
        boolean oneway;
        double lw, off;
        int[] tf, tb;            // flèches, de gauche à droite dans chaque sens (null : aucune)
        int[] la, lo;            // points, millionièmes de degré
    }

    /** Les bandes vues par un conducteur qui roule dans un sens donné. Distances en mètres, + = à droite. */
    static final class Info {
        int n = 1;               // bandes dans mon sens
        int opp;                 // bandes en face (et bande centrale)
        double lw = 3.1;         // largeur d'une bande
        double off;              // milieu de la chaussée par rapport à la ligne de la carte
        int[] turns;             // flèches de mes bandes (de gauche à droite), ou null
        boolean shared;          // une seule bande pour les deux sens : on roule au milieu
        boolean known;           // vient du fichier (sinon : route ordinaire)

        /** Milieu de ma bande i (0 = la plus à gauche), par rapport à la ligne de la carte. */
        double center(int i) {
            if (shared) return off;
            return off + (-(n + opp) / 2.0 + opp + i + 0.5) * lw;
        }

        double leftEdge() { return center(0) - lw / 2; }

        double rightEdge() { return center(n - 1) + lw / 2; }

        boolean bus(int i) { return turns != null && (turns[i] & BUS) != 0; }

        /** La bande i permet-elle cette manœuvre (LEFT, THROUGH, RIGHT) ? Sans flèche : à gauche tout à gauche, etc. */
        boolean allows(int i, int move) {
            int t = turns == null ? 0 : turns[i] & 7;
            if (t != 0) return (t & move) != 0;
            if (n == 1 || move == THROUGH) return true;
            return move == LEFT ? i == 0 : i == n - 1;
        }

        boolean same(Info o) { return o != null && n == o.n && opp == o.opp && Math.abs(lw - o.lw) < 0.05 && Math.abs(off - o.off) < 0.05 && shared == o.shared; }

        @Override public String toString() {
            return n + (opp > 0 ? "+" + opp : "") + (shared ? " partagée" : "") + (turns == null ? "" : " " + Arrays.toString(turns));
        }
    }

    private final byte[] d;
    private final int[] keys, pos, len;
    private final LinkedHashMap<Integer, List<Way>> cache = new LinkedHashMap<Integer, List<Way>>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, List<Way>> e) { return size() > 12; }
    };

    Lanes(byte[] file) throws IOException {
        d = file;
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        if (d.length < 8 || d[0] != 'B' || d[1] != '2' || d[2] != '0' || d[3] != '8') throw new IOException("fichier des bandes illisible");
        int n = b.getInt(4);
        if (n < 0 || 8L + 12L * n > d.length) throw new IOException("fichier des bandes abîmé");
        keys = new int[n];
        pos = new int[n];
        len = new int[n];
        b.position(8);
        for (int i = 0; i < n; i++) {
            keys[i] = b.getInt();
            pos[i] = b.getInt();
            len[i] = b.getInt();
            if (pos[i] < 0 || len[i] < 0 || (long) pos[i] + len[i] > d.length) throw new IOException("fichier des bandes abîmé");
        }
    }

    static Lanes read(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream(1 << 20);
            byte[] b = new byte[65536];
            int r;
            while ((r = in.read(b)) > 0) o.write(b, 0, r);
            return new Lanes(o.toByteArray());
        } finally {
            in.close();
        }
    }

    private byte[] raw = new byte[64 * 1024];
    private int p, end;

    private int u8() { if (p >= end) throw new IllegalStateException("bandes abîmées"); return raw[p++] & 255; }

    private int var() {
        int v = 0, s = 0, b;
        do { b = u8(); v |= (b & 127) << s; s += 7; } while (b > 127 && s < 35);
        return v;
    }

    private int zz() { int v = var(); return (v >>> 1) ^ -(v & 1); }

    private synchronized List<Way> cell(int i, int j) {
        int k = i << 16 | j;
        List<Way> l = cache.get(k);
        if (l != null) return l;
        l = new ArrayList<>();
        int at = Arrays.binarySearch(keys, k);
        if (at >= 0) {
            Inflater inf = new Inflater(true);
            try {
                inf.setInput(d, pos[at], len[at]);
                int n = 0;
                while (!inf.finished()) {
                    if (n == raw.length) {
                        if (n > 8 << 20) throw new IllegalStateException("bandes abîmées");
                        raw = Arrays.copyOf(raw, n * 2);
                    }
                    int r = inf.inflate(raw, n, raw.length - n);
                    if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    n += r;
                }
                p = 0;
                end = n;
                int c = var();
                for (int q = 0; q < c; q++) {
                    Way w = new Way();
                    int fl = u8(), fb = u8();
                    w.oneway = (fl & 1) != 0;
                    w.rank = fl >> 4;
                    w.f = fb & 15;
                    w.b = fb >> 4;
                    w.m = u8();
                    w.lw = Math.max(2, Math.min(5, u8() / 10.0));
                    w.off = zz() / 10.0;
                    if ((fl & 2) != 0) {
                        w.tf = new int[w.f];
                        w.tb = new int[w.b];
                        for (int x = 0; x < w.f; x++) w.tf[x] = u8();
                        for (int x = 0; x < w.b; x++) w.tb[x] = u8();
                    }
                    int np = var();
                    if (np < 2 || np > end - p) throw new IllegalStateException("bandes abîmées");
                    w.la = new int[np];
                    w.lo = new int[np];
                    int la = i * CLAT, lo = j * CLON;
                    for (int x = 0; x < np; x++) { la += zz(); lo += zz(); w.la[x] = la; w.lo[x] = lo; }
                    l.add(w);
                }
            } catch (Exception e) {
                // case abîmée : routes ordinaires
            } finally {
                inf.end();
            }
        }
        cache.put(k, l);
        return l;
    }

    /** La route du fichier qui passe ici dans cette direction (à 180° près), ou null. */
    Way way(double lat, double lon, double heading) {
        int i = (int) Math.floor(lat * 1e6 / CLAT), j = (int) Math.floor(lon * 1e6 / CLON);
        double kx = 111320.0 * Math.cos(Math.toRadians(lat)) / 1e6, ky = 0.110540;
        double x0 = lon * 1e6, y0 = lat * 1e6, best = 1.6;
        Way res = null;
        for (Way w : cell(i, j)) {
            for (int k = 0; k + 1 < w.la.length; k++) {
                double ax = (w.lo[k] - x0) * kx, ay = (w.la[k] - y0) * ky, bx = (w.lo[k + 1] - x0) * kx, by = (w.la[k + 1] - y0) * ky;
                if (Math.min(ax, bx) > 2 || Math.max(ax, bx) < -2 || Math.min(ay, by) > 2 || Math.max(ay, by) < -2) continue;
                double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
                if (l2 < 0.01) continue;
                double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2));
                double dd = Math.hypot(ax + t * sx, ay + t * sy);
                if (dd >= best) continue;
                double da = Math.abs(Glide.wrap(Math.toDegrees(Math.atan2(sx, sy)) - heading));
                if (Math.min(da, 180 - da) > 15) continue;
                best = dd;
                res = w;
            }
        }
        return res;
    }

    /** Une route parcourue dans le sens de ses points (forward) ou à contresens de ses points. */
    static Info view(Way w, boolean forward) {
        Info r = new Info();
        r.known = true;
        r.lw = w.lw;
        r.off = forward ? w.off : -w.off;
        int mine = forward ? w.f : w.b, other = forward ? w.b : w.f;
        if (w.oneway) { mine = w.f; other = 0; }
        if (mine == 0) {
            r.shared = true;
            return r;
        }
        r.n = mine;
        r.opp = other + w.m;
        int[] t = w.oneway || forward ? w.tf : w.tb;
        r.turns = t != null && t.length == mine ? t : null;
        return r;
    }

    /** Route ordinaire (absente du fichier) : une bande par sens, ou sens unique. */
    static Info usual(int rank, boolean oneway, boolean link) {
        Info r = new Info();
        r.lw = rank == 0 ? 3.6 : rank == 1 ? 3.4 : 3.1;
        if (oneway) {
            r.n = rank <= 1 && !link ? 2 : 1;
            return r;
        }
        r.opp = 1;
        switch (rank) { // largeurs habituelles, comme dans la vue 3D
            case 0: case 1: case 2: r.lw = 3.7; break;
            case 3: r.lw = 3.4; break;
            case 4: r.lw = 3.1; break;
            case 5: r.lw = 2.6; break;
            case 6: r.lw = 2.65; break;
            default: r.shared = true; r.opp = 0;
        }
        return r;
    }

    /** Les bandes à cet endroit, dans ce sens de marche. */
    Info at(double lat, double lon, double heading, int rank, boolean oneway, boolean link) {
        Way w = way(lat, lon, heading);
        if (w == null) return usual(rank, oneway, link);
        boolean fw = true;
        // sens des points de la route à cet endroit
        double kx = Math.cos(Math.toRadians(lat)), best = 1e18;
        for (int k = 0; k + 1 < w.la.length; k++) {
            double ax = (w.lo[k] - lon * 1e6) * kx, ay = w.la[k] - lat * 1e6, bx = (w.lo[k + 1] - lon * 1e6) * kx, by = w.la[k + 1] - lat * 1e6;
            double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
            if (l2 < 1) continue;
            double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), dd = Math.hypot(ax + t * sx, ay + t * sy);
            if (dd < best) { best = dd; fw = Math.abs(Glide.wrap(Math.toDegrees(Math.atan2(sx, sy)) - heading)) < 90; }
        }
        return view(w, fw);
    }
}
