package be.pa.launcher208;

/**
 * Saut du GPS (reflet sur un immeuble, puce qui se trompe) : position à plus de 60 m de la précédente,
 * qu'il faudrait rejoindre à plus de 250 km/h (ou bien plus vite que la vitesse annoncée). Elle est
 * écartée, sauf si trois positions de suite sont d'accord entre elles : c'est alors l'ancienne qui
 * était fausse. Une position très imprécise juste après une bonne est écartée aussi.
 *
 * Java pur (aucune dépendance Android) : vérifié aussi sur ordinateur (outils/tests/Fuzz.java).
 */
final class JumpFilter {
    static final double MIN_JUMP_M = 60;      // plus petit écart considéré comme un saut
    static final double MIN_VMAX = 70;        // m/s (250 km/h) : plus vite, c'est impossible en voiture
    static final double BAD_ACC_M = 150;      // précision annoncée trop mauvaise...
    static final double BAD_ACC_MS = 10000;   // ...juste après une bonne position (10 s)
    static final int AGREE = 3;               // positions d'accord entre elles pour accepter un vrai déplacement

    private double goodLat = Double.NaN, goodLon, goodMono;
    private int run;
    private double jLat, jLon, jMono;

    /**
     * Vrai si la position doit être écartée. mono : horloge en ms ; acc : précision annoncée en mètres
     * (NaN si inconnue) ; mps : vitesse annoncée (NaN si inconnue).
     */
    synchronized boolean reject(double mono, double la, double lo, double acc, double mps) {
        if (Double.isNaN(mono) || Double.isNaN(la) || Double.isNaN(lo)) return true;
        boolean jump = false;
        if (!Double.isNaN(goodLat)) {
            if (acc > BAD_ACC_M && mono - goodMono < BAD_ACC_MS) return true;
            double dt = Math.max(0.2, (mono - goodMono) / 1000.0);
            double d = dist(goodLat, goodLon, la, lo);
            double v = mps >= 0 && mps <= 100 ? mps : 0;
            double vmax = Math.max(MIN_VMAX, v * 1.5 + 25);
            jump = d > MIN_JUMP_M && d / dt > vmax;
        }
        if (jump) {
            // d'accord avec le saut précédent ? (même endroit, ou trajet possible entre les deux)
            boolean agree = run > 0 && dist(jLat, jLon, la, lo) / Math.max(0.2, (mono - jMono) / 1000.0) < MIN_VMAX;
            run = agree ? run + 1 : 1;
            jLat = la;
            jLon = lo;
            jMono = mono;
            if (run < AGREE) return true;
        }
        run = 0;
        goodLat = la;
        goodLon = lo;
        goodMono = mono;
        return false;
    }

    /** Oublie la dernière bonne position. */
    synchronized void reset() {
        goodLat = Double.NaN;
        run = 0;
    }

    static double dist(double la1, double lo1, double la2, double lo2) {
        double kx = 111320.0 * Math.cos(Math.toRadians((la1 + la2) / 2)), ky = 110540.0;
        double dx = (lo2 - lo1) * kx, dy = (la2 - la1) * ky;
        return Math.sqrt(dx * dx + dy * dy);
    }
}
