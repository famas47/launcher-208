package be.pa.launcher208;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;

/** Téléchargement de gros fichiers en Wi-Fi depuis la page du projet, avec reprise là où il s'était arrêté. */
class FileDl {
    private final String base, name;
    private final String[] files;

    volatile boolean running;
    volatile long done, total;
    volatile String status = "";
    private volatile boolean cancel;
    Runnable onProgress;

    FileDl(String base, String[] files, String name) {
        this.base = base;
        this.files = files;
        this.name = name;
    }

    /** Tout est téléchargé (appelé sur le fil du téléchargement). */
    void onReady() { }

    static File dir(Context c) {
        File d = c.getExternalFilesDir(null);
        return d != null ? d : c.getFilesDir();
    }

    private File dest(Context c, int i) { return new File(dir(c), files[i]); }

    // ---------- Téléchargement ----------

    private void progress() {
        App.I.main.post(new Runnable() {
            @Override public void run() { if (onProgress != null) onProgress.run(); }
        });
    }

    void cancel() { cancel = true; }

    void download(final Context c) {
        if (running) return;
        running = true;
        cancel = false;
        status = "Connexion…";
        progress();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // taille totale d'abord (pour la barre de progression et la place libre)
                    long[] sizes = new long[files.length];
                    long all = 0;
                    for (int i = 0; i < files.length; i++) { sizes[i] = remoteSize(base + files[i]); all += sizes[i]; }
                    total = all;
                    File d = dir(c);
                    if (!d.exists()) d.mkdirs();
                    long have = 0;
                    for (int i = 0; i < files.length; i++) have += Math.max(dest(c, i).length(), part(c, i).length());
                    if (all > 0 && d.getUsableSpace() < all - have + 50L * 1024 * 1024) throw new Exception("pas assez de place sur l'autoradio");
                    done = 0;
                    for (int i = 0; i < files.length; i++) {
                        File dest = dest(c, i);
                        if (dest.exists() && dest.length() == sizes[i]) { done += sizes[i]; continue; }
                        fetch(base + files[i], part(c, i), sizes[i]);
                        File p = part(c, i);
                        if (sizes[i] > 0 && p.length() != sizes[i]) throw new Exception("téléchargement incomplet, touche pour reprendre");
                        if (dest.exists()) dest.delete();
                        if (!p.renameTo(dest)) throw new Exception("impossible d'enregistrer le fichier");
                    }
                    onReady();
                    status = "Prêt";
                } catch (Exception e) {
                    status = "Interrompu : " + Net.why(e);
                } finally {
                    running = false;
                    progress();
                }
            }
        }, name).start();
    }

    private File part(Context c, int i) { return new File(dir(c), files[i] + ".part"); }

    /** Ouvre l'adresse en suivant les redirections (GitHub renvoie vers son serveur de fichiers). */
    private static HttpURLConnection connect(String url, long from, String method) throws Exception {
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection h = Net.open(url);
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(15000);
            h.setReadTimeout(30000);
            if (method != null) h.setRequestMethod(method);
            if (from > 0) h.setRequestProperty("Range", "bytes=" + from + "-");
            int code = h.getResponseCode();
            if (code >= 300 && code < 400 && h.getHeaderField("Location") != null) {
                url = new java.net.URL(new java.net.URL(url), h.getHeaderField("Location")).toString();
                h.disconnect();
                continue;
            }
            return h;
        }
        throw new Exception("trop de redirections");
    }

    private static long remoteSize(String url) throws Exception {
        HttpURLConnection h = connect(url, 0, "HEAD");
        try {
            int code = h.getResponseCode();
            if (code != 200) throw new Exception("le serveur répond " + code);
            long len = h.getContentLength();
            if (android.os.Build.VERSION.SDK_INT >= 24) len = h.getContentLengthLong();
            return len;
        } finally {
            h.disconnect();
        }
    }

    private void fetch(String url, File part, long size) throws Exception {
        long have = part.exists() ? part.length() : 0;
        if (size > 0 && have >= size) { done += have; return; }
        HttpURLConnection h = connect(url, have, null);
        try {
            int code = h.getResponseCode();
            boolean append = code == 206 && have > 0;
            if (code != 200 && code != 206) throw new Exception("le serveur répond " + code);
            done += append ? have : 0;
            InputStream in = h.getInputStream();
            OutputStream out = new FileOutputStream(part, append);
            byte[] buf = new byte[64 * 1024];
            int n;
            long lastUi = 0;
            try {
                while ((n = in.read(buf)) > 0) {
                    if (cancel) throw new Exception("arrêté");
                    out.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 500) {
                        lastUi = now;
                        status = "Téléchargement…";
                        progress();
                    }
                }
            } finally {
                out.close();
                in.close();
            }
        } finally {
            h.disconnect();
        }
    }
}
