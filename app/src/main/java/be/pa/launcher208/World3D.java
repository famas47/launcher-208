package be.pa.launcher208;

import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.zip.Inflater;

/**
 * Le monde de la vue 3D : lit une case d'environ 400 m dans le fichier préparé d'avance (outils/vue3d) et en
 * fait des triangles prêts pour la puce graphique. Travaille sur un fil à part, jamais pendant une image.
 * Aucun lien avec Android : vérifié aussi sur ordinateur.
 *
 * Positions : entiers courts, par pas de 2 cm depuis le coin sud-ouest de la case (x vers l'est, y vers le nord).
 */
final class World3D implements Closeable {
    static final double DLAT = 0.0036, DLON = 0.0056, KY = 110540.0;
    static final float UNIT = 0.02f;
    static final int C_PATH = 7, C_RAIL = 8, C_TRAM = 9, C_STREAM = 10;
    static final int F_ONEWAY = 1, F_BRIDGE = 2, F_TUNNEL = 4, F_J0 = 8, F_J1 = 16, F_ROUND = 32;
    // couleurs des volumes et des zones (numéro dans la palette de Render3D)
    static final int V_BUILDING = 0, V_FOREST = 1, V_TREE = 2, V_POLE = 3, V_ROOF = 4, V_LAMP = 5, V_RED = 6, V_PINE = 7;
    static final int L_PATH = 0, L_ROAD = 1, L_RAIL = 2, L_WATER = 3, L_MARK = 4, L_ROUTE = 5, L_TUNNEL = 6, L_MOTORWAY = 7;

    /** Bandes de circulation exactes (Lanes), si elles sont connues : marquages et flèches au sol. */
    static volatile Lanes lanes;
    /** Passages pour piétons et lignes d'arrêt, s'ils sont connus. */
    static volatile Marks marks;
    /** Parkings, stations, églises..., s'ils sont connus. */
    static volatile Places places;
    /** Toits en pente sur les maisons (un peu plus de triangles : pas pour les puces lentes). */
    static volatile boolean roofs = true;

    private final RandomAccessFile f;
    private final int[] keys, pos, len;
    private final Inflater inf = new Inflater(true);

    World3D(File file) throws IOException {
        f = new RandomAccessFile(file, "r");
        try {
            byte[] h = new byte[8];
            f.readFully(h);
            ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
            if (h[0] != 'L' || h[1] != '3' || h[2] != 'D' || h[3] != '1') throw new IOException("fichier 3D illisible");
            int n = b.getInt(4);
            if (n <= 0 || n > 2_000_000 || 8L + 12L * n > f.length()) throw new IOException("fichier 3D abîmé");
            byte[] ix = new byte[12 * n];
            f.readFully(ix);
            b = ByteBuffer.wrap(ix).order(ByteOrder.LITTLE_ENDIAN);
            keys = new int[n];
            pos = new int[n];
            len = new int[n];
            for (int i = 0; i < n; i++) { keys[i] = b.getInt(); pos[i] = b.getInt(); len[i] = b.getInt(); }
            long end = (pos[n - 1] & 0xffffffffL) + len[n - 1];
            if (end > f.length()) throw new EOFException("fichier 3D incomplet");
        } catch (IOException | RuntimeException e) {
            f.close();
            throw e;
        }
    }

    @Override public void close() throws IOException { f.close(); inf.end(); }

    int size() { return keys.length; }
    static int key(int ix, int iy) { return iy << 16 | ix; }
    static int ix(double lon) { return (int) Math.floor(lon / DLON); }
    static int iy(double lat) { return (int) Math.floor(lat / DLAT); }
    static double kx(int iy) { return 111320.0 * Math.cos(Math.toRadians((iy + 0.5) * DLAT)); }

    /** Le fichier connaît-il cet endroit (Belgique) ? */
    boolean covers(double lat, double lon) { return Arrays.binarySearch(keys, key(ix(lon), iy(lat))) >= 0; }

    // ---------- Une case, prête à dessiner ----------

    /** Triangles d'une case. Volumes : tampons d'au plus 60 000 sommets (numéros sur 16 bits). */
    static final class Tile {
        int key, ix, iy;
        ByteBuffer groundV, groundI; int groundN;
        ByteBuffer lineV, lineI;
        /** Fin (dans les numéros) de : eau et chemins, routes au sol, voies ferrées, routes et voies sur pont. */
        final int[] lineEnd = new int[4];
        ByteBuffer markV, markI;
        /** Lumière des lampadaires au sol (la nuit) : disques doux. */
        ByteBuffer glowV, glowI; int glowN;
        /** Rues de ville (dans les numéros des routes au sol) : bordées de trottoirs. */
        int walkFrom, walkTo;
        boolean town;
        final int[] markEnd = new int[2]; // au sol, puis sur pont
        final ArrayList<ByteBuffer> volV = new ArrayList<>(), volI = new ArrayList<>();
        int volFar;      // dans le premier tampon : fin des gros bâtiments (les seuls dessinés au loin)
        float[] solids; // bâtiments et arbres : centre x, y (m), rayon, hauteur
        int buildings, trees, bytes;
        float maxH;
        final ArrayList<Label> labels = new ArrayList<>();
        final ArrayList<Spot> spots = new ArrayList<>();
    }

    /** Un lieu utile (sorte : Places.FUEL...) : position (m dans la case). */
    static final class Spot { int kind, flags, count; String name; float x, y; }

    /** Un nom de rue, au milieu d'un morceau de route : position (m dans la case), direction, importance. */
    static final class Label { String name; float x, y, dx, dy, len; int cls; }

    private byte[] raw = new byte[256 * 1024];
    private int p, end;

    private int u8() { return raw[p++] & 255; }
    private int var() {
        int v = 0, s = 0, b;
        do { b = raw[p++]; v |= (b & 127) << s; s += 7; } while (b < 0 && s < 35);
        return v;
    }
    /** Un nombre d'éléments : jamais plus que d'octets restants (sinon la case est abîmée). */
    private int count() {
        int v = var();
        if (v < 0 || v > end - p) throw new IllegalStateException("case abîmée");
        return v;
    }
    private int zz() { int v = var(); return (v >>> 1) ^ -(v & 1); }

    /** Lit et prépare une case, ou null si elle est vide (hors de Belgique) ou abîmée. */
    Tile load(int key) throws IOException {
        int i = Arrays.binarySearch(keys, key);
        if (i < 0) return null;
        byte[] c = new byte[len[i]];
        f.seek(pos[i] & 0xffffffffL);
        f.readFully(c);
        inf.reset();
        inf.setInput(c);
        int n = 0;
        try {
            while (!inf.finished()) {
                if (n == raw.length) {
                    if (n > 32 << 20) throw new IOException("case trop grosse");
                    raw = Arrays.copyOf(raw, n * 2);
                }
                int r = inf.inflate(raw, n, raw.length - n);
                if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += r;
            }
        } catch (java.util.zip.DataFormatException e) {
            throw new IOException("case abîmée");
        }
        p = 0;
        end = n;
        Tile t = new Tile();
        t.key = key;
        t.ix = key & 0xffff;
        t.iy = key >>> 16;
        vols.clear();
        cur = null;
        areas(t);
        nearby(t);
        lines(t);
        t.groundV = grass.vb();
        t.groundI = grass.ib();
        t.groundN = grass.ni;
        volumes(t);
        if (p > end) throw new IOException("case abîmée");
        for (Mesh m : vols) {
            if (m.ni == 0) continue;
            t.volV.add(m.vb());
            t.volI.add(m.ib());
        }
        for (ByteBuffer b : t.volV) t.bytes += b.capacity();
        t.bytes += t.groundV.capacity() + t.lineV.capacity() + t.markV.capacity();
        return t;
    }

    // ---------- Tampons qui grandissent ----------
    static final class Mesh {
        final int stride;
        byte[] v;
        short[] ix = new short[3072];
        int nv, ni;
        Mesh(int stride) { this.stride = stride; v = new byte[stride * 1024]; }
        int need() {
            int o = nv * stride;
            if (o + stride > v.length) v = Arrays.copyOf(v, v.length * 2);
            nv++;
            return o;
        }
        void sh(int o, int x) {
            x = x > 32767 ? 32767 : x < -32768 ? -32768 : x;
            v[o] = (byte) x;
            v[o + 1] = (byte) (x >> 8);
        }
        void tri(int a, int b, int c) {
            if (ni > 3 << 20) throw new IllegalStateException("case abîmée");
            if (ni + 3 > ix.length) ix = Arrays.copyOf(ix, ix.length * 2);
            ix[ni++] = (short) a;
            ix[ni++] = (short) b;
            ix[ni++] = (short) c;
        }
        ByteBuffer vb() {
            ByteBuffer b = ByteBuffer.allocateDirect(nv * stride).order(ByteOrder.nativeOrder());
            b.put(v, 0, nv * stride).position(0);
            return b;
        }
        ByteBuffer ib() {
            ByteBuffer b = ByteBuffer.allocateDirect(ni * 2).order(ByteOrder.nativeOrder());
            b.asShortBuffer().put(ix, 0, ni);
            return b;
        }
    }

    // ---------- Zones : eau, prés, parcs ; forêts en relief ----------
    /** Sommet au sol : x, y, couleur, 0 (4 entiers courts). */
    private void areas(Tile t) {
        Mesh g = grass = new Mesh(8);
        int w = (int) Math.round(DLON * kx(t.iy) * 10), hgt = (int) Math.round(DLAT * KY * 10);
        int n = count();
        for (int a = 0; a < n; a++) {
            int kind = u8(), nv = count();
            int[] xs = new int[nv], ys = new int[nv];
            int x = 0, y = 0;
            for (int i = 0; i < nv; i++) { x += zz(); y += zz(); xs[i] = x; ys[i] = y; }
            int nr = count();
            int[] ends = new int[nr];
            for (int i = 0; i < nr; i++) {
                ends[i] = var();
                if (ends[i] > nv || ends[i] <= (i == 0 ? 0 : ends[i - 1])) throw new IllegalStateException("case abîmée");
            }
            int nt = count(), q = 0;
            int[] tr = new int[nt * 3];
            for (int i = 0; i < tr.length; i++) {
                q += zz();
                if (q < 0 || q >= nv) throw new IllegalStateException("case abîmée");
                tr[i] = q;
            }
            if (kind > 7) continue;
            if (kind != 3) {
                if (g.nv + nv > 60000) continue;
                int base = g.nv;
                for (int i = 0; i < nv; i++) {
                    int o = g.need();
                    g.sh(o, xs[i] * 5);
                    g.sh(o + 2, ys[i] * 5);
                    g.sh(o + 4, kind);
                    g.sh(o + 6, 0);
                }
                for (int i = 0; i < tr.length; i += 3) g.tri(base + tr[i], base + tr[i + 1], base + tr[i + 2]);
            } else {
                forest(xs, ys, ends, tr, w, hgt);
            }
        }
    }

    private Mesh grass;    // sol de la case en cours (les îlots des ronds-points s'y ajoutent)

    private static final int FOREST_H = 275; // 5,5 m

    private void forest(int[] xs, int[] ys, int[] ends, int[] tr, int w, int h) {
        int s = 0;
        for (int end : ends) {
            double ar = 0;
            for (int i = s, j = end - 1; i < end; j = i++) ar += (double) xs[j] * ys[i] - (double) xs[i] * ys[j];
            for (int i = s; i < end; i++) {
                int j = i + 1 == end ? s : i + 1;
                // bord de la case : la forêt continue à côté, pas de mur
                if ((xs[i] <= 1 && xs[j] <= 1) || (xs[i] >= w - 1 && xs[j] >= w - 1)
                        || (ys[i] <= 1 && ys[j] <= 1) || (ys[i] >= h - 1 && ys[j] >= h - 1)) continue;
                boolean ccw = ar > 0 == (s == 0); // contour extérieur dans un sens, clairières dans l'autre
                if (ccw) wall(xs[i] * 5, ys[i] * 5, xs[j] * 5, ys[j] * 5, FOREST_H, xs[i] * 5, ys[i] * 5, V_FOREST);
                else wall(xs[j] * 5, ys[j] * 5, xs[i] * 5, ys[i] * 5, FOREST_H, xs[i] * 5, ys[i] * 5, V_FOREST);
            }
            s = end;
        }
        room(xs.length);
        int base = cur.nv;
        for (int i = 0; i < xs.length; i++) vert(xs[i] * 5, ys[i] * 5, FOREST_H, 0, 0, 127, V_FOREST, xs[i] * 5, ys[i] * 5);
        for (int i = 0; i < tr.length; i += 3) {
            int a = tr[i], b = tr[i + 1], c = tr[i + 2];
            long cr = (long) (xs[b] - xs[a]) * (ys[c] - ys[a]) - (long) (xs[c] - xs[a]) * (ys[b] - ys[a]);
            if (cr > 0) cur.tri(base + a, base + b, base + c);
            else cur.tri(base + a, base + c, base + b);
        }
    }

