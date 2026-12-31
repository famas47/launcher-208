package be.pa.launcher208;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Random;

/**
 * Essais de la vue 3D sur ordinateur : lit toutes les cases d'un fichier (ou un échantillon), vérifie que chaque
 * triangle pointe vers un sommet qui existe, puis abîme des cases au hasard : jamais de blocage ni de mémoire folle.
 *   java ... be.pa.launcher208.Fuzz3D fichier.bin [nombre de cases]
 */
public class Fuzz3D {
    static int bad;
    static void ok(boolean c, String w) { if (!c && bad++ < 30) System.out.println("  ÉCHEC : " + w); }

    static void check(World3D.Tile t, String w) {
        idx(t.groundV, t.groundI, 8, w + " sol");
        idx(t.lineV, t.lineI, 16, w + " lignes");
        idx(t.markV, t.markI, 16, w + " marquages");
        idx(t.glowV, t.glowI, 8, w + " lampadaires");
        ok(t.walkFrom <= t.walkTo && t.walkTo <= t.lineEnd[1], w + " : trottoirs");
        for (int i = 0; i < t.volV.size(); i++) idx(t.volV.get(i), t.volI.get(i), 16, w + " volumes");
        ok(t.volV.isEmpty() || t.volFar <= t.volI.get(0).capacity() / 2, w + " : fin des gros bâtiments");
        ok(t.lineEnd[3] == t.lineI.capacity() / 2 && t.markEnd[1] == t.markI.capacity() / 2, w + " : groupes de lignes");
    }

    static void idx(java.nio.ByteBuffer v, java.nio.ByteBuffer i, int stride, String w) {
        int n = v.capacity() / stride;
        ok(n <= 65535, w + " : " + n + " sommets");
        for (int k = 0; k < i.capacity(); k += 2) if ((i.getShort(k) & 0xffff) >= n) { ok(false, w + " : numéro hors limite"); return; }
    }

    /** Fichier des marquages abîmé : refusé ou lu, jamais de plantage. */
    static void fuzzMarks(byte[] good) {
        Random r = new Random(4);
        int refused = 0;
        for (int k = 0; k < 200; k++) {
            byte[] b = good.clone();
            for (int z = 0; z < 1 + r.nextInt(20); z++) b[k % 2 == 0 ? r.nextInt(b.length) : r.nextInt(400)] = (byte) r.nextInt(256);
            if (k % 5 == 0) b = java.util.Arrays.copyOf(b, r.nextInt(b.length));
            try {
                Marks m = Marks.read(new java.io.ByteArrayInputStream(b));
                for (int q = 0; q < 40; q++) {
                    double la = 49.5 + r.nextDouble() * 2, lo = 2.6 + r.nextDouble() * 3.7;
                    for (Marks.Mark x : m.in(la, lo, la + 0.0036, lo + 0.0056)) ok(x.kind >= 1 && x.kind <= 4 && x.lat >= la && x.lon >= lo, "marquage");
                }
            } catch (IOException e) { refused++; }
        }
        System.out.println("marquages : 200 fichiers abîmés, " + refused + " refusés");
    }

    /** Fichier des lieux abîmé : même chose. Puis des lieux absurdes posés dans de vraies cases. */
    static void fuzzPlaces(byte[] good, World3D w, int[] keys) throws Exception {
        Random r = new Random(5);
        int refused = 0, tiles = 0;
        Places real = World3D.places;
        for (int k = 0; k < 200; k++) {
            byte[] b = good.clone();
            for (int z = 0; z < 1 + r.nextInt(3000); z++) b[k % 2 == 0 ? r.nextInt(b.length) : r.nextInt(400)] = (byte) r.nextInt(256);
            if (k % 5 == 0) b = java.util.Arrays.copyOf(b, r.nextInt(b.length));
            try {
                World3D.places = Places.read(new java.io.ByteArrayInputStream(b));
                for (int q = 0; q < 25; q++) {
                    int key = keys[r.nextInt(keys.length)];
                    long t = System.nanoTime();
                    check(w.load(key), "lieux abîmés, case " + key);
                    ok(System.nanoTime() - t < 3_000_000_000L, "lieux : trop long");
                    tiles++;
                }
            } catch (IOException e) { refused++; }
        }
        World3D.places = real;
        System.out.println("lieux : 200 fichiers abîmés, " + refused + " refusés, " + tiles + " cases dessinées avec");
    }

