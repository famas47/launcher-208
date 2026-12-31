package be.pa.launcher208;

import java.util.Random;

/**
 * Dans quelle bande roule la voiture ?
 *
 * Un GPS d'autoradio se trompe de 2 à 5 mètres : plus qu'une bande (3 m). Mais son erreur change lentement (elle vient
 * des satellites et des immeubles). Sur une rue à une seule bande par sens, on sait où est la voiture : l'écart avec le
 * GPS donne donc son erreur du moment. En arrivant sur une route à plusieurs bandes, on retire cette erreur, et la bande
 * apparaît. On utilise aussi : le cap (en changeant de bande, la voiture roule un peu de travers par rapport à la route),
 * le fait qu'une voiture roule au milieu d'une bande et de son côté de la route, les flèches au sol et le prochain virage.
 *
 * Méthode : 400 hypothèses (position en largeur + erreur du GPS) sont suivies en même temps et notées à chaque position ;
 * les mauvaises disparaissent, les bonnes sont multipliées (filtre à particules). Aucun lien avec Android.
 */
final class LaneFilter {
    // Réglages trouvés sur le banc d'essai (outils/tests/Precision.java)
    private static final double GPS_SD = 1.1; // bruit rapide du GPS (m)
    private static final double BIAS_WALK = 0.12; // dérive de son erreur (m par racine de seconde)
    private static final double BIAS_START = 3; // erreur au départ (m)
    private static final double SIDE_WALK = 0.7; // écart de la voiture dans sa bande
    private static final double SIDE_HEAD = 0.9; // part du cap dans le changement de bande
    private static final double LANE_SD = 0.5; // tolérance autour du milieu de la bande (m)
    private static final double KEEP_1S = 0.35; // mémoire des mesures (elles se ressemblent d'une seconde à l'autre)
    private static final double NEXT_LANE = 0.8; // bande suivante, en partant de la droite
    private static final double CHANGE = 0.03; // changements de bande par seconde
    private static final double SWITCH = 0.12; // avantage demandé pour changer de bande
    private static final int N = 600;
    private final double[] p = new double[N], be = new double[N], bn = new double[N], w = new double[N];
    private final double[] p2 = new double[N], be2 = new double[N], bn2 = new double[N];
    private final Random rnd = new Random(208);
    private Lanes.Info info;
    private boolean init;
    private int shown;               // bande affichée, comptée depuis la droite
    private int want = -1, wantN;
    private double sure;
    /** Erreur moyenne du GPS estimée (m, est et nord) et son incertitude. */
    double biasE, biasN, biasSd = 4;

    /** Bande affichée (0 = la plus à gauche). */
    int lane() { return info == null ? 0 : Math.max(0, info.n - 1 - Math.min(shown, info.n - 1)); }

    /** Bande comptée depuis la droite (0 = la plus à droite) : reste la même quand une bande s'ajoute à gauche. */
    int fromRight() { return shown; }

    /** Confiance dans la bande affichée (0 à 1). */
    double sure() { return sure; }

    void reset() { init = false; info = null; shown = 0; want = -1; biasE = biasN = 0; biasSd = 4; sure = 0; }

    /** Le GPS a été perdu longtemps : son erreur a pu changer. */
    void forget() {
        for (int i = 0; i < N; i++) { be[i] += 2 * rnd.nextGaussian(); bn[i] += 2 * rnd.nextGaussian(); }
    }

    private void start(Lanes.Info in) {
        for (int i = 0; i < N; i++) {
            be[i] = BIAS_START * rnd.nextGaussian();
            bn[i] = BIAS_START * rnd.nextGaussian();
            w[i] = 1.0 / N;
        }
        init = true;
        enter(in, 0);
    }

