package be.pa.launcher208;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Inflater;

/**
 * Parkings, places de stationnement, stations, bornes, hôpitaux, églises, tours et éoliennes (fichier lieux.bin livré avec
 * l'appli, fabriqué par outils/bandes à partir d'OpenStreetMap). Aucun lien avec Android.
 */
final class Places {
    static final int LOT = 1, BAY = 2, STREET = 3, POI = 4, STRIP = 5;
    static final int FUEL = 1, CHARGE = 2, HOSPITAL = 3, PARKING = 4, CHURCH = 5, TOWER = 6, WIND = 7, WATER = 8, SIGHT = 9;
    static final int PRIVATE = 1, LEVELS = 2, UNDER = 4;
    private static final int CLAT = 20000, CLON = 30000, KEEP = 6;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    static final class Item {
        int type, kind, flags, count;    // count : places, ou hauteur (m) d'une église, d'une tour...
        double lat, lon;                 // milieu
        float head, w, l;                // place ou bande : direction de la longueur (°), largeur, longueur (m)
        int sides, slant;                // le long d'une rue : 1 gauche, 2 droite ; 0 en long, 1 en épi, 2 en bataille
        String name = "";
        double[] la, lo;                 // contour, ou ligne de la rue
    }

    private final byte[] d;
    private final int[] keys, pos, len;
    // les dernières cases lues (une case couvre une trentaine de cases de la vue 3D)
    private final int[] seen = new int[KEEP];
    private final Item[][] kept = new Item[KEEP][];
    private int turn;

    private Places(byte[] file) throws IOException {
        d = file;
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        if (d.length < 8 || d[0] != 'L' || d[1] != '2' || d[2] != '0' || d[3] != '8') throw new IOException("fichier des lieux illisible");
        int n = b.getInt(4);
        if (n < 0 || 8L + 12L * n > d.length) throw new IOException("fichier des lieux abîmé");
        keys = new int[n];
        pos = new int[n];
        len = new int[n];
        b.position(8);
        for (int i = 0; i < n; i++) {
            keys[i] = b.getInt();
            pos[i] = b.getInt();
            len[i] = b.getInt();
            if (pos[i] < 0 || len[i] < 0 || (long) pos[i] + len[i] > d.length) throw new IOException("fichier des lieux abîmé");
        }
    }

    static Places read(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream(1 << 20);
            byte[] b = new byte[65536];
            int r;
            while ((r = in.read(b)) > 0) o.write(b, 0, r);
            return new Places(o.toByteArray());
        } finally {
            in.close();
        }
    }

    /** Ce dont le milieu est dans ce rectangle ; les rues : toutes celles des cases touchées. */
    synchronized List<Item> in(double lat0, double lon0, double lat1, double lon1) {
        ArrayList<Item> res = new ArrayList<>();
        int i0 = (int) Math.floor(lat0 * 1e6 / CLAT), i1 = (int) Math.floor(lat1 * 1e6 / CLAT);
        int j0 = (int) Math.floor(lon0 * 1e6 / CLON), j1 = (int) Math.floor(lon1 * 1e6 / CLON);
        for (int i = i0; i <= i1 && i <= i0 + 2; i++) for (int j = j0; j <= j1 && j <= j0 + 2; j++)
            for (Item k : cell(i << 16 | (j & 0xffff), i, j)) if (k.type == STREET || (k.lat >= lat0 && k.lat < lat1 && k.lon >= lon0 && k.lon < lon1)) res.add(k);
        return res;
    }

    private static final Item[] NONE = new Item[0];

    private Item[] cell(int key, int i, int j) {
        for (int q = 0; q < KEEP; q++) if (kept[q] != null && seen[q] == key) return kept[q];
        int at = Arrays.binarySearch(keys, key);
        if (at < 0) return NONE;
        Item[] r = parse(at, i * CLAT, j * CLON);
        seen[turn] = key;
        kept[turn] = r;
        turn = (turn + 1) % KEEP;
        return r;
    }

    private byte[] raw = new byte[65536];
    private int p, n;

    private Item[] parse(int at, int la0, int lo0) {
        ArrayList<Item> res = new ArrayList<>();
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(d, pos[at], len[at]);
            n = p = 0;
            while (!inf.finished()) {
                if (n == raw.length) {
                    if (n > 8 << 20) break;
                    raw = Arrays.copyOf(raw, n * 2);
                }
                int r = inf.inflate(raw, n, raw.length - n);
                if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += r;
            }
            int c = var();
            for (int q = 0; q < c && p < n; q++) {
                Item k = new Item();
                k.type = u8();
                int pts = 1;
                switch (k.type) {
                    case LOT: k.flags = u8(); k.count = var(); pts = var(); break;
                    case BAY: k.head = u8() * 180f / 256; k.w = u8() / 10f; k.l = u8() / 10f; break;
                    case STREET: k.sides = u8() & 3; k.slant = Math.min(2, u8()); pts = var(); break;
                    case POI:
                        k.kind = u8();
                        k.flags = u8();
                        k.count = var();
                        int m = var();
                        if (m < 0 || m > 60 || p + m > n) throw new IllegalStateException("lieux abîmés");
                        k.name = new String(raw, p, m, UTF8);
                        p += m;
                        break;
                    case STRIP: k.head = u8() * 180f / 256; k.w = u8() / 10f; k.l = Math.min(300, var() / 10f); break;
                    default: throw new IllegalStateException("lieux abîmés");
                }
                if (pts < 1 || pts > 2000 || pts > (n - p) / 2 || k.count < 0 || k.count > 30000) throw new IllegalStateException("lieux abîmés");
                int la = la0, lo = lo0;
                k.la = new double[pts];
                k.lo = new double[pts];
                double sa = 0, so = 0;
                for (int z = 0; z < pts; z++) {
                    la += zz();
                    lo += zz();
                    if (Math.abs((long) la - la0) > 200000 || Math.abs((long) lo - lo0) > 300000) throw new IllegalStateException("lieux abîmés");
                    sa += k.la[z] = la / 1e6;
                    so += k.lo[z] = lo / 1e6;
                }
                k.lat = sa / pts;
                k.lon = so / pts;
                res.add(k);
            }
        } catch (Exception e) {
            // case abîmée : on garde ce qui a été lu avant
        } finally {
            inf.end();
        }
        return res.toArray(NONE);
    }

    private int u8() {
        if (p >= n) throw new IllegalStateException("lieux abîmés");
        return raw[p++] & 255;
    }

    private int var() {
        int v = 0, s = 0, x;
        do {
            x = u8();
            v |= (x & 127) << s;
            s += 7;
        } while (x > 127 && s < 35);
        return v;
    }

    private int zz() { int v = var(); return (v >>> 1) ^ -(v & 1); }
}