    public static void main(String[] a) throws Exception {
        File f = new File(a[0]);
        // bandes et marquages, comme dans l'appli (arguments 3 à 5)
        if (a.length > 3) {
            World3D.lanes = Lanes.read(new java.io.FileInputStream(a[2]));
            World3D.marks = Marks.read(new java.io.FileInputStream(a[3]));
            fuzzMarks(Files.readAllBytes(new File(a[3]).toPath()));
        }
        if (a.length > 4) World3D.places = Places.read(new java.io.FileInputStream(a[4]));
        World3D w = new World3D(f);
        java.lang.reflect.Field kf = World3D.class.getDeclaredField("keys");
        kf.setAccessible(true);
        int[] keys = (int[]) kf.get(w);
        int max = a.length > 1 ? Integer.parseInt(a[1]) : keys.length, step = Math.max(1, keys.length / max), n = 0, bmax = 0;
        long t0 = System.nanoTime(), worst = 0, bytes = 0, blds = 0;
        for (int i = 0; i < keys.length; i += step) {
            long t = System.nanoTime();
            World3D.Tile q = w.load(keys[i]);
            worst = Math.max(worst, System.nanoTime() - t);
            check(q, "case " + keys[i]);
            bytes += q.bytes;
            bmax = Math.max(bmax, q.bytes);
            blds += q.buildings;
            n++;
        }
        System.out.printf(Locale.ROOT, "%d cases sur %d lues : %d bâtiments, %.2f ms par case (pire %.0f ms), %d Ko pour la puce en moyenne (pire %d Ko)%n",
                n, keys.length, blds, (System.nanoTime() - t0) / 1e6 / n, worst / 1e6, bytes / 1024 / n, bmax / 1024);
        if (a.length > 4) fuzzPlaces(Files.readAllBytes(new File(a[4]).toPath()), w, keys);
        w.close();
        // un petit fichier fait de quelques cases, abîmé de toutes les façons
        byte[] all = new byte[(int) Math.min(f.length(), 3_000_000)];
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r")) { r.readFully(all); }
        Random rnd = new Random(208);
        int refused = 0, soft = 0, fine = 0;
        File tmp = File.createTempFile("abime", ".bin");
        // cases décompressées puis abîmées : c'est le pire cas (la compression ne détecte rien)
        World3D src = new World3D(f);
        java.lang.reflect.Field raw = World3D.class.getDeclaredField("raw"), en = World3D.class.getDeclaredField("end");
        raw.setAccessible(true);
        en.setAccessible(true);
        for (int k = 0; k < 1500; k++) {
            int key = keys[rnd.nextInt(keys.length)];
            src.load(key);
            byte[] d = java.util.Arrays.copyOf((byte[]) raw.get(src), (Integer) en.get(src));
            for (int z = 0, m = 1 + rnd.nextInt(6); z < m; z++) d[rnd.nextInt(d.length)] = (byte) rnd.nextInt(256);
            if (k % 7 == 0) d = java.util.Arrays.copyOf(d, rnd.nextInt(d.length) + 1);
            java.util.zip.Deflater df = new java.util.zip.Deflater(1, true);
            df.setInput(d);
            df.finish();
            byte[] o = new byte[d.length * 2 + 100];
            int l = df.deflate(o);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(20 + l).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            b.put(new byte[]{'L', '3', 'D', '1'}).putInt(1).putInt(key).putInt(20).putInt(l).put(o, 0, l);
            Files.write(tmp.toPath(), b.array());
            long t = System.nanoTime();
            try (World3D x = new World3D(tmp)) {
                World3D.Tile q = x.load(key);
                check(q, "abîmée " + k);
                fine++;
            } catch (IOException | RuntimeException e) { soft++; }
            ok(System.nanoTime() - t < 3_000_000_000L, "trop long");
        }
        for (int k = 0; k < 400; k++) { // fichier coupé ou en-tête abîmé
            byte[] d = java.util.Arrays.copyOf(all, k % 2 == 0 ? rnd.nextInt(all.length) : all.length);
            for (int z = 0; z < 4 && d.length > 200; z++) d[rnd.nextInt(200)] = (byte) rnd.nextInt(256);
            Files.write(tmp.toPath(), d);
            try (World3D x = new World3D(tmp)) { try { x.load(keys[0]); } catch (IOException | RuntimeException e) { soft++; } }
            catch (IOException | RuntimeException e) { refused++; }
        }
        tmp.delete();
        System.out.printf("1900 fichiers abîmés : %d refusés à l'ouverture, %d cases écartées, %d encore dessinables, %d échecs%n", refused, soft, fine, bad);
        System.out.println(bad == 0 ? "RÉSULTAT : OK" : "RÉSULTAT : ÉCHEC");
        System.exit(bad == 0 ? 0 : 1);
    }
}