    /** Répartition au départ sur une nouvelle route : selon le virage pris (turn > 0 à droite) et l'habitude de rouler à droite. */
    private void enter(Lanes.Info in, double turn) {
        for (int i = 0; i < N; i++) p[i] = in.center(pick(in, turn)) + 0.3 * rnd.nextGaussian();
        info = in;
        want = -1;
        shown = in.n == 1 ? 0 : turn < -40 && in.n > 1 ? in.n - 1 : 0;
        while (shown > 0 && in.bus(in.n - 1 - shown)) shown--;
        while (shown < in.n - 1 && in.bus(in.n - 1 - shown)) shown++;
        sure = in.n == 1 ? 1 : 0.5;
    }

    private int pick(Lanes.Info in, double turn) {
        double s = 0, u = rnd.nextDouble();
        double[] q = new double[in.n];
        for (int k = 0; k < in.n; k++) { q[k] = prior(in, k, turn); s += q[k]; }
        for (int k = 0; k < in.n; k++) { u -= q[k] / s; if (u <= 0) return k; }
        return in.n - 1;
    }

    /** Bande la plus naturelle en arrivant : à droite, sauf après un virage à gauche. */
    private static double prior(Lanes.Info in, int k, double turn) {
        if (in.bus(k)) return 0.03;
        int r = in.n - 1 - k;
        if (turn > 40) return r == 0 ? 1 : r == 1 ? 0.3 : 0.1;
        if (turn < -40) return k == 0 ? 0.8 : 0.6;
        return r == 0 ? 1 : r == 1 ? NEXT_LANE : NEXT_LANE * 0.45;
    }

    /**
     * Nouvelle position.
     * @param in      bandes à cet endroit
     * @param y       écart en largeur du GPS à la ligne de la carte (m, + = à droite)
     * @param head    direction de la route (°)
     * @param lat     vitesse de côté mesurée (m/s, + = vers la droite), NaN si inconnue
     * @param mps     vitesse
     * @param acc     précision annoncée (m), négative si inconnue
     * @param turned  virage pris depuis la dernière fois (° , + = à droite) ; 0 si la route continue
     * @param move    prochaine manœuvre connue au carrefour qui vient (Lanes.LEFT / THROUGH / RIGHT), 0 si inconnue
     * @param dist    distance jusqu'à ce carrefour (m)
     */
    void update(Lanes.Info in, double y, double head, double lat, double mps, double acc, double dt, double turned, int move, double dist) {
        if (Double.isNaN(y) || Double.isInfinite(y)) return;
        if (!init) start(in);
        dt = Math.max(0.05, Math.min(3, dt));
        if (Math.abs(turned) > 40) enter(in, turned);
        else if (!in.same(info)) change(in);
        info = in;
        double rx = Math.cos(Math.toRadians(head)), ry = -Math.sin(Math.toRadians(head)); // vers la droite
        double sg = GPS_SD + (acc > 8 ? (acc - 8) * 0.15 : 0);
        double sq = Math.sqrt(dt), sum = 0;
        double lo = in.shared ? in.off - 1.2 : in.leftEdge(), hi = in.shared ? in.off + 1.2 : in.rightEdge();
        double keep = Math.pow(KEEP_1S, dt), decay = Math.exp(-dt / 240);
        for (int i = 0; i < N; i++) {
            // la voiture se déplace un peu en largeur (davantage si le cap le montre) ; une fois de temps en temps, elle change de bande
            double d = Double.isNaN(lat) ? 0 : SIDE_HEAD * Math.max(-1.6, Math.min(1.6, lat)) * dt;
            p[i] += d + SIDE_WALK * sq * rnd.nextGaussian();
            if (in.n > 1 && mps > 2 && rnd.nextDouble() < CHANGE * dt) p[i] += (rnd.nextBoolean() ? 1 : -1) * in.lw * rnd.nextDouble();
            be[i] = be[i] * decay + BIAS_WALK * sq * rnd.nextGaussian();
            bn[i] = bn[i] * decay + BIAS_WALK * sq * rnd.nextGaussian();
            double z = (y - p[i] - be[i] * rx - bn[i] * ry) / sg, q = Math.exp(-0.5 * z * z) + 0.002;
            // au milieu d'une bande la plupart du temps
            int k = lane(in, p[i]);
            double c = (p[i] - in.center(k)) / LANE_SD;
            q *= keep + (1 - keep) * Math.exp(-0.5 * c * c);
            if (p[i] < lo) q *= Math.pow(0.02, dt);                    // du mauvais côté de la route
            else if (p[i] > hi) q *= Math.pow(0.03, dt);               // sur le trottoir
            if (in.bus(k)) q *= Math.pow(0.5, dt);
            if (in.n > 1 && move != 0 && dist < 130 && !in.allows(k, move)) q *= Math.pow(dist < 60 ? 0.35 : 0.65, dt);
            w[i] = w[i] * q + 1e-12;
            sum += w[i];
        }
        double n2 = 0, me = 0, mn = 0;
        for (int i = 0; i < N; i++) { w[i] /= sum; n2 += w[i] * w[i]; me += w[i] * be[i]; mn += w[i] * bn[i]; }
        double sd = 0;
        for (int i = 0; i < N; i++) sd += w[i] * ((be[i] - me) * (be[i] - me) + (bn[i] - mn) * (bn[i] - mn));
        biasE = me;
        biasN = mn;
        biasSd = Math.sqrt(sd / 2);
        decide(in, dt);
        if (1 / n2 < N * 0.6) resample();
    }