    // ---------- Volumes ----------
    private final ArrayList<Mesh> vols = new ArrayList<>();
    private Mesh cur;

    private void room(int nv) {
        if (nv > 60000) throw new IllegalStateException("case abîmée");
        if (cur == null || cur.nv + nv > 60000) { cur = new Mesh(16); vols.add(cur); }
    }

    /** Sommet : x, y, z, centre x, centre y (courts), normale x, y, z, couleur (octets), 2 octets libres. */
    private void vert(int x, int y, int z, int nx, int ny, int nz, int col, int cx, int cy) {
        int o = cur.need();
        cur.sh(o, x);
        cur.sh(o + 2, y);
        cur.sh(o + 4, z);
        cur.sh(o + 6, col | info);
        cur.sh(o + 8, cx);
        cur.sh(o + 10, cy);
        cur.v[o + 12] = (byte) nx;
        cur.v[o + 13] = (byte) ny;
        cur.v[o + 14] = (byte) nz;
        cur.v[o + 15] = tint;
    }
    private int info;     // rayon (m) << 3 | hauteur (par 2 m) << 9 : pour effacer ce qui cache la route
    private byte tint;    // teinte de ce bâtiment ou de cet arbre, −127 à 127

    private float[] solid = new float[1024];
    private int nSolid;

    private void about(int x, int y, double r, double h, int seed) {
        info = (int) Math.max(1, Math.min(63, r)) << 3 | (int) Math.max(1, Math.min(63, Math.ceil(h / 2))) << 9;
        seed ^= seed >>> 15;
        seed *= 0x2c1b3c6d;
        seed ^= seed >>> 12;
        tint = (byte) ((seed & 0x7fffffff) % 255 - 127);
        if (nSolid + 4 > solid.length) solid = Arrays.copyOf(solid, solid.length * 2);
        solid[nSolid++] = x * UNIT;
        solid[nSolid++] = y * UNIT;
        solid[nSolid++] = info >> 3 & 63;
        solid[nSolid++] = (info >> 9) * 2;
    }

    /** Mur de a vers b (contour dans le sens inverse des aiguilles d'une montre : l'extérieur est à droite). */
    private void wall(int ax, int ay, int bx, int by, int h, int cx, int cy, int col) {
        double dx = bx - ax, dy = by - ay, l = Math.sqrt(dx * dx + dy * dy);
        if (l < 1) return;
        int nx = (int) Math.round(dy / l * 127), ny = (int) Math.round(-dx / l * 127);
        room(4);
        int b = cur.nv;
        vert(ax, ay, 0, nx, ny, 0, col, cx, cy);
        vert(bx, by, 0, nx, ny, 0, col, cx, cy);
        vert(bx, by, h, nx, ny, 0, col, cx, cy);
        vert(ax, ay, h, nx, ny, 0, col, cx, cy);
        cur.tri(b, b + 1, b + 2);
        cur.tri(b, b + 2, b + 3);
    }

    private static final int MAX_TREES = 260;
    /** Feuillage d'un arbre : 6 côtés, 3 étages et une pointe (19 sommets). */
    private static final double[][] HEX = new double[6][2];
    static { for (int i = 0; i < 6; i++) { HEX[i][0] = Math.cos(i * Math.PI / 3); HEX[i][1] = Math.sin(i * Math.PI / 3); } }

    /** Un sapin : deux cônes. */
    private void pine(int x, int y, double r, double h) {
        for (int k = 0; k < 2; k++) {
            int b = cur.nv, z0 = (int) (h * (k == 0 ? 0.12 : 0.45)), z1 = (int) (h * (k == 0 ? 0.72 : 1));
            double rr = r * (k == 0 ? 0.85 : 0.6);
            for (double[] c : HEX) vert(x + (int) (c[0] * rr), y + (int) (c[1] * rr), z0, (int) (c[0] * 115), (int) (c[1] * 115), 30, V_PINE, x, y);
            vert(x, y, z1, 0, 0, 110, V_PINE, x, y);
            for (int i = 0; i < 6; i++) cur.tri(b + i, b + (i + 1) % 6, b + 6);
        }
    }

    private void tree(int x, int y) {
        int hs = (x * 7919 ^ y * 104729) & 0x7fffffff;
        double r = (1.7 + (hs % 100) / 100.0 * 1.1) * 50, h = (5.2 + (hs / 100 % 100) / 100.0 * 2.8) * 50;
        room(20);
        about(x, y, r * UNIT, h * UNIT, hs);
        if (hs / 7 % 6 == 0) { pine(x, y, r, h * 1.15); return; }
        int b = cur.nv;
        for (int k = 0; k < 3; k++) {
            double rr = r * CROWN[k][0], z = h * CROWN[k][1];
            for (double[] c : HEX) vert(x + (int) (c[0] * rr), y + (int) (c[1] * rr), (int) z, (int) (c[0] * CROWN[k][2]), (int) (c[1] * CROWN[k][2]), (int) CROWN[k][3], V_TREE, x, y);
        }
        vert(x, y, (int) h, 0, 0, 127, V_TREE, x, y);
        for (int i = 0; i < 6; i++) {
            int j = (i + 1) % 6;
            for (int k = 0; k < 12; k += 6) {
                cur.tri(b + k + i, b + k + j, b + k + 6 + j);
                cur.tri(b + k + i, b + k + 6 + j, b + k + 6 + i);
            }
            cur.tri(b + 12 + i, b + 12 + j, b + 18);
        }
    }

    /** Étages du feuillage : rayon, hauteur, normale (à plat, vers le haut). */
    private static final double[][] CROWN = {{0.62, 0.22, 100, -70}, {1, 0.52, 120, 20}, {0.72, 0.85, 80, 95}};

    private void box(int x, int y, int z0, int z1, int r, int col) {
        int[][] c = {{x - r, y - r}, {x + r, y - r}, {x + r, y + r}, {x - r, y + r}};
        for (int i = 0; i < 4; i++) {
            int[] a = c[i], b = c[(i + 1) % 4];
            int o = cur == null ? 0 : cur.nv;
            room(8);
            o = cur.nv;
            wall(a[0], a[1], b[0], b[1], z1, x, y, col);
            if (cur.nv == o + 4) { cur.sh(o * 16 + 4, z0); cur.sh((o + 1) * 16 + 4, z0); }
        }
        room(4);
        int o = cur.nv;
        for (int[] q : c) vert(q[0], q[1], z1, 0, 0, 127, col, x, y);
        cur.tri(o, o + 1, o + 2);
        cur.tri(o, o + 2, o + 3);
    }

    private void volumes(Tile t) {
        int np = count();
        int[] px = new int[np], py = new int[np], pk = new int[np];
        for (int i = 0; i < np; i++) {
            pk[i] = u8();
            px[i] = var() * 5;
            py[i] = var() * 5;
            if (pk[i] == 1) aside(px, py, i);
        }
        info = 0;
        tint = 0;
        nSolid = 0;
        // les bâtiments d'abord, du plus gros au plus petit : au loin, on n'envoie que le début
        ArrayList<Mesh> forests = new ArrayList<>(vols);
        vols.clear();
        cur = null;
        int nb = count();
        t.buildings = nb;
        int[] xs = new int[128], ys = new int[128];
        boolean far = true;
        for (int i = 0; i < nb; i++) {
            int h = Math.min(20000, var() * 10), n = count();
            if (n < 3) throw new IllegalStateException("case abîmée");
            if (n > xs.length) { xs = new int[n]; ys = new int[n]; }
            // (murs mitoyens signalés dans le fichier : dessinés quand même, car le voisin peut s'aplatir devant la caméra)
            int party = raw[p] & 127;
            p += (n + 6) / 7;
            int x = 0, y = 0;
            long sx = 0, sy = 0, ar = 0;
            for (int q = 0; q < n; q++) {
                x += zz();
                y += zz();
                xs[q] = x * 10;
                ys[q] = y * 10;
                sx += xs[q];
                sy += ys[q];
            }
            for (int q = 0, j = n - 1; q < n; j = q++) ar += (long) xs[j] * ys[q] - (long) xs[q] * ys[j];
            int cx = (int) (sx / n), cy = (int) (sy / n);
            double m3 = Math.abs(ar) * 0.5 * UNIT * UNIT * h * UNIT;
            if (far && (m3 < 900 || vols.size() > 1)) { far = false; t.volFar = vols.isEmpty() ? 0 : vols.get(0).ni; }
            t.maxH = Math.max(t.maxH, h * UNIT);
            boolean ccw = ar >= 0;
            about(cx, cy, Math.sqrt(Math.abs(ar) * 0.5 / Math.PI) * UNIT, h * UNIT, cx * 7919 ^ cy * 104729 ^ t.key);
            if (roofs && n == 4 && house(xs, ys, h, cx, cy, ccw, party)) continue;
            for (int q = 0; q < n; q++) {
                int j = q + 1 == n ? 0 : q + 1;
                if (ccw) wall(xs[q], ys[q], xs[j], ys[j], h, cx, cy, V_BUILDING);
                else wall(xs[j], ys[j], xs[q], ys[q], h, cx, cy, V_BUILDING);
            }
            room(n);
            int b = cur.nv;
            for (int q = 0; q < n; q++) vert(xs[q], ys[q], h, 0, 0, 127, V_BUILDING, cx, cy);
            ear(xs, ys, n, b, ccw);
        }
        if (far) t.volFar = vols.isEmpty() ? 0 : vols.get(0).ni;
        info = 0;
        int trees = 0, step = Math.max(1, (np + MAX_TREES - 1) / MAX_TREES);
        for (int i = 0; i < np; i++) {
            if (pk[i] == 1) {
                info = 0;
                box(px[i], py[i], 0, 130, 4, V_POLE);
                box(px[i], py[i], 125, 175, 9, V_POLE);
            } else if (i % step == 0) { tree(px[i], py[i]); trees++; }
        }
        t.trees = trees;
        for (float[] g : greens) if (g[2] > 5) { // quelques arbres au milieu du rond-point
            int n = g[2] > 11 ? 5 : 1;
            for (int i = 0; i < n; i++) { double a = i * 2.4; float r = n == 1 ? 0 : g[2] * 0.45f; tree(Math.round((g[0] + r * (float) Math.cos(a)) / UNIT), Math.round((g[1] + r * (float) Math.sin(a)) / UNIT)); }
        }
        if (roofs) for (Spot s : t.spots) landmark(s);
        t.solids = Arrays.copyOf(solid, nSolid);
        t.town = nb >= 25;
        info = 0;
        tint = 0;
        Mesh glow = new Mesh(8);
        if (roofs) {
            roadside();
            roadSigns();
            info = 0;
            tint = 0;
            lamps(t, glow);
        }
        t.glowV = glow.vb();
        t.glowI = glow.ib();
        t.glowN = glow.ni;
        vols.addAll(forests);
        t.maxH = Math.max(t.maxH, 9);
    }

    /** Parapets des ponts, glissières des autoroutes, barrières des passages à niveau. */
    private void roadside() {
        for (Road r : road) {
            boolean bridge = (r.fl & F_BRIDGE) != 0 && r.lay >= 0 && r.c != C_STREAM && r.c != C_PATH, fast = r.c == 0 && (r.fl & (F_TUNNEL | F_ROUND)) == 0;
            if (!bridge && !fast) continue;
            if (cur != null && vols.size() > 3) return;
            float len = 0, s = 0;
            for (int i = 1; i < r.n; i++) len += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
            float a = bridge ? 0 : (r.fl & F_J0) != 0 ? 40 : 0, b = len - (bridge ? 0 : (r.fl & F_J1) != 0 ? 40 : 0);
            for (int i = 1; i < r.n; i++) {
                float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
                if (l < 0.05f) continue;
                float u = Math.max(a, s) - s, v = Math.min(b, s + l) - s;
                s += l;
                if (v - u < 0.5f) continue;
                for (int k = -1; k <= 1; k += 2) {
                    float o = k * (r.hw + (bridge ? 0.25f : 0.5f)), px = r.x[i - 1] - dy / l * o, py = r.y[i - 1] + dx / l * o;
                    int x0 = Math.round((px + dx / l * u) / UNIT), y0 = Math.round((py + dy / l * u) / UNIT), x1 = Math.round((px + dx / l * v) / UNIT), y1 = Math.round((py + dy / l * v) / UNIT);
                    int h = bridge ? 48 : 36, cx = (x0 + x1) / 2, cy = (y0 + y1) / 2;
                    wall(x0, y0, x1, y1, h, cx, cy, V_RAILING);
                    wall(x1, y1, x0, y0, h, cx, cy, V_RAILING);
                }
            }
        }
        for (float[] g : gates) for (int s = -1; s <= 1; s += 2) {
            // à droite de chaque côté : poteau, croix de Saint-André et barrière levée, rouge et blanche
            float d = (s < 0 ? g[5] : g[6]) + s * 4.2f, o = g[4] + 0.7f;
            int x = Math.round((g[0] + g[2] * d - g[3] * s * o) / UNIT), y = Math.round((g[1] + g[3] * d + g[2] * s * o) / UNIT);
            box(x, y, 0, 60, 14, V_POLE);
            for (int i = 0; i < 5; i++) box(x, y, 60 + i * 45, 105 + i * 45, 7, i % 2 == 0 ? V_RED : V_LAMP);
        }
    }

