package be.pa.launcher208;

/**
 * Début de la ligne bleue : il suit la voiture affichée, seulement vers l'avant (voir RouteLayer).
 * Logique pure, partagée par la carte et la vue 3D (qui l'appelle depuis son fil de dessin). L'état est remplacé d'un coup, jamais modifié.
 */
final class RouteCut {
    static final class State {
        final double[] lat, lon, cum;
        final int cutI;       // la ligne commence sur le segment cutI…
        final double cutT;    // … à cette fraction du segment
        State(double[] lat, double[] lon, double[] cum, int cutI, double cutT) {
            this.lat = lat; this.lon = lon; this.cum = cum; this.cutI = cutI; this.cutT = cutT;
        }
        double along() { return cum[cutI] + cutT * (cum[cutI + 1] - cum[cutI]); }
    }

    volatile State state;

    /** Nouvel itinéraire (ou aucun si r est null) : ligne entière, depuis le départ. */
    synchronized void set(Router.Route r) {
        state = r == null || r.lat.length < 2 ? null : new State(r.lat, r.lon, r.cum, 0, 0);
    }

    /** Distance (m) depuis le départ de l'itinéraire où commence la ligne, -1 sans itinéraire. */
    double cutAlong() {
        State s = state;
        return s == null ? -1 : s.along();
    }

    /**
     * Avance le début de la ligne jusqu'à la voiture affichée.
     * @param head cap de la voiture (°), NaN s'il n'est pas connu
     * @param hint segment de l'itinéraire où la navigation voit la voiture (pour ne pas chercher partout)
     * @return vrai si la ligne a changé
     */
    synchronized boolean cut(double lat, double lon, double head, int hint) {
        State s = state;
        if (s == null) return false;
        int n = s.lat.length;
        double kx = 111320.0 * Math.cos(Math.toRadians(lat)), ky = 110540.0;
        // depuis le début actuel (ou un peu avant la position de la navigation, si la carte était cachée)
        int from = Math.min(n - 2, Math.max(s.cutI, hint - 20));
        double lim = s.cum[from] + 700;
        int bestI = -1;
        double bestD = 30, bestT = 0;
        for (int i = from; i + 1 < n && s.cum[i] <= lim; i++) {
            double ax = (s.lon[i] - lon) * kx, ay = (s.lat[i] - lat) * ky;
            double bx = (s.lon[i + 1] - lon) * kx, by = (s.lat[i + 1] - lat) * ky;
            double sx = bx - ax, sy = by - ay, l2 = sx * sx + sy * sy;
            if (l2 < 1e-6) continue;
            // même sens que la voiture (sinon c'est l'autre côté d'un aller-retour)
            if (!Double.isNaN(head) && l2 > 4) {
                double segB = Math.toDegrees(Math.atan2(sx, sy));
                if (Math.abs(Glide.wrap(head - segB)) > 70) continue;
            }
            double t = Math.max(0, Math.min(1, -(ax * sx + ay * sy) / l2));
            double qx = ax + t * sx, qy = ay + t * sy, d = Math.sqrt(qx * qx + qy * qy);
            if (d < bestD - 0.5 || (d < bestD && bestI < 0)) { bestD = d; bestI = i; bestT = t; }
        }
        if (bestI < 0) return false;
        if (bestI < s.cutI || (bestI == s.cutI && bestT <= s.cutT)) return false; // jamais en arrière
        state = new State(s.lat, s.lon, s.cum, bestI, bestT);
        return true;
    }
}