    /** La route change (une bande s'ajoute ou disparaît) : le bord droit reste le repère. */
    private void change(Lanes.Info in) {
        if (info == null) { enter(in, 0); return; }
        double d = in.rightEdge() - info.rightEdge();
        boolean wide = info.n == 1 && in.n > 1;
        for (int i = 0; i < N; i++) {
            p[i] += d;
            if (in.shared || info.shared) p[i] = in.center(pick(in, 0)) + 0.3 * rnd.nextGaussian();
            else if (wide && rnd.nextDouble() < 0.5) p[i] = in.center(pick(in, 0)) + 0.3 * rnd.nextGaussian();
        }
        shown = Math.min(shown, in.n - 1);
        while (shown < in.n - 1 && in.bus(in.n - 1 - shown)) shown++;
        want = -1;
    }

    private static int lane(Lanes.Info in, double p) {
        if (in.n == 1) return 0;
        return Math.max(0, Math.min(in.n - 1, (int) Math.round((p - in.center(0)) / in.lw)));
    }

    private void decide(Lanes.Info in, double dt) {
        double[] m = new double[in.n];
        for (int i = 0; i < N; i++) m[lane(in, p[i])] += w[i];
        int cur = in.n - 1 - Math.min(shown, in.n - 1), b = 0;
        for (int k = 1; k < in.n; k++) if (m[k] > m[b]) b = k;
        // changer la bande affichée seulement si c'est net, ou si ça se confirme
        if (b != cur && m[b] > m[cur] + SWITCH) {
            wantN = want == b ? wantN + 1 : 1;
            want = b;
            if (m[b] > 0.72 || wantN >= 2) { cur = b; want = -1; }
        } else want = -1;
        shown = in.n - 1 - cur;
        sure = m[cur];
    }

    private void resample() {
        double u = rnd.nextDouble() / N, c = w[0];
        int j = 0;
        for (int i = 0; i < N; i++) {
            while (c < u && j < N - 1) c += w[++j];
            p2[i] = p[j] + 0.06 * rnd.nextGaussian();
            be2[i] = be[j] + 0.06 * rnd.nextGaussian();
            bn2[i] = bn[j] + 0.06 * rnd.nextGaussian();
            u += 1.0 / N;
        }
        System.arraycopy(p2, 0, p, 0, N);
        System.arraycopy(be2, 0, be, 0, N);
        System.arraycopy(bn2, 0, bn, 0, N);
        java.util.Arrays.fill(w, 1.0 / N);
    }
}