    private static final int V_RAILING = V_POLE;

    /** Lampadaires le long des rues bâties et des autoroutes, et leur lumière au sol. */
    private void lamps(Tile t, Mesh glow) {
        boolean[] built = new boolean[14 * 14]; // y a-t-il un bâtiment par ici ? (carrés de 32 m)
        for (int i = 0; i + 3 < nSolid; i += 4) {
            if (solid[i + 3] < 5 || solid[i + 2] < 3) continue;
            int a = (int) (solid[i] / 32), b = (int) (solid[i + 1] / 32);
            for (int q = -1; q <= 1; q++) for (int p = -1; p <= 1; p++) if (a + p >= 0 && a + p < 14 && b + q >= 0 && b + q < 14) built[(b + q) * 14 + a + p] = true;
        }
        int n = 0;
        for (Road r : road) {
            if (r.c > 5 || pass(r) == 0 || (r.fl & F_ROUND) != 0) continue;
            float step = r.c == 0 ? 46 : 34, next = step * 0.5f, s = 0, len = 0;
            for (int i = 1; i < r.n; i++) len += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
            if (len < 24) continue;
            if (len < step * 1.5f) next = len / 2;
            int side = 1;
            for (int i = 1; i < r.n; i++) {
                float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
                if (l < 0.02f) continue;
                for (; next < s + l && next < len - 7; next += step) {
                    float u = (next - s) / l, x = r.x[i - 1] + u * dx, y = r.y[i - 1] + u * dy;
                    int a = (int) (x / 32), b = (int) (y / 32);
                    if (r.c > 0 && (a < 0 || b < 0 || a >= 14 || b >= 14 || !built[b * 14 + a])) continue;
                    if (++n > 150) return;
                    side = r.c == 0 || (r.fl & F_ONEWAY) != 0 ? 1 : -side;
                    float nx = dy / l * side, ny = -dx / l * side, o = r.hw + (r.c == 0 ? 1.2f : 0.8f), in = r.c == 0 ? 2.2f : 1.3f;
                    int px = Math.round((x + nx * o) / UNIT), py = Math.round((y + ny * o) / UNIT), h = r.c <= 1 ? 460 : 320;
                    box(px, py, 0, h, 4, V_POLE);
                    box(Math.round((x + nx * (o - in)) / UNIT), Math.round((y + ny * (o - in)) / UNIT), h - 10, h + 4, 16, V_LAMP);
                    box(Math.round((x + nx * (o - in / 2)) / UNIT), Math.round((y + ny * (o - in / 2)) / UNIT), h - 4, h + 2, 12, V_POLE);
                    // tache de lumière
                    int R = r.c <= 1 ? 650 : 480, gx = Math.round((x + nx * (o - in - 1)) / UNIT), gy = Math.round((y + ny * (o - in - 1)) / UNIT), g = glow.nv;
                    for (int q = 0; q < 4; q++) {
                        int e = q % 3 == 0 ? -1 : 1, f = q < 2 ? -1 : 1, at = glow.need();
                        glow.sh(at, gx + e * R);
                        glow.sh(at + 2, gy + f * R);
                        glow.sh(at + 4, e * 1000);
                        glow.sh(at + 6, f * 1000);
                    }
                    glow.tri(g, g + 1, g + 2);
                    glow.tri(g, g + 2, g + 3);
                }
                s += l;
            }
        }
    }

    private final int[] hx = new int[4], hy = new int[4];

    /**
     * Une maison (contour à 4 coins) : murs jusqu'à la gouttière et toit à deux pentes. Le faîte va d'un mur mitoyen à
     * l'autre (maisons en rangée), sinon dans la longueur. Faux si ce n'est pas une maison : toit plat.
     */
    private boolean house(int[] xs, int[] ys, int h, int cx, int cy, boolean ccw, int party) {
        if (h < 200 || h > 750) return false; // 4 à 15 m
        for (int q = 0; q < 4; q++) { int j = ccw ? q : 3 - q; hx[q] = xs[j]; hy[q] = ys[j]; }
        boolean[] w = new boolean[4];
        for (int q = 0; q < 4; q++) w[ccw ? q : (6 - q) % 4] = (party >> q & 1) != 0;
        double[] l = new double[4];
        for (int q = 0; q < 4; q++) {
            int a = (q + 3) % 4, b = (q + 1) % 4;
            l[q] = Math.hypot(hx[b] - hx[q], hy[b] - hy[q]) * UNIT;
            double la = Math.hypot(hx[a] - hx[q], hy[a] - hy[q]) * UNIT;
            if (l[q] < 3 || la < 3) return false;
            double c = ((double) (hx[b] - hx[q]) * (hx[a] - hx[q]) + (double) (hy[b] - hy[q]) * (hy[a] - hy[q])) * UNIT * UNIT / (l[q] * la);
            if (Math.abs(c) > 0.35) return false; // angles trop loin de 90°
        }
        double e0 = (l[0] + l[2]) / 2, e1 = (l[1] + l[3]) / 2;
        int p0 = (w[0] ? 1 : 0) + (w[2] ? 1 : 0), p1 = (w[1] ? 1 : 0) + (w[3] ? 1 : 0);
        int g = p0 > p1 && e0 < 13 ? 0 : p1 > p0 && e1 < 13 ? 1 : e0 <= e1 ? 0 : 1; // les pignons sont les côtés g et g + 2
        double span = g == 0 ? e0 : e1, run = g == 0 ? e1 : e0;
        if (span < 4 || span > 13 || run > 32) return false;
        double rise = Math.min(3.4, span * 0.38) / UNIT;
        int eave = (int) (h - rise * 0.55), top = (int) (h + rise * 0.45);
        for (int q = 0; q < 4; q++) wall(hx[q], hy[q], hx[(q + 1) % 4], hy[(q + 1) % 4], eave, cx, cy, V_BUILDING);
        int a = g, b = g + 1, c = (g + 2) % 4, d = (g + 3) % 4;
        int mx = (hx[a] + hx[b]) / 2, my = (hy[a] + hy[b]) / 2, nx = (hx[c] + hx[d]) / 2, ny = (hy[c] + hy[d]) / 2;
        room(14);
        gable(hx[a], hy[a], hx[b], hy[b], mx, my, eave, top, cx, cy);
        gable(hx[c], hy[c], hx[d], hy[d], nx, ny, eave, top, cx, cy);
        slope(hx[b], hy[b], hx[c], hy[c], nx, ny, mx, my, eave, top, cx, cy);
        slope(hx[d], hy[d], hx[a], hy[a], mx, my, nx, ny, eave, top, cx, cy);
        return true;
    }

    private void gable(int ax, int ay, int bx, int by, int mx, int my, int eave, int top, int cx, int cy) {
        double dx = bx - ax, dy = by - ay, l = Math.max(1, Math.hypot(dx, dy));
        int nx = (int) Math.round(dy / l * 127), ny = (int) Math.round(-dx / l * 127), o = cur.nv;
        vert(ax, ay, eave, nx, ny, 0, V_BUILDING, cx, cy);
        vert(bx, by, eave, nx, ny, 0, V_BUILDING, cx, cy);
        vert(mx, my, top, nx, ny, 0, V_BUILDING, cx, cy);
        cur.tri(o, o + 1, o + 2);
    }

    /** Une pente, de la gouttière (a → b) au faîte (c → d). */
    private void slope(int ax, int ay, int bx, int by, int ex, int ey, int fx, int fy, int eave, int top, int cx, int cy) {
        double dx = bx - ax, dy = by - ay, l = Math.max(1, Math.hypot(dx, dy)), ux = dy / l, uy = -dx / l;
        double run = Math.max(1, -((fx - ax) * ux + (fy - ay) * uy)), up = top - eave, n = Math.hypot(run, up);
        int nx = (int) Math.round(ux * up / n * 127), ny = (int) Math.round(uy * up / n * 127), nz = (int) Math.round(run / n * 127), o = cur.nv;
        vert(ax, ay, eave, nx, ny, nz, V_ROOF, cx, cy);
        vert(bx, by, eave, nx, ny, nz, V_ROOF, cx, cy);
        vert(ex, ey, top, nx, ny, nz, V_ROOF, cx, cy);
        vert(fx, fy, top, nx, ny, nz, V_ROOF, cx, cy);
        cur.tri(o, o + 1, o + 2);
        cur.tri(o, o + 2, o + 3);
    }

    /** Un feu est noté au milieu de la rue sur la carte : on le pose au bord, à droite. */
    private void aside(int[] px, int[] py, int i) {
        float x = px[i] * UNIT, y = py[i] * UNIT;
        Foot f = foot(x, y, 1.5f, Double.NaN);
        if (f == null) return;
        float o = f.r.hw + 0.9f;
        px[i] = Math.round((f.x + f.dy * o) / UNIT);
        py[i] = Math.round((f.y - f.dx * o) / UNIT);
    }

    /** Point d'une route le plus proche d'un endroit, et direction de la route. */
    private static final class Foot { Road r; float x, y, dx, dy; double d; }

