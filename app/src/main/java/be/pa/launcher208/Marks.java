package be.pa.launcher208;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Inflater;

/**
 * Passages pour piétons et lignes d'arrêt (fichier marquages.bin livré avec l'appli, fabriqué par outils/bandes à partir
 * d'OpenStreetMap). Aucun lien avec Android.
 */
final class Marks {
    static final int CROSSING = 1, LIGHT = 2, STOP = 3, YIELD = 4;
    private static final int CLAT = 20000, CLON = 30000;

    static final class Mark {
        int kind;
        double lat, lon;
        double head = Double.NaN;    // sens de marche concerné (°), NaN si inconnu
    }

    private final byte[] d;
    private final int[] keys, pos, len;

    private Marks(byte[] file) throws IOException {
        d = file;
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        if (d.length < 8 || d[0] != 'M' || d[1] != '2' || d[2] != '0' || d[3] != '8') throw new IOException("fichier des marquages illisible");
        int n = b.getInt(4);
        if (n < 0 || 8L + 12L * n > d.length) throw new IOException("fichier des marquages abîmé");
        keys = new int[n];
        pos = new int[n];
        len = new int[n];
        b.position(8);
        for (int i = 0; i < n; i++) {
            keys[i] = b.getInt();
            pos[i] = b.getInt();
            len[i] = b.getInt();
            if (pos[i] < 0 || len[i] < 0 || (long) pos[i] + len[i] > d.length) throw new IOException("fichier des marquages abîmé");
        }
    }

    static Marks read(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream o = new ByteArrayOutputStream(1 << 19);
            byte[] b = new byte[65536];
            int r;
            while ((r = in.read(b)) > 0) o.write(b, 0, r);
            return new Marks(o.toByteArray());
        } finally {
            in.close();
        }
    }

    /** Les marquages dans ce rectangle. Une case abîmée est ignorée. */
    List<Mark> in(double lat0, double lon0, double lat1, double lon1) {
        ArrayList<Mark> res = new ArrayList<>();
        int i0 = (int) Math.floor(lat0 * 1e6 / CLAT), i1 = (int) Math.floor(lat1 * 1e6 / CLAT);
        int j0 = (int) Math.floor(lon0 * 1e6 / CLON), j1 = (int) Math.floor(lon1 * 1e6 / CLON);
        for (int i = i0; i <= i1 && i <= i0 + 2; i++) for (int j = j0; j <= j1 && j <= j0 + 2; j++) {
            int at = Arrays.binarySearch(keys, i << 16 | j);
            if (at < 0) continue;
            Inflater inf = new Inflater(true);
            try {
                inf.setInput(d, pos[at], len[at]);
                byte[] raw = new byte[8192];
                int n = 0;
                while (!inf.finished()) {
                    if (n == raw.length) {
                        if (n > 4 << 20) break;
                        raw = Arrays.copyOf(raw, n * 2);
                    }
                    int r = inf.inflate(raw, n, raw.length - n);
                    if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    n += r;
                }
                int[] p = {0};
                int c = zz(raw, p, n), la = i * CLAT, lo = j * CLON;
                for (int q = 0; q < c && p[0] + 1 < n; q++) {
                    int k = raw[p[0]++] & 255, h = raw[p[0]++] & 255;
                    la += zz(raw, p, n);
                    lo += zz(raw, p, n);
                    if (k < 1 || k > 4 || la / 1e6 < lat0 || la / 1e6 > lat1 || lo / 1e6 < lon0 || lo / 1e6 > lon1) continue;
                    Mark m = new Mark();
                    m.kind = k;
                    m.lat = la / 1e6;
                    m.lon = lo / 1e6;
                    if (h > 0) m.head = (h - 1) * 360.0 / 254;
                    res.add(m);
                }
            } catch (Exception e) {
                // case abîmée : pas de marquage ici
            } finally {
                inf.end();
            }
        }
        return res;
    }

    private static int zz(byte[] b, int[] p, int n) {
        int v = 0, s = 0, x;
        do {
            if (p[0] >= n) throw new IllegalStateException("marquages abîmés");
            x = b[p[0]++] & 255;
            v |= (x & 127) << s;
            s += 7;
        } while (x > 127 && s < 35);
        return (v >>> 1) ^ -(v & 1);
    }
}
