package be.pa.launcher208;

import android.content.Context;

import java.io.File;

/** Fichier de la vue 3D : routes, verdure et bâtiments de toute la Belgique (fabriqué par outils/vue3d). */
final class Data3D extends FileDl {
    static final String FILE = "belgique-3d.bin";

    Data3D() {
        super("https://github.com/famas47/launcher-208/releases/download/vue3d-donnees/", new String[]{FILE}, "vue3d-telechargement");
    }

    static File file(Context c) { return new File(dir(c), FILE); }

    static boolean available(Context c) {
        File f = file(c);
        return f.exists() && f.length() > 100000L;
    }
}