    /** @param head sens de marche voulu (°) : la direction rendue va dans ce sens ; NaN : sens de la route */
    private Foot foot(float x, float y, float max, double head) {
        Foot res = null;
        double best = max, hx = Double.isNaN(head) ? 0 : Math.sin(Math.toRadians(head)), hy = Double.isNaN(head) ? 0 : Math.cos(Math.toRadians(head));
        if (road == null) return null;
        for (Road r : road) {
            if (r.c > 5) continue;
            for (int i = 1; i < r.n; i++) {
                float ax = r.x[i - 1] - x, ay = r.y[i - 1] - y, sx = r.x[i] - r.x[i - 1], sy = r.y[i] - r.y[i - 1], l2 = sx * sx + sy * sy;
                if (l2 < 0.04f) continue;
                double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), d = Math.hypot(ax + t * sx, ay + t * sy);
                if (d >= best) continue;
                double l = Math.sqrt(l2), dx = sx / l, dy = sy / l, c = dx * hx + dy * hy;
                if (!Double.isNaN(head) && Math.abs(c) < 0.8) continue;
                best = d;
                if (res == null) res = new Foot();
                res.r = r;
                res.d = d;
                res.x = (float) (r.x[i - 1] + t * sx);
                res.y = (float) (r.y[i - 1] + t * sy);
                res.dx = (float) (c < 0 ? -dx : dx);
                res.dy = (float) (c < 0 ? -dy : dy);
            }
        }
        return res;
    }

    private int[] ring = new int[128];

    /** Toit : découpe d'un contour simple en triangles (« oreilles »). */
    private void ear(int[] x, int[] y, int n, int base, boolean ccw) {
        if (ring.length < n) ring = new int[n];
        for (int i = 0; i < n; i++) ring[i] = ccw ? i : n - 1 - i;
        int m = n, i = 0, tries = 0;
        while (m > 3 && tries < m) {
            int a = ring[(i + m - 1) % m], b = ring[i % m], c = ring[(i + 1) % m];
            long cr = (long) (x[b] - x[a]) * (y[c] - y[a]) - (long) (x[c] - x[a]) * (y[b] - y[a]);
            boolean ok = cr > 0;
            for (int k = 0; ok && k < m; k++) {
                int q = ring[k];
                if (q == a || q == b || q == c) continue;
                if (side(x, y, a, b, q) >= 0 && side(x, y, b, c, q) >= 0 && side(x, y, c, a, q) >= 0
                        && !(x[q] == x[a] && y[q] == y[a]) && !(x[q] == x[c] && y[q] == y[c])) ok = false;
            }
            if (ok || cr == 0) {
                if (cr > 0) cur.tri(base + a, base + b, base + c);
                System.arraycopy(ring, i % m + 1, ring, i % m, m - i % m - 1);
                m--;
                i = i % (m + 1);
                if (i >= m) i = 0;
                tries = 0;
            } else {
                i = (i + 1) % m;
                tries++;
            }
        }
        // contour qui se croise (rare) : on termine en éventail
        for (int k = 1; k + 1 < m; k++) cur.tri(base + ring[0], base + ring[k], base + ring[k + 1]);
    }

    private static long side(int[] x, int[] y, int a, int b, int q) {
        return (long) (x[b] - x[a]) * (y[q] - y[a]) - (long) (x[q] - x[a]) * (y[b] - y[a]);
    }

    // ---------- Routes, voies, cours d'eau ----------

    private static final class Road {
        Lanes.Way way;       // bandes connues (ou null)
        int next0 = -1, next1 = -1;  // la route qui continue après chaque bout (2 × numéro + bout), ou -1
        float h0, h1;                // demi-largeur à chaque bout : moyenne avec la suite, pour élargir en douceur
        float cut0 = -1, cut1 = -1; // marquage arrêté à cette distance des bouts (0 : simple rue de côté), -1 = habituelle
        boolean forward;     // points dans le même sens que dans le fichier des bandes
        int c, fl, lay, lanes, name; float hw, phase; float[] x, y; int n; }

    private void lines(Tile t) {
        int nn = count();
        String[] names = new String[nn + 1];
        for (int i = 1; i <= nn; i++) {
            int l = count();
            names[i] = new String(raw, p, l, java.nio.charset.Charset.forName("UTF-8"));
            p += l;
        }
        int n = count();
        Road[] rs = new Road[n];
        for (int i = 0; i < n; i++) {
            Road r = rs[i] = new Road();
            r.c = u8();
            r.fl = u8();
            r.lay = zz();
            r.hw = u8() / 10f;
            r.lanes = u8();
            r.phase = u8() / 20f;
            r.name = var();
            r.n = count();
            if (r.n < 2) throw new IllegalStateException("case abîmée");
            r.x = new float[r.n];
            r.y = new float[r.n];
            int x = 0, y = 0;
            for (int k = 0; k < r.n; k++) { x += zz(); y += zz(); r.x[k] = x / 10f; r.y[k] = y / 10f; }
            if (r.c != C_PATH && r.c != C_STREAM && r.n > 2) { float[][] q = smooth(r.x, r.y, r.n); r.x = q[0]; r.y = q[1]; r.n = r.x.length; }
            if (r.name > 0 && r.name <= nn && r.c <= 5) label(t, r, names[r.name]);
        }
        java.util.HashMap<Long, java.util.ArrayList<Integer>> nodes = crossings(rs);
        road = rs;
        islands(rs);
        rails(rs);
        feet = feet(t);
        streets(t, rs);
        for (Road r : rs) if (r.c <= 5 && lanes != null && (r.fl & F_ROUND) == 0) lanesOf(t, r);
        for (Road r : rs) {
            r.h0 = r.next0 < 0 ? r.hw : (r.hw + rs[r.next0 >> 1].hw) / 2;
            r.h1 = r.next1 < 0 ? r.hw : (r.hw + rs[r.next1 >> 1].hw) / 2;
        }
        Mesh m = new Mesh(16), k = new Mesh(16);
        for (int pass = 0; pass < 4; pass++) {
            // au sol : petites voies d'accès, coins arrondis, rues, puis grandes routes
            for (int turn = 0; turn < (pass == 1 ? 3 : 1); turn++) {
            if (pass == 1 && turn == 1) { t.walkFrom = m.ni; corners(m, rs, nodes); if (roofs) roadBays(m); }
            if (pass == 1 && turn == 2) t.walkTo = m.ni;
            for (Road r : rs) if (pass(r) == pass && m.nv < 52000) {
                boolean road = r.c <= 6;
                if (pass == 1 && turn != (r.c >= 6 ? 0 : r.c >= 2 ? 1 : 2)) continue;
                if (r.c == C_RAIL || r.c == C_TRAM) { // deux rails fins (et le ballast pour le train)
                    if (r.c == C_RAIL) ribbon(m, r.x, r.y, r.n, r.hw, L_MOTORWAY, false, false, 0);
                    if (r.c == C_RAIL && roofs && m.nv < 30000) sleepers(m, r);
                    for (int k2 = -1; k2 <= 1; k2 += 2) {
                        float[][] q = offset(r.x, r.y, r.n, 0.72f * k2);
                        ribbon(m, q[0], q[1], r.n, 0.075f, L_RAIL, false, false, 0);
                    }
                    continue;
                }
                int col = r.c == C_STREAM ? L_WATER : r.c == C_PATH ? L_PATH : !road ? L_RAIL
                        : (r.fl & F_TUNNEL) != 0 ? L_TUNNEL : r.c == 0 ? L_MOTORWAY : L_ROAD;
                if (r.h0 != r.hw || r.h1 != r.hw) taper(m, r, col);
                else ribbon(m, r.x, r.y, r.n, r.hw, col, road && (r.fl & F_BRIDGE) == 0 || (r.fl & F_J0) != 0,
                        road && (r.fl & F_BRIDGE) == 0 || (r.fl & F_J1) != 0, 0);
            }
            }
            t.lineEnd[pass] = m.ni;
        }
        for (int pass = 1; pass < 4; pass += 2) {
            for (Road r : rs) if (r.c <= 4 && pass(r) == pass && k.nv < 52000) marks(k, r);
            for (Object[] f : feet) if (pass(((Foot) f[0]).r) == pass && k.nv < 57000) painted(k, (Foot) f[0], (Marks.Mark) f[1]);
            if (pass == 1) for (float[] g : gates) for (int s = -1; s <= 1; s += 2) { // ligne d'arrêt avant les voies
                float d = (s < 0 ? g[5] : g[6]) + s * 5.2f;
                bar(k, g[0] + g[2] * d, g[1] + g[3] * d, -g[2] * s, -g[3] * s, g[4] / 2, 0, g[4] / 2 - 0.3f, 0.22f, L_MARK);
            }
            if (pass == 1 && roofs) bayLines(k);
            t.markEnd[pass / 2] = k.ni;
        }
        t.lineV = m.vb();
        t.lineI = m.ib();
        t.markV = k.vb();
        t.markI = k.ib();
    }

    /**
     * Arrondit les angles : la carte est faite de segments droits, la vraie route tourne en courbe. Chaque sommet
     * est remplacé par un petit arc, d'au plus 7 m de part et d'autre (l'écart avec la carte reste infime).
     */
    static float[][] smooth(float[] x, float[] y, int n) {
        float[] ox = new float[n * 4 + 8], oy = new float[n * 4 + 8];
        int m = 0;
        ox[m] = x[0];
        oy[m++] = y[0];
        for (int i = 1; i + 1 < n; i++) {
            double ax = x[i - 1] - x[i], ay = y[i - 1] - y[i], bx = x[i + 1] - x[i], by = y[i + 1] - y[i];
            double la = Math.hypot(ax, ay), lb = Math.hypot(bx, by);
            double cs = la < 0.05 || lb < 0.05 ? -1 : (ax * bx + ay * by) / (la * lb);
            if (cs < -0.998 || cs > 0.6) { ox[m] = x[i]; oy[m++] = y[i]; continue; } // tout droit, ou épingle
            double c = Math.min(7, Math.min(la, lb) * 0.45);
            double px = x[i] + ax / la * c, py = y[i] + ay / la * c, qx = x[i] + bx / lb * c, qy = y[i] + by / lb * c;
            int k = cs < -0.93 ? 1 : 2;
            ox[m] = (float) px;
            oy[m++] = (float) py;
            for (int j = 1; j <= k; j++) {
                double u = j / (k + 1.0), v = 1 - u;
                ox[m] = (float) (v * v * px + 2 * u * v * x[i] + u * u * qx);
                oy[m++] = (float) (v * v * py + 2 * u * v * y[i] + u * u * qy);
                if (m > ox.length - 6) { ox = Arrays.copyOf(ox, m * 2 + 8); oy = Arrays.copyOf(oy, m * 2 + 8); }
            }
            ox[m] = (float) qx;
            oy[m++] = (float) qy;
        }
        ox[m] = x[n - 1];
        oy[m++] = y[n - 1];
        return new float[][]{Arrays.copyOf(ox, m), Arrays.copyOf(oy, m)};
    }

    /** Ligne parallèle, à d mètres sur le côté. */
    private static float[][] offset(float[] x, float[] y, int n, float d) {
        float[] ox = new float[n], oy = new float[n];
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - 1), b = Math.min(n - 1, i + 1);
            double dx = x[b] - x[a], dy = y[b] - y[a], l = Math.max(0.01, Math.hypot(dx, dy));
            ox[i] = (float) (x[i] - dy / l * d);
            oy[i] = (float) (y[i] + dx / l * d);
        }
        return new float[][]{ox, oy};
    }

    /** À Bruxelles, les noms sont doubles (« Rue d'Arenberg - Arenbergstraat ») : on garde le premier. */
    static String shortName(String name, int ix, int iy) {
        double lat = iy * DLAT, lon = ix * DLON;
        int k = lat > 50.76 && lat < 50.92 && lon > 4.24 && lon < 4.49 ? name.indexOf(" - ") : -1;
        return k > 3 ? name.substring(0, k) : name;
    }

    private static int pass(Road r) {
        if (r.c == C_STREAM || r.c == C_PATH || (r.fl & F_TUNNEL) != 0) return (r.fl & F_BRIDGE) != 0 && r.c == C_PATH ? 3 : 0;
        if ((r.fl & F_BRIDGE) != 0 && r.lay >= 0) return 3;
        return r.c == C_RAIL || r.c == C_TRAM ? 2 : 1;
    }

    private static void label(Tile t, Road r, String name) {
        float l = 0;
        for (int i = 1; i < r.n; i++) l += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
        if (l < 25) return;
        float s = l / 2;
        for (int i = 1; i < r.n; i++) {
            float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], d = (float) Math.hypot(dx, dy);
            if (s <= d && d > 0) {
                Label b = new Label();
                b.name = shortName(name, t.ix, t.iy);
                b.x = r.x[i - 1] + dx * s / d;
                b.y = r.y[i - 1] + dy * s / d;
                b.dx = dx / d;
                b.dy = dy / d;
                b.len = l;
                b.cls = r.c;
                t.labels.add(b);
                return;
            }
            s -= d;
        }
    }

    /** Sommet d'une ligne : x, y, écart x, y (1/8192), demi-largeur (cm), distance (dm), côté, couleur, 2 libres. */
    private static void lv(Mesh m, float x, float y, double nx, double ny, float hw, int side, int col, float along, float unit) {
        int o = m.need();
        m.sh(o, Math.round(x / unit));
        m.sh(o + 2, Math.round(y / unit));
        m.sh(o + 4, (int) Math.round(nx * 8192));
        m.sh(o + 6, (int) Math.round(ny * 8192));
        m.sh(o + 8, Math.round(hw * 100));
        m.sh(o + 10, Math.round(along * 10));
        m.v[o + 12] = (byte) side;
        m.v[o + 13] = (byte) col;
        m.v[o + 14] = 0;
        m.v[o + 15] = 0;
    }

    static void ribbon(Mesh m, float[] x, float[] y, int n, float hw, int col, boolean cap0, boolean cap1, float along) {
        ribbon(m, x, y, n, hw, col, cap0, cap1, along, UNIT);
    }

    /** Bande le long d'une ligne, avec des angles nets s'ils sont doux, arrondis s'ils sont serrés. */
    static void ribbon(Mesh m, float[] x, float[] y, int n, float hw, int col, boolean cap0, boolean cap1, float along, float unit) {
        ribbon(m, x, y, n, hw, null, col, cap0, cap1, along, unit);
    }

    /** ws : demi-largeur à chaque point (null : hw partout). */
    static void ribbon(Mesh m, float[] x, float[] y, int n, float hw, float[] ws, int col, boolean cap0, boolean cap1, float along, float unit) {
        int pl = -1, pr = -1;
        double pdx = 0, pdy = 0;
        float s = along;
        for (int i = 0; i + 1 < n; i++) {
            double dx = x[i + 1] - x[i], dy = y[i + 1] - y[i], l = Math.hypot(dx, dy);
            if (l < 0.02) continue;
            dx /= l;
            dy /= l;
            if (ws != null) hw = ws[i];
            if (pl < 0) {
                if (cap0) disc(m, x[i], y[i], hw, col, s, unit);
                pl = m.nv;
                pr = pl + 1;
                lv(m, x[i], y[i], -dy, dx, hw, 1, col, s, unit);
                lv(m, x[i], y[i], dy, -dx, hw, -1, col, s, unit);
            } else if (pdx * dx + pdy * dy > 0.8) {
                // angle doux : les deux morceaux partagent leur bord
                double mx = -(pdy + dy), my = pdx + dx, k = 2 / (mx * mx + my * my);
                mx *= k;
                my *= k;
                int a = m.nv;
                lv(m, x[i], y[i], mx, my, hw, 1, col, s, unit);
                lv(m, x[i], y[i], -mx, -my, hw, -1, col, s, unit);
                quad(m, pl, pr, a, a + 1);
                pl = a;
                pr = a + 1;
            } else {
                int a = m.nv;
                lv(m, x[i], y[i], -pdy, pdx, hw, 1, col, s, unit);
                lv(m, x[i], y[i], pdy, -pdx, hw, -1, col, s, unit);
                quad(m, pl, pr, a, a + 1);
                disc(m, x[i], y[i], hw, col, s, unit);
                pl = m.nv;
                pr = pl + 1;
                lv(m, x[i], y[i], -dy, dx, hw, 1, col, s, unit);
                lv(m, x[i], y[i], dy, -dx, hw, -1, col, s, unit);
            }
            pdx = dx;
            pdy = dy;
            s += (float) l;
        }
        if (pl < 0) return;
        if (ws != null) hw = ws[n - 1];
        int a = m.nv;
        lv(m, x[n - 1], y[n - 1], -pdy, pdx, hw, 1, col, s, unit);
        lv(m, x[n - 1], y[n - 1], pdy, -pdx, hw, -1, col, s, unit);
        quad(m, pl, pr, a, a + 1);
        if (cap1) disc(m, x[n - 1], y[n - 1], hw, col, s, unit);
    }

    private static void quad(Mesh m, int l0, int r0, int l1, int r1) {
        m.tri(l0, r0, r1);
        m.tri(l0, r1, l1);
    }

    static void disc(Mesh m, float x, float y, float hw, int col, float s, float unit) {
        int k = hw > 1.2f ? 12 : 6, b = m.nv;
        lv(m, x, y, 0, 0, hw, 0, col, s, unit);
        for (int i = 0; i < k; i++) {
            double a = i * 2 * Math.PI / k;
            lv(m, x, y, Math.cos(a), Math.sin(a), hw, 1, col, s, unit);
        }
        for (int i = 0; i < k; i++) m.tri(b, b + 1 + i, b + 1 + (i + 1) % k);
    }

    // ---------- Marquages au sol ----------
    private static final float DASH = 3f, PERIOD = 12f;

    /** Où s'arrête le marquage ? Seulement aux vrais carrefours : devant une petite rue de côté, il continue. */
    private static java.util.HashMap<Long, java.util.ArrayList<Integer>> crossings(Road[] rs) {
        java.util.HashMap<Long, java.util.ArrayList<Integer>> ends = new java.util.HashMap<>();
        for (int i = 0; i < rs.length; i++) {
            Road r = rs[i];
            if (r.c > 6) continue;
            end(ends, r.x[0], r.y[0], 2 * i);
            end(ends, r.x[r.n - 1], r.y[r.n - 1], 2 * i + 1);
        }
        for (java.util.ArrayList<Integer> l : ends.values()) {
            for (int a : l) {
                Road r = rs[a >> 1];
                float hw = 0;
                int same = -1;
                double best = -0.8; // la suite de la route : en face, à 35° près
                for (int b : l) if (b != a && rs[b >> 1].c <= r.c + 1) { double c = turn(r, a & 1, rs[b >> 1], b & 1); if (c < best) { best = c; same = b; } }
                if (same < 0) continue;
                if (Math.abs(rs[same >> 1].hw - r.hw) < 4 && (r.fl & F_ROUND) == 0 && (rs[same >> 1].fl & F_ROUND) == 0) { if ((a & 1) == 0) r.next0 = same; else r.next1 = same; }
                if (r.c > 4) continue;
                for (int b : l) {
                    Road q = rs[b >> 1];
                    if (b != a && b != same && q.c <= Math.max(4, Math.min(5, r.c + 1))) hw = Math.max(hw, q.hw + 3);
                }
                if ((a & 1) == 0) r.cut0 = hw; else r.cut1 = hw;
            }
        }
        return ends;
    }

    /** Coins de rue arrondis : entre deux rues voisines d'un carrefour, un petit quart de cercle de chaussée. */
    private static void corners(Mesh m, Road[] rs, java.util.HashMap<Long, java.util.ArrayList<Integer>> nodes) {
        double[][] u = new double[12][];
        for (java.util.ArrayList<Integer> l : nodes.values()) {
            int n = 0;
            for (int e : l) {
                Road r = rs[e >> 1];
                if (r.c < 2 || pass(r) != 1 || n == 12 || (r.way != null && Math.abs(r.way.off) > 0.4)) continue;
                double[] d = away(r, e & 1);
                int at = (e & 1) == 0 ? 0 : r.n - 1;
                float len = 0;
                for (int i = 1; i < r.n && len < 12; i++) len += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
                u[n++] = new double[]{Math.atan2(d[1], d[0]), d[0], d[1], (e & 1) == 0 ? r.h0 : r.h1, r.c, r.x[at], r.y[at], len};
            }
            if (n < 2 || m.nv > 50000) continue;
            for (int i = 1; i < n; i++) { // tri par angle
                double[] q = u[i];
                int j = i - 1;
                while (j >= 0 && u[j][0] > q[0]) { u[j + 1] = u[j]; j--; }
                u[j + 1] = q;
            }
            for (int i = 0; i < n; i++) {
                double[] a = u[i], b = u[(i + 1) % n];
                double th = b[0] - a[0];
                if (th <= 0) th += 2 * Math.PI;
                if (th < 0.6 || th > 2.55) continue;
                // bord gauche de a et bord droit de b : leur croisement
                double cr = a[1] * b[2] - a[2] * b[1];
                if (Math.abs(cr) < 0.1) continue;
                double wx = b[3] * b[2] + a[3] * a[2], wy = -b[3] * b[1] - a[3] * a[1], s = (wx * b[2] - wy * b[1]) / cr;
                double px = a[5] - a[3] * a[2] + s * a[1], py = a[6] + a[3] * a[1] + s * a[2];
                double r = a[4] == 6 || b[4] == 6 ? 2.6 : a[4] <= 3 && b[4] <= 4 || b[4] <= 3 && a[4] <= 4 ? 6 : 4.2, t = r / Math.tan(th / 2), max = Math.min(9, Math.min(a[7], b[7]) - 1 - Math.max(0, s));
                if (max < 1) continue;
                if (t > max) { r *= max / t; t = max; }
                double bx = a[1] + b[1], by = a[2] + b[2], bl = Math.max(1e-6, Math.hypot(bx, by)), cx = px + bx / bl * r / Math.sin(th / 2), cy = py + by / bl * r / Math.sin(th / 2);
                double a0 = Math.atan2(py + t * a[2] - cy, px + t * a[1] - cx), da = Glide.wrap(Math.toDegrees(Math.atan2(py + t * b[2] - cy, px + t * b[1] - cx) - a0)) * Math.PI / 180;
                int o = m.nv, k = 6;
                lv(m, (float) (px - bx / bl * 0.6), (float) (py - by / bl * 0.6), 0, 0, 0.3f, 0, L_ROAD, 0, UNIT);
                for (int q = 0; q <= k; q++) {
                    double g = a0 + da * q / k, nx = -Math.cos(g), ny = -Math.sin(g); // vers le centre de l'arc : l'extérieur de la chaussée
                    lv(m, (float) (cx - nx * (r + 0.3)), (float) (cy - ny * (r + 0.3)), nx, ny, 0.3f, 1, L_ROAD, 0, UNIT);
                }
                for (int q = 0; q < k; q++) m.tri(o, o + 1 + q, o + 2 + q);
            }
        }
    }

    private final ArrayList<float[]> greens = new ArrayList<>(); // îlots : centre, rayon

    /** Ronds-points : le cercle est retrouvé d'après la chaussée, et son centre devient un îlot vert. */
    private void islands(Road[] rs) {
        greens.clear();
        int n = rs.length;
        int[] up = new int[n];
        for (int i = 0; i < n; i++) up[i] = i;
        for (int i = 0; i < n; i++) if (ring(rs[i])) for (int j = 0; j < i; j++) if (ring(rs[j]) && touch(rs[i], rs[j])) {
            int a = i, b = j;
            while (up[a] != a) a = up[a];
            while (up[b] != b) b = up[b];
            up[a] = b;
        }
        for (int g = 0; g < n; g++) {
            if (up[g] != g || !ring(rs[g])) continue;
            // cercle au plus près de tous les points
            double sx = 0, sy = 0, k = 0, hw = 0;
            for (int i = 0; i < n; i++) if (ring(rs[i]) && root(up, i) == g) { hw = Math.max(hw, rs[i].hw); for (int q = 0; q < rs[i].n; q++) { sx += rs[i].x[q]; sy += rs[i].y[q]; k++; } }
            if (k < 5) continue;
            double mx = sx / k, my = sy / k, suu = 0, suv = 0, svv = 0, suz = 0, svz = 0, sz = 0;
            for (int i = 0; i < n; i++) if (ring(rs[i]) && root(up, i) == g) for (int q = 0; q < rs[i].n; q++) {
                double x = rs[i].x[q] - mx, y = rs[i].y[q] - my, z = x * x + y * y;
                suu += x * x; suv += x * y; svv += y * y; suz += x * z; svz += y * z; sz += z;
            }
            double det = suu * svv - suv * suv;
            if (det < 1) continue;
            double cx = (suz * svv - svz * suv) / det / 2, cy = (svz * suu - suz * suv) / det / 2, R = Math.sqrt(cx * cx + cy * cy + sz / k);
            cx += mx;
            cy += my;
            if (!(R > 4 && R < 70)) continue;
            boolean[] seen = new boolean[12];
            double err = 0;
            for (int i = 0; i < n; i++) if (ring(rs[i]) && root(up, i) == g) for (int q = 0; q < rs[i].n; q++) {
                double x = rs[i].x[q] - cx, y = rs[i].y[q] - cy;
                err = Math.max(err, Math.abs(Math.hypot(x, y) - R));
                seen[(int) Math.floor((Math.atan2(y, x) / Math.PI + 1) * 6) % 12] = true;
            }
            int arc = 0;
            for (boolean b : seen) if (b) arc++;
            double in = R - hw;
            if (arc < 4 || err > 1 + R * 0.08 || in < 1.5 || grass.nv > 59000) continue;
            int o = grass.nv, c = in > 12 ? 40 : 24;
            for (int q = -1; q < c; q++) {
                double a = q * 2 * Math.PI / c, r = q < 0 ? 0 : in;
                int at = grass.need();
                grass.sh(at, (int) Math.round((cx + Math.cos(a) * r) / UNIT));
                grass.sh(at + 2, (int) Math.round((cy + Math.sin(a) * r) / UNIT));
                grass.sh(at + 4, 2);
                grass.sh(at + 6, 0);
            }
            for (int q = 0; q < c; q++) grass.tri(o, o + 1 + q, o + 1 + (q + 1) % c);
            greens.add(new float[]{(float) cx, (float) cy, (float) in});
        }
    }

    private static int root(int[] up, int i) { while (up[i] != i) i = up[i]; return i; }

    private static boolean ring(Road r) { return (r.fl & F_ROUND) != 0 && r.c <= 6 && (r.fl & F_TUNNEL) == 0; }

    private static boolean touch(Road a, Road b) {
        for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) {
            int p = i == 0 ? 0 : a.n - 1, q = j == 0 ? 0 : b.n - 1;
            if (Math.abs(a.x[p] - b.x[q]) < 0.15f && Math.abs(a.y[p] - b.y[q]) < 0.15f) return true;
        }
        return false;
    }

    private final ArrayList<float[]> gates = new ArrayList<>(); // passages à niveau : x, y, direction de la route, demi-largeur

    /** Passages à niveau : là où une voie ferrée croise une route au même niveau. */
    private void rails(Road[] rs) {
        gates.clear();
        if (!roofs) return;
        for (Road t : rs) {
            if (t.c != C_RAIL || pass(t) != 2) continue;
            for (Road r : rs) {
                if (r.c > 5 || r.c < 2 || pass(r) != 1) continue;
                for (int i = 1; i < t.n; i++) for (int j = 1; j < r.n; j++) {
                    double ax = t.x[i - 1], ay = t.y[i - 1], bx = t.x[i] - ax, by = t.y[i] - ay, dx = r.x[j] - r.x[j - 1], dy = r.y[j] - r.y[j - 1], cr = bx * dy - by * dx, l = Math.hypot(dx, dy);
                    if (Math.abs(cr) < 0.3 * l * Math.hypot(bx, by) || l < 0.05) continue;
                    double ex = r.x[j - 1] - ax, ey = r.y[j - 1] - ay, u = (ex * dy - ey * dx) / cr, v = (ex * by - ey * bx) / cr;
                    if (u < 0 || u > 1 || v < 0 || v > 1) continue;
                    float x = (float) (ax + u * bx), y = (float) (ay + u * by);
                    boolean known = false;
                    for (float[] g : gates) if (Math.hypot(g[0] - x, g[1] - y) < 14) { // deuxième voie : un seul passage, plus long
                        known = true;
                        float s = (x - g[0]) * g[2] + (y - g[1]) * g[3];
                        g[5] = Math.min(g[5], s);
                        g[6] = Math.max(g[6], s);
                    }
                    if (!known && gates.size() < 12) gates.add(new float[]{x, y, (float) (dx / l), (float) (dy / l), r.hw, 0, 0});
                }
            }
        }
    }

    // ---------- Parkings, places de stationnement, panneaux et monuments ----------
    private java.util.List<Object[]> feet = new ArrayList<>();
    private java.util.List<Places.Item> near = new ArrayList<>();
    private final ArrayList<float[][]> lots = new ArrayList<>();       // contours des parkings (m dans la case)
    private final ArrayList<float[]> bays = new ArrayList<>();         // places : x, y, direction, demi-largeur, demi-longueur, dans un parking ?
    private final ArrayList<Object[]> kerbs = new ArrayList<>();       // rue, côtés, sens

    private void nearby(Tile t) {
        lots.clear();
        bays.clear();
        Places ps = places;
        near = ps == null ? new ArrayList<Places.Item>() : ps.in(t.iy * DLAT, t.ix * DLON, (t.iy + 1) * DLAT, (t.ix + 1) * DLON);
        double k = kx(t.iy), la0 = t.iy * DLAT, lo0 = t.ix * DLON;
        Mesh keep = cur;
        cur = grass;
        for (Places.Item i : near) {
            float x = (float) ((i.lon - lo0) * k), y = (float) ((i.lat - la0) * KY);
            if (i.type == Places.POI) {
                if (t.spots.size() > 60) continue;
                Spot s = new Spot();
                s.kind = i.kind;
                s.flags = i.flags;
                s.count = i.count;
                s.name = i.name;
                s.x = x;
                s.y = y;
                t.spots.add(s);
            } else if (i.type == Places.LOT && i.la.length >= 3 && i.la.length < 400 && grass.nv + i.la.length < 60000) {
                int n = i.la.length, base = grass.nv;
                float[] fx = new float[n], fy = new float[n];
                int[] xs = new int[n], ys = new int[n];
                double ar = 0;
                for (int q = 0; q < n; q++) {
                    fx[q] = (float) ((i.lo[q] - lo0) * k);
                    fy[q] = (float) ((i.la[q] - la0) * KY);
                    xs[q] = Math.round(Math.max(-640, Math.min(640, fx[q])) / UNIT);
                    ys[q] = Math.round(Math.max(-640, Math.min(640, fy[q])) / UNIT);
                }
                for (int q = 0, j = n - 1; q < n; j = q++) ar += (double) xs[j] * ys[q] - (double) xs[q] * ys[j];
                for (int q = 0; q < n; q++) {
                    int o = grass.need();
                    grass.sh(o, xs[q]);
                    grass.sh(o + 2, ys[q]);
                    grass.sh(o + 4, G_PARKING);
                    grass.sh(o + 6, 0);
                }
                ear(xs, ys, n, base, ar >= 0);
                lots.add(new float[][]{fx, fy});
            }
        }
        cur = keep;
        for (Places.Item i : near) if ((i.type == Places.BAY || i.type == Places.STRIP) && bays.size() < 4000) {
            float x = (float) ((i.lon - lo0) * k), y = (float) ((i.lat - la0) * KY);
            if (i.w < 1 || i.l < 1) continue;
            boolean in = false;
            for (int q = 0; q < lots.size() && !in; q++) in = inside(lots.get(q), x, y);
            bays.add(new float[]{x, y, (float) Math.toRadians(i.head), i.w / 2, i.l / 2, in ? 1 : 0, i.type == Places.STRIP ? 1 : 0});
        }
    }

    static final int G_PARKING = 6;

    private static boolean inside(float[][] p, float x, float y) {
        boolean in = false;
        for (int i = 0, j = p[0].length - 1; i < p[0].length; j = i++)
            if (p[1][i] > y != p[1][j] > y && x < (p[0][j] - p[0][i]) * (y - p[1][i]) / (p[1][j] - p[1][i]) + p[0][i]) in = !in;
        return in;
    }

    /** Rues bordées de stationnement : retrouvées dans la case, avec le bon côté. */
    private void streets(Tile t, Road[] rs) {
        kerbs.clear();
        if (!roofs) return;
        double k = kx(t.iy);
        java.util.HashSet<Road> known = new java.util.HashSet<>();
        for (Places.Item i : near) {
            if (i.type != Places.STREET || i.la.length < 2) continue;
            for (Road r : rs) {
                if (r.c < 2 || r.c > 5 || (r.fl & (F_BRIDGE | F_TUNNEL | F_ROUND)) != 0 || known.contains(r)) continue;
                int b = 1;
                double best = 0;
                for (int q = 1; q < r.n; q++) {
                    double l = Math.hypot(r.x[q] - r.x[q - 1], r.y[q] - r.y[q - 1]);
                    if (l > best) { best = l; b = q; }
                }
                if (best < 4) continue;
                double x = (r.x[b] + r.x[b - 1]) / 2, y = (r.y[b] + r.y[b - 1]) / 2, dx = (r.x[b] - r.x[b - 1]) / best, dy = (r.y[b] - r.y[b - 1]) / best;
                for (int q = 1; q < i.la.length; q++) {
                    double ax = (i.lo[q - 1] - t.ix * DLON) * k - x, ay = (i.la[q - 1] - t.iy * DLAT) * KY - y, sx = (i.lo[q] - i.lo[q - 1]) * k, sy = (i.la[q] - i.la[q - 1]) * KY, l = Math.hypot(sx, sy);
                    if (l < 0.5) continue;
                    double u = -(ax * sx + ay * sy) / (l * l), c = (dx * sx + dy * sy) / l;
                    if (u < 0 || u > 1 || Math.abs(c) < 0.985 || Math.abs(ax * sy - ay * sx) / l > 1) continue;
                    int s = c > 0 ? i.sides : (i.sides & 1) << 1 | i.sides >> 1;
                    known.add(r);
                    kerbs.add(new Object[]{r, s, i.slant});
                    break;
                }
            }
        }
    }

    private static final float[] KERB_W = {2.0f, 4.3f, 4.8f}, KERB_STEP = {5.6f, 3.1f, 2.5f};

    /** Le tronçon d'une route entre deux distances. */
    private static float[][] slice(Road r, float a, float b) {
        float[] x = new float[r.n + 2], y = new float[r.n + 2];
        int n = 0;
        float s = 0;
        for (int i = 1; i < r.n; i++) {
            float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
            if (l < 0.01f) continue;
            if (s + l > a && s < b) {
                if (n == 0) { float u = Math.max(0, a - s) / l; x[n] = r.x[i - 1] + u * dx; y[n++] = r.y[i - 1] + u * dy; }
                float u = Math.min(1, (b - s) / l);
                x[n] = r.x[i - 1] + u * dx;
                y[n++] = r.y[i - 1] + u * dy;
            }
            s += l;
        }
        return n < 2 ? null : new float[][]{Arrays.copyOf(x, n), Arrays.copyOf(y, n)};
    }

    /** Début et fin du stationnement d'une rue : pas dans les carrefours. */
    private static float[] span(Road r) {
        float len = 0;
        for (int i = 1; i < r.n; i++) len += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
        return new float[]{(r.fl & F_J0) != 0 ? r.hw + 4 : 0, len - ((r.fl & F_J1) != 0 ? r.hw + 4 : 0)};
    }

    /** Places au bord des rues : la chaussée s'élargit, le trottoir passe derrière. */
    private void roadBays(Mesh m) {
        for (float[] b : bays) if (b[5] == 0 && m.nv < 40000) {
            float dx = (float) Math.sin(b[2]) * b[4], dy = (float) Math.cos(b[2]) * b[4];
            ribbon(m, new float[]{b[0] - dx, b[0] + dx}, new float[]{b[1] - dy, b[1] + dy}, 2, b[3], L_ROAD, false, false, 0);
        }
        for (Object[] o : kerbs) {
            Road r = (Road) o[0];
            float[] se = span(r);
            float[][] q = se[1] - se[0] < 6 ? null : slice(r, se[0], se[1]);
            float w = KERB_W[(Integer) o[2]];
            for (int side = -1; side <= 1 && q != null; side += 2) {
                if (((Integer) o[1] & (side > 0 ? 1 : 2)) == 0 || m.nv > 45000) continue;
                float[][] p = offset(q[0], q[1], q[0].length, side * (r.hw + w / 2 - 0.3f));
                ribbon(m, p[0], p[1], p[0].length, w / 2, L_ROAD, false, false, 0);
            }
        }
    }

    /** Lignes blanches entre les places. Deux places voisines partagent la leur. */
    private void bayLines(Mesh k) {
        java.util.HashSet<Long> done = new java.util.HashSet<>();
        for (float[] b : bays) {
            if (k.nv > 52000) return;
            if (b[6] == 1) continue;
            float ux = (float) Math.sin(b[2]), uy = (float) Math.cos(b[2]);
            for (int s = -1; s <= 1; s += 2) {
                float x = b[0] + uy * b[3] * s, y = b[1] - ux * b[3] * s;
                int gx = Math.round(x * 2), gy = Math.round(y * 2);
                boolean known = false;
                for (int q = 0; q < 9 && !known; q++) known = done.contains((long) (gx + q % 3 - 1) << 32 ^ (gy + q / 3 - 1 & 0xffffffffL));
                if (known) continue;
                done.add((long) gx << 32 ^ (gy & 0xffffffffL));
                bar(k, x, y, ux, uy, 0, 0, 0.055f, b[4] - 0.1f, L_MARK);
            }
        }
        for (Object[] o : kerbs) {
            Road r = (Road) o[0];
            float[] se = span(r);
            int slant = (Integer) o[2];
            float w = KERB_W[slant], step = KERB_STEP[slant];
            if (se[1] - se[0] < 6) continue;
            float s = 0, next = se[0] + 0.1f;
            for (int i = 1; i < r.n; i++) {
                float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
                if (l < 0.02f) continue;
                dx /= l;
                dy /= l;
                for (; next < s + l && next < se[1] && k.nv < 52000; next += step) for (int side = -1; side <= 1; side += 2) {
                    if (((Integer) o[1] & (side > 0 ? 1 : 2)) == 0) continue;
                    float c = side * (r.hw + w / 2 - 0.3f), x = r.x[i - 1] + dx * (next - s) - dy * c, y = r.y[i - 1] + dy * (next - s) + dx * c;
                    float ex = -dy * side + (slant == 1 ? -dx * side * 0.6f : 0), ey = dx * side + (slant == 1 ? -dy * side * 0.6f : 0), n = (float) Math.hypot(ex, ey);
                    bar(k, x, y, ex / n, ey / n, 0, 0, 0.055f, w / 2 * n - 0.1f, L_MARK);
                }
                s += l;
            }
        }
    }

    // couleurs des panneaux : V_RED, et la teinte choisit rouge, blanc ou bleu
    private static final byte RED = 0, WHITE = 100, BLUE = -100;

    /** Une plaque verticale tournée vers (nx, ny). Points (droite, haut) dans le sens inverse des aiguilles d'une montre, en m. */
    private float big = 1;   // les panneaux sont un peu plus grands que les vrais, pour rester lisibles

    private void plate(int x, int y, float z, double nx, double ny, float out, byte color, float[] p, boolean back) {
        int n = p.length / 2;
        room(n);
        int b = cur.nv, col = back ? V_POLE : V_RED;
        tint = back ? 0 : color;
        double s = back ? -1 : 1;
        for (int i = 0; i < n; i++) {
            int q = back ? n - 1 - i : i;
            vert(x + (int) Math.round((-ny * p[2 * q] * big + nx * out) / UNIT), y + (int) Math.round((nx * p[2 * q] * big + ny * out) / UNIT),
                    Math.round((z + p[2 * q + 1] * big) / UNIT), (int) (nx * 127 * s), (int) (ny * 127 * s), 0, col, x, y);
        }
        for (int i = 1; i + 1 < n; i++) cur.tri(b, b + i, b + i + 1);
        tint = 0;
    }

    private static float[] disc(int n, float r, double from) {
        float[] p = new float[2 * n];
        for (int i = 0; i < n; i++) { p[2 * i] = (float) (r * Math.cos(from + i * 2 * Math.PI / n)); p[2 * i + 1] = (float) (r * Math.sin(from + i * 2 * Math.PI / n)); }
        return p;
    }

    private static float[] rect(float x0, float y0, float x1, float y1) { return new float[]{x0, y0, x1, y0, x1, y1, x0, y1}; }

    private static final float[] OCT = disc(8, 0.62f, Math.PI / 8), ROUND = disc(14, 0.58f, 0), TRI = {0, -0.62f, 0.70f, 0.56f, -0.70f, 0.56f}, TRI2 = {0, -0.32f, 0.44f, 0.41f, -0.44f, 0.41f};
    /** « STOP » en petits rectangles : x0, y0, x1, y1 (cm). */
    private static final int[][] STOP = {{-47, 13, -28, 18}, {-47, -2, -28, 3}, {-47, -18, -28, -13}, {-47, 3, -42, 13}, {-33, -13, -28, -2},
            {-23, 13, -2, 18}, {-15, -18, -10, 13}, {3, 13, 22, 18}, {3, -18, 22, -13}, {3, -13, 8, 13}, {17, -13, 22, 13},
            {28, -18, 33, 18}, {33, 13, 47, 18}, {33, -3, 47, 2}, {42, 2, 47, 13}};

    /** Panneaux au bord de la route : stop, cédez le passage, sens interdit. */
    private void roadSigns() {
        int n = 0;
        big = 1.25f;
        for (Object[] o : feet) {
            Foot f = (Foot) o[0];
            Marks.Mark k = (Marks.Mark) o[1];
            if ((k.kind != Marks.STOP && k.kind != Marks.YIELD) || Double.isNaN(k.head) || pass(f.r) != 1 || ++n > 60) continue;
            float d = f.r.hw + 0.9f;
            int x = Math.round((f.x + f.dy * d - f.dx * 0.6f) / UNIT), y = Math.round((f.y - f.dx * d - f.dy * 0.6f) / UNIT);
            box(x, y, 0, k.kind == Marks.STOP ? 100 : 95, 2, V_POLE);
            double nx = -f.dx, ny = -f.dy;
            if (k.kind == Marks.STOP) {
                plate(x, y, 2.5f, nx, ny, 0.06f, RED, OCT, false);
                plate(x, y, 2.5f, nx, ny, 0.05f, RED, OCT, true);
                for (int[] r : STOP) plate(x, y, 2.5f, nx, ny, 0.11f, WHITE, rect(r[0] / 100f, r[1] / 100f, r[2] / 100f, r[3] / 100f), false);
            } else {
                plate(x, y, 2.4f, nx, ny, 0.06f, RED, TRI, false);
                plate(x, y, 2.4f, nx, ny, 0.05f, RED, TRI, true);
                plate(x, y, 2.4f, nx, ny, 0.11f, WHITE, TRI2, false);
            }
        }
        n = 0;
        for (Road r : road) { // bout d'une rue à sens unique : interdit d'y entrer à l'envers
            if (r.c < 3 || r.c > 5 || pass(r) != 1 || (r.fl & (F_ONEWAY | F_J1 | F_ROUND)) != (F_ONEWAY | F_J1) || r.next1 >= 0 || ++n > 40) continue;
            float len = 0, s = 0;
            for (int i = 1; i < r.n; i++) len += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
            float at = len - (r.cut1 >= 0 ? r.cut1 : r.hw + 5) - 0.5f;
            if (len < 40) continue;
            for (int i = 1; i < r.n; i++) {
                float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
                if (l < 0.02f || s + l < at) { s += l; continue; }
                dx /= l;
                dy /= l;
                float px = r.x[i - 1] + dx * (at - s) - dy * (r.hw + 0.9f), py = r.y[i - 1] + dy * (at - s) + dx * (r.hw + 0.9f);
                int x = Math.round(px / UNIT), y = Math.round(py / UNIT);
                box(x, y, 0, 95, 2, V_POLE);
                plate(x, y, 2.45f, dx, dy, 0.06f, RED, ROUND, false);
                plate(x, y, 2.45f, dx, dy, 0.05f, RED, ROUND, true);
                plate(x, y, 2.45f, dx, dy, 0.11f, WHITE, rect(-0.42f, -0.10f, 0.42f, 0.10f), false);
                break;
            }
        }
    }

    /** Colonne à n côtés, de rayon r0 en bas à r1 en haut (r1 = 0 : une pointe). */
    private void column(int x, int y, int z0, int z1, double r0, double r1, int n, double turn, int col, byte color) {
        room(n * 4);
        for (int i = 0; i < n; i++) {
            double a = turn + i * 2 * Math.PI / n, b = turn + (i + 1) * 2 * Math.PI / n, c = (a + b) / 2;
            int nx = (int) (Math.cos(c) * 120), ny = (int) (Math.sin(c) * 120), nz = r1 < r0 * 0.5 ? 40 : 0, o = cur.nv;
            tint = color;
            vert(x + (int) (Math.cos(a) * r0), y + (int) (Math.sin(a) * r0), z0, nx, ny, nz, col, x, y);
            vert(x + (int) (Math.cos(b) * r0), y + (int) (Math.sin(b) * r0), z0, nx, ny, nz, col, x, y);
            vert(x + (int) (Math.cos(b) * r1), y + (int) (Math.sin(b) * r1), z1, nx, ny, nz, col, x, y);
            vert(x + (int) (Math.cos(a) * r1), y + (int) (Math.sin(a) * r1), z1, nx, ny, nz, col, x, y);
            cur.tri(o, o + 1, o + 2);
            cur.tri(o, o + 2, o + 3);
        }
    }

    /** Clochers, tours, éoliennes et châteaux d'eau : la hauteur vient de la carte, la forme est simplifiée. */
    private void landmark(Spot s) {
        int x = Math.round(s.x / UNIT), y = Math.round(s.y / UNIT);
        double h = Math.max(8, Math.min(200, s.count));
        byte wall;
        switch (s.kind) {
            case Places.CHURCH: case Places.TOWER:
                double half = s.kind == Places.CHURCH ? 2.7 + h / 40 : 3 + h / 25, eave;
                // le bâtiment dessous, s'il est connu : la flèche le dépasse
                float under = 0;
                for (int i = 0; i + 3 < nSolid; i += 4) if (Math.hypot(solid[i] - s.x, solid[i + 1] - s.y) < Math.max(4, solid[i + 2] * 0.8)) under = Math.max(under, solid[i + 3]);
                if (s.count < 8) h = under > 12 ? under * 1.2 : 25;
                h = Math.min(200, Math.max(h, under * 1.2));
                eave = Math.max(under, h * (s.kind == Places.CHURCH ? 0.62 : 0.76));
                about(x, y, half, h, x * 31 ^ y);
                wall = tint;
                column(x, y, 0, (int) (eave * 50), half * 70, half * 70, 4, Math.PI / 4, V_BUILDING, wall);
                column(x, y, (int) (eave * 50), (int) (h * 50), half * 74, 0, 4, Math.PI / 4, V_ROOF, (byte) -90);
                break;
            case Places.WATER:
                h = s.count > 8 ? h : 30;
                about(x, y, 6, h, 1);
                column(x, y, 0, (int) (h * 34), 130, 130, 10, 0, V_RED, WHITE);
                column(x, y, (int) (h * 34), (int) (h * 40), 130, 420, 10, 0, V_RED, WHITE);
                column(x, y, (int) (h * 40), (int) (h * 47), 420, 420, 10, 0, V_RED, WHITE);
                column(x, y, (int) (h * 47), (int) (h * 50), 420, 0, 10, 0, V_ROOF, (byte) -90);
                break;
            case Places.WIND:
                big = 1;
                h = s.count > 20 ? Math.min(150, h) : 90;
                about(x, y, 2, h, 1);
                column(x, y, 0, (int) (h * 50), 110, 60, 8, 0, V_RED, WHITE);
                tint = WHITE;
                box(x, y, (int) (h * 50) - 60, (int) (h * 50) + 80, 90, V_RED);
                double nx = -0.707, ny = -0.707; // face au vent du sud-ouest
                for (int i = 0; i < 3; i++) {
                    double a = 0.4 + (x & 15) * 0.13 + i * 2 * Math.PI / 3, l = h * 0.5, c = Math.cos(a), q = Math.sin(a);
                    float[] p = {(float) (-q * 1.1), (float) (c * 1.1), (float) (q * 1.3), (float) (-c * 1.3), (float) (c * l), (float) (q * l)};
                    plate(x, y, (float) h, nx, ny, 2.2f, WHITE, new float[]{p[0], p[1], p[2], p[3], p[4], p[5]}, false);
                    plate(x, y, (float) h, -nx, -ny, -2.1f, WHITE, new float[]{-p[2], p[3], -p[0], p[1], -p[4], p[5]}, false);
                }
                break;
            default:
                return;
        }
        info = 0;
        tint = 0;
    }

    private Road[] road;   // routes de la case en cours (telles que dans le fichier)

    /** Marquages de cette case, chacun posé sur sa route (avant le décalage des chaussées). */
    private java.util.List<Object[]> feet(Tile t) {
        ArrayList<Object[]> res = new ArrayList<>();
        Marks ms = marks;
        if (ms == null) return res;
        for (Marks.Mark k : ms.in(t.iy * DLAT, t.ix * DLON, (t.iy + 1) * DLAT, (t.ix + 1) * DLON)) {
            Foot f = foot((float) ((k.lon - t.ix * DLON) * kx(t.iy)), (float) ((k.lat - t.iy * DLAT) * KY), 1.2f, k.head);
            if (f != null && (f.r.fl & F_TUNNEL) == 0) res.add(new Object[]{f, k});
        }
        return res;
    }

    /** Passage pour piétons (bandes blanches), ligne d'arrêt, ou triangles « cédez le passage ». */
    private static void painted(Mesh m, Foot f, Marks.Mark k) {
        Road r = f.r;
        float half = r.hw - 0.45f, dx = f.dx, dy = f.dy; // (dx, dy) : sens de la marche ; à droite : (dy, -dx)
        float off = r.way == null ? 0 : (float) ((dx * (r.x[r.n - 1] - r.x[0]) + dy * (r.y[r.n - 1] - r.y[0]) > 0 ? 1 : -1) * (r.forward ? r.way.off : -r.way.off));
        if (Math.abs(off) <= 0.4f) off = 0;
        float cx = f.x + dy * off, cy = f.y - dx * off;
        if (k.kind == Marks.CROSSING) {
            // la chaussée d'abord (le marquage de la route s'interrompt), puis les bandes
            bar(m, cx, cy, dx, dy, 0, 0, half, 2.1f, r.c == 0 ? L_MOTORWAY : L_ROAD);
            int n = Math.max(2, Math.round(2 * half / 1.0f));
            float step = 2 * half / n;
            for (int i = 0; i < n; i++) bar(m, cx, cy, dx, dy, -half + (i + 0.5f) * step, 0, step * 0.27f, 1.5f, L_MARK);
            return;
        }
        // de l'axe de la rue jusqu'au bord droit
        float left = (r.fl & F_ONEWAY) != 0 ? -half : 0, right = half;
        if (r.way != null && !r.way.oneway) {
            Lanes.Way w = r.way;
            boolean fw = (dx * (r.x[r.n - 1] - r.x[0]) + dy * (r.y[r.n - 1] - r.y[0]) > 0) == r.forward;
            int mine = fw ? w.f : w.b, other = fw ? w.b : w.f, all = mine + other + w.m;
            if (mine > 0) left = (float) ((-all / 2.0 + other + w.m) * w.lw) + 0.15f;
        }
        if (k.kind != Marks.YIELD) { bar(m, cx, cy, dx, dy, (left + right) / 2, -0.4f, (right - left) / 2, 0.22f, L_MARK); return; }
        for (float x = left + 0.35f; x < right - 0.2f; x += 0.75f) { // pointe vers le conducteur
            int a = m.nv;
            float px = cx + dy * x, py = cy - dx * x;
            lv(m, px, py, dy, -dx, 0.24f, 1, L_MARK, 0, UNIT);
            lv(m, px, py, -dy, dx, 0.24f, -1, L_MARK, 0, UNIT);
            lv(m, px - dx * 0.6f, py - dy * 0.6f, 0, 0, 0.24f, 0, L_MARK, 0, UNIT);
            m.tri(a, a + 1, a + 2);
        }
    }

    /** Rectangle peint : à x m à droite et y m devant, demi-largeur hw (en travers), demi-longueur hl. */
    private static void bar(Mesh m, float cx, float cy, float dx, float dy, float x, float y, float hw, float hl, int col) {
        float px = cx + dy * x + dx * y, py = cy - dx * x + dy * y;
        ribbon(m, new float[]{px - dx * hl, px + dx * hl}, new float[]{py - dy * hl, py + dy * hl}, 2, hw, col, false, false, 0);
    }

    /** Traverses sous les rails, tous les 1,5 m. */
    private static void sleepers(Mesh m, Road r) {
        float s = 0, next = 0.7f;
        for (int i = 1; i < r.n; i++) {
            float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
            if (l < 0.02f) continue;
            for (; next < s + l && m.nv < 40000; next += 1.5f) {
                float u = (next - s) / l;
                bar(m, r.x[i - 1] + u * dx, r.y[i - 1] + u * dy, dx / l, dy / l, 0, 0, 1.15f, 0.13f, L_RAIL);
            }
            s += l;
        }
    }

    /** Chaussée qui change de largeur en douceur près de ses bouts. */
    private static void taper(Mesh m, Road r, int col) {
        float[] cum = new float[r.n];
        for (int i = 1; i < r.n; i++) cum[i] = cum[i - 1] + (float) Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
        float len = cum[r.n - 1], run = Math.min(16, len * 0.48f);
        if (len < 0.5f) { ribbon(m, r.x, r.y, r.n, r.hw, col, true, true, 0); return; }
        float[] at = new float[r.n + 8];
        int n = 0, add = 0;
        float[] extra = {run * 0.33f, run * 0.67f, run, len - run, len - run * 0.67f, len - run * 0.33f};
        for (int i = 0; i < r.n; i++) {
            while (add < 6 && extra[add] < cum[i] - 0.05f) { if (n == 0 || extra[add] > at[n - 1] + 0.05f) at[n++] = extra[add]; add++; }
            at[n++] = cum[i];
        }
        float[] x = new float[n], y = new float[n], w = new float[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            while (k + 2 < r.n && cum[k + 1] < at[i]) k++;
            float l = cum[k + 1] - cum[k], u = l < 1e-4f ? 0 : Math.max(0, Math.min(1, (at[i] - cum[k]) / l));
            x[i] = r.x[k] + u * (r.x[k + 1] - r.x[k]);
            y[i] = r.y[k] + u * (r.y[k + 1] - r.y[k]);
            float a = Math.min(1, at[i] / run), b = Math.min(1, (len - at[i]) / run);
            a = a * a * (3 - 2 * a);
            b = b * b * (3 - 2 * b);
            w[i] = r.hw + (r.h0 - r.hw) * (1 - a) + (r.h1 - r.hw) * (1 - b);
        }
        ribbon(m, x, y, n, r.hw, w, col, true, true, 0, UNIT);
    }

    private static void end(java.util.HashMap<Long, java.util.ArrayList<Integer>> m, float x, float y, int id) {
        long k = (long) Math.round(x * 10) << 32 ^ (Math.round(y * 10) & 0xffffffffL);
        java.util.ArrayList<Integer> l = m.get(k);
        if (l == null) m.put(k, l = new java.util.ArrayList<>());
        l.add(id);
    }

    /** Cosinus entre deux routes qui partent du même carrefour (-1 : l'une continue l'autre). */
    private static double turn(Road a, int ea, Road b, int eb) {
        double[] u = away(a, ea), v = away(b, eb);
        return u[0] * v[0] + u[1] * v[1];
    }

    private static double[] away(Road r, int e) {
        int o = e == 0 ? 0 : r.n - 1, i = o, st = e == 0 ? 1 : -1;
        double dx = 0, dy = 0;
        while ((i += st) >= 0 && i < r.n) { dx = r.x[i] - r.x[o]; dy = r.y[i] - r.y[o]; if (Math.hypot(dx, dy) > 6) break; }
        double l = Math.max(0.01, Math.hypot(dx, dy));
        return new double[]{dx / l, dy / l};
    }

    /** Cherche la route dans le fichier des bandes (au milieu de son plus long morceau droit). */
    private static void lanesOf(Tile t, Road r) {
        int b = 1;
        double best = 0;
        for (int i = 1; i < r.n; i++) {
            double l = Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
            if (l > best) { best = l; b = i; }
        }
        if (best < 1.5) return;
        double x = (r.x[b] + r.x[b - 1]) / 2, y = (r.y[b] + r.y[b - 1]) / 2, dx = r.x[b] - r.x[b - 1], dy = r.y[b] - r.y[b - 1];
        double lat = t.iy * DLAT + y / KY, lon = t.ix * DLON + x / kx(t.iy), h = Math.toDegrees(Math.atan2(dx, dy));
        Lanes.Way w = lanes.way(lat, lon, h);
        if (w == null || w.f + w.b == 0) return;
        r.way = w;
        // la route est-elle dessinée dans le même sens que dans le fichier des bandes ?
        double c = 1e18;
        for (int k = 0; k + 1 < w.la.length; k++) {
            double ax = (w.lo[k] / 1e6 - lon) * kx(t.iy), ay = (w.la[k] / 1e6 - lat) * KY, bx = (w.lo[k + 1] / 1e6 - lon) * kx(t.iy), by = (w.la[k + 1] / 1e6 - lat) * KY;
            double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
            if (l2 < 0.01) continue;
            double u = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2)), d = Math.hypot(ax + u * sx, ay + u * sy);
            if (d < c) { c = d; r.forward = sx * dx + sy * dy > 0; }
        }
        double off = r.forward ? w.off : -w.off;
        r.hw = Math.max(r.hw, (float) ((w.f + w.b + w.m) * w.lw / 2 + 0.3));
        if (Math.abs(off) > 0.4) { float[][] q = offset(r.x, r.y, r.n, (float) -off); r.x = q[0]; r.y = q[1]; } // chaussée à côté de la ligne
    }

    /** Marquages d'une route dont on connaît les bandes : séparations, ligne entre les deux sens, flèches. */
    private static void laneMarks(Mesh m, Road r, float a, float b) {
        Lanes.Way w = r.way;
        int left = w.oneway ? 0 : r.forward ? w.b : w.f, right = w.oneway ? w.f : r.forward ? w.f : w.b, n = left + w.m + right;
        float lw = (float) w.lw, half = n * lw / 2;
        if (r.c <= 1) {
            line(m, r, a, b, half, 0.11f, false);
            line(m, r, a, b, -half, 0.11f, false);
        }
        for (int k = 1; k < n; k++) {
            float off = half - k * lw; // + = à gauche
            boolean mid = k == left && left > 0 && w.m == 0;
            if (mid && n >= 3) {
                line(m, r, a, b, off - 0.14f, 0.07f, false);
                line(m, r, a, b, off + 0.14f, 0.07f, false);
            } else line(m, r, a, b, off, 0.08f, true);
        }
        // flèches avant le carrefour, dans chaque sens
        int[] tr = w.oneway || r.forward ? w.tf : w.tb, tl = w.oneway ? null : r.forward ? w.tb : w.tf;
        if (w.oneway && !r.forward) return;
        if (b - a < 14) return;
        if (tr != null && tr.length == right && (r.fl & F_J1) != 0)
            for (int i = 0; i < right; i++) for (float d = 9; d < Math.min(80, b - a); d += 32) arrow(m, r, b - d, half - (left + w.m + i + 0.5f) * lw, tr[i], 1);
        if (tl != null && tl.length == left && (r.fl & F_J0) != 0)
            for (int i = 0; i < left; i++) for (float d = 9; d < Math.min(80, b - a); d += 32) arrow(m, r, a + d, half - (left - i - 0.5f) * lw, tl[i], -1);
    }

    /** Une flèche au sol : t = Lanes.LEFT, THROUGH, RIGHT (combinables) ; way = 1 dans le sens de la route, -1 en face. */
    private static void arrow(Mesh m, Road r, float at, float off, int t, int way) {
        if ((t & 7) == 0 || m.nv > 58000) return;
        float s = 0;
        for (int i = 1; i < r.n; i++) {
            float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
            if (l < 0.02f) continue;
            if (s + l < at && i < r.n - 1) { s += l; continue; }
            dx /= l;
            dy /= l;
            float x = r.x[i - 1] + dx * (at - s) - dy * off, y = r.y[i - 1] + dy * (at - s) + dx * off;
            dx *= way;
            dy *= way;
            boolean up = (t & Lanes.THROUGH) != 0;
            stroke(m, x, y, dx, dy, 0, -2.2f, 0, up ? 1.7f : 0.5f);
            if (up) tip(m, x + dx * 1.3f, y + dy * 1.3f, dx, dy);
            for (int k = -1; k <= 1; k += 2) {
                if ((t & (k < 0 ? Lanes.LEFT : Lanes.RIGHT)) == 0) continue;
                float b = up ? -0.6f : 0.45f;
                stroke(m, x, y, dx, dy, 0, b, k * 0.7f, b + 0.55f);
                float ux = (dy * k * 0.95f + dx * 0.75f) / 1.21f, uy = (-dx * k * 0.95f + dy * 0.75f) / 1.21f; // sens de la branche
                tip(m, x + dy * k * 0.52f + dx * (b + 0.41f), y - dx * k * 0.52f + dy * (b + 0.41f), ux, uy);
            }
            return;
        }
    }

    /** Pointe de flèche pleine : 1,1 m de long, 0,9 m de large. */
    /** Pointe de flèche de n'importe quelle taille (dans la direction dx, dy). */
    static void tip(Mesh m, float x, float y, float dx, float dy, float half, float len, float unit) {
        float l = Math.max(1e-4f, (float) Math.hypot(dx, dy));
        dx /= l;
        dy /= l;
        int a = m.nv;
        lv(m, x, y, -dy, dx, half, 1, L_MARK, 0, unit);
        lv(m, x, y, dy, -dx, half, -1, L_MARK, 0, unit);
        lv(m, x + dx * len, y + dy * len, 0, 0, half, 0, L_MARK, 0, unit);
        m.tri(a + 1, a + 2, a);
    }

    private static void tip(Mesh m, float x, float y, float dx, float dy) {
        int a = m.nv;
        lv(m, x, y, -dy, dx, 0.46f, 1, L_MARK, 0, UNIT);
        lv(m, x, y, dy, -dx, 0.46f, -1, L_MARK, 0, UNIT);
        lv(m, x + dx * 1.1f, y + dy * 1.1f, 0, 0, 0.46f, 0, L_MARK, 0, UNIT);
        m.tri(a + 1, a + 2, a);
    }

    /** Trait de (a, b) à (c, d) : a et c vers la droite, b et d vers l'avant, dans le sens (dx, dy). */
    private static void stroke(Mesh m, float x, float y, float dx, float dy, float a, float b, float c, float d) {
        float[] px = {x + dy * a + dx * b, x + dy * c + dx * d}, py = {y - dx * a + dy * b, y - dx * c + dy * d};
        ribbon(m, px, py, 2, 0.13f, L_MARK, false, false, 0);
    }

    private static void marks(Mesh m, Road r) {
        boolean ow = (r.fl & F_ONEWAY) != 0;
        int lanes = r.lanes;
        if ((r.fl & F_ROUND) != 0) return;
        float len = 0;
        for (int i = 1; i < r.n; i++) len += Math.hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1]);
        float trim = r.hw + 5;
        float a = (r.fl & F_J0) == 0 ? 0 : r.cut0 >= 0 ? r.cut0 : trim, b = len - ((r.fl & F_J1) == 0 ? 0 : r.cut1 >= 0 ? r.cut1 : trim);
        if (b - a < 2) return;
        if (r.way != null) { laneMarks(m, r, a, b); return; }
        float usable = r.c <= 1 ? r.hw - 0.9f : r.hw - 0.3f;
        if (r.c <= 1) { // bords continus des grandes routes
            line(m, r, a, b, usable, 0.11f, false);
            line(m, r, a, b, -usable, 0.11f, false);
        }
        if (lanes < 2 && (ow || r.hw < 2.7f)) return;
        if (lanes < 2) lanes = 2;
        float lw = 2 * usable / lanes;
        for (int k = 1; k < lanes; k++) {
            float off = -usable + k * lw;
            boolean mid = !ow && k * 2 == lanes;
            if (mid && lanes >= 4) {
                line(m, r, a, b, off - 0.14f, 0.07f, false);
                line(m, r, a, b, off + 0.14f, 0.07f, false);
            } else line(m, r, a, b, off, 0.08f, true);
        }
    }

    /** Ligne blanche entre les distances a et b, décalée de off mètres du milieu, continue ou en tirets. */
    private static void line(Mesh m, Road r, float a, float b, float off, float hw, boolean dashed) {
        float s = 0;
        float[] x = new float[2], y = new float[2];
        for (int i = 1; i < r.n; i++) {
            float dx = r.x[i] - r.x[i - 1], dy = r.y[i] - r.y[i - 1], l = (float) Math.hypot(dx, dy);
            if (l < 0.02f) continue;
            dx /= l;
            dy /= l;
            float ox = r.x[i - 1] - dy * off, oy = r.y[i - 1] + dx * off;
            float u = Math.max(a, s), v = Math.min(b, s + l);
            if (!dashed) {
                if (v > u) seg(m, x, y, ox, oy, dx, dy, u - s, v - s, hw);
            } else {
                float k = (float) Math.floor((u + r.phase) / PERIOD) * PERIOD - r.phase;
                for (; k < v; k += PERIOD) {
                    float e = Math.max(k, u), g = Math.min(k + DASH, v);
                    if (g - e > 0.1f && m.nv < 59000) seg(m, x, y, ox, oy, dx, dy, e - s, g - s, hw);
                }
            }
            s += l;
        }
    }

    private static void seg(Mesh m, float[] x, float[] y, float ox, float oy, float dx, float dy, float a, float b, float hw) {
        x[0] = ox + dx * a;
        y[0] = oy + dy * a;
        x[1] = ox + dx * b;
        y[1] = oy + dy * b;
        ribbon(m, x, y, 2, hw, L_MARK, false, false, 0);
    }
}
