package be.pa.launcher208;

/**
 * Mouvement de la voiture affichée sur la carte, image par image, entre deux positions GPS.
 *
 * Le GPS ne donne qu'une position par seconde (parfois plus). Entre deux positions, la voiture affichée roule
 * comme une vraie : elle avance le long de la route (adoucie : pas d'angle), à la vitesse mesurée, en continuant
 * l'accélération ou le freinage en cours. Quand une nouvelle position montre que la prévision était un peu
 * fausse, l'écart est rattrapé en douceur : position, vitesse ET accélération changent toujours de façon continue
 * (jamais d'à-coup), et la voiture ne recule jamais. À l'arrêt, elle reste immobile malgré le « bougé » du GPS.
 *
 * L'état affiché est : une distance s le long de la route, plus un petit décalage (ox, oy) qui s'efface, plus un
 * cap. Aucun lien avec Android : la logique est vérifiée par les tests sur ordinateur (Fuzz, Mouvement).
 * Appelé par le fil de l'écran (positions) et le fil de dessin (images) : toutes les méthodes sont synchronisées.
 */
final class Glide {
    /** Vitesse de rattrapage (1/s) : le long de la route (selon l'écart à rattraper), de côté, et pour le cap. */
    static final double W_POS = 2.2, W_MIN = 2.0, W_SIDE = 2.8, W_HEAD = 3.0;
    /** Au-delà de ce délai sans nouvelle position, la voiture s'arrête (route devant inconnue)… */
    static final double MAX_AGE = 2.0;
    /**
     * … sauf si la route devant elle est connue (GPS perdu dans un tunnel, sous un pont) : elle continue le
     * long de cette route, à sa vitesse pendant TUNNEL_FULL secondes, puis de plus en plus lentement, au plus
     * TUNNEL_MAX secondes et jamais au-delà de la route connue. Le GPS retrouvé, elle rejoint doucement sa
     * vraie position ; si elle était allée trop loin (bouchon dans le tunnel), elle y revient d'un coup.
     */
    static final double TUNNEL_FULL = 8, TUNNEL_TAU = 15, TUNNEL_MAX = 45, TUNNEL_MIN_MPS = 4, TUNNEL_MIN_PATH = 40;
    /**
     * GPS retrouvé alors que la voiture affichée est plus loin que la vraie (bouchon dans le tunnel) : au-delà
     * de cet écart (m), elle est remise d'un coup à la bonne place plutôt que d'attendre la vraie voiture.
     */
    static final double REWIND_M = 20;
    /** Sans navigation, la voiture sans GPS s'arrête là où la route tourne de plus que ça (carrefour probable). */
    static final double CORNER_DEG = 45, CORNER_M = 30;
    /** En dessous (m/s), la voiture est considérée à l'arrêt. */
    static final double STOP_MPS = 0.7;
    /** En dessous (m/s), le cap du GPS n'est pas fiable : on garde le cap affiché. */
    static final double HEAD_MPS = 1.5;
    /** À l'arrêt, une position plus loin que ça (m) déplace quand même la voiture. */
    static final double HOLD_M = 12;
    /** Part de chaque nouvelle position GPS gardée (le reste vient de la prévision), pour une position par seconde. */
    static final double ALPHA = 0.35, ALPHA_MEASURED = 0.18, ALPHA_SIDE = 0.5, BETA = 0.1, GAMMA = 0.5;
    /** Au-delà de cet écart (m) entre la prévision et la mesure, la mesure compte de plus en plus. */
    static final double GATE_M = 5;
    /** Accélération (m/s²) : la plus forte crue, la durée (s) pendant laquelle elle continue, le freinage d'arrêt. */
    static final double A_MAX = 3.5, A_AGE = 1.1, A_STOP = 2.2;
    /**
     * Le mouvement prévu après une position : l'accélération (ou le freinage) en cours s'éteint en A_TAU secondes ;
     * dans un virage connu, la voiture ne va pas plus vite qu'une vraie voiture (V_LAT : accélération de côté, V_DEC :
     * freinage avant le virage). Calculé une fois par position, tous les STEP secondes.
     */
    static final double A_TAU = 1.5, B_TAU = 2.2, V_LAT = 3.0, V_DEC = 1.9, STEP = 0.1;
    /** Route adoucie : un point par mètre, moyenne sur ± 2 x SMOOTH m ; longueur gardée derrière la voiture. */
    private static final int SMOOTH = 5, BEHIND = 60, MAX_LEN = 900;

    // Repère local en mètres autour d'une origine : x vers l'est, y vers le nord.
    private double lat0 = Double.NaN, lon0, kx = 1, ky = 110540.0;

    // Dernière position reçue
    private boolean hasFix;
    private double fixMs, prevV, prevVMs = Double.NaN;
    private double fv, fa;             // vitesse (m/s) et accélération (m/s²) mesurées
    private double s0;                 // la position estimée au moment de la mesure, le long de la route
    private double turn;               // sans route connue : virage en cours (rad/m), d'après le cap du GPS
    private double lastBearing = Double.NaN, lastBearingMs;
    private double[] px, py, cum;      // route devant la voiture telle que reçue (null si inconnue)
    private boolean holding;           // à l'arrêt
    private boolean tunnelOk;          // si le GPS se tait, la voiture peut continuer le long de la route
    private double pathLeft;           // longueur de route connue devant la position estimée (m)

    // Route suivie : ligne brute (avec un bout derrière la voiture), puis la même adoucie, un point par mètre
    private double[] hx, hy;           // route reçue derrière la voiture (ou null)
    private double[] rx, ry;           // brute (null si la route est inconnue : arc de cercle)
    private double[] qx, qy, qc;       // adoucie, et distance depuis son début
    private int pre;                   // points ajoutés avant le début de la ligne brute
    private double[] qv;               // vitesse possible à chaque mètre (virages), ou null
    private double lagS;               // retard connu du GPS (s) : la position a déjà cet âge en arrivant
    private double given;              // position reçue : distance depuis le début de la route donnée (m)
    private boolean hard;
    private double gate = Double.NaN;  // carrefour où la voiture peut tourner : ne pas le dépasser en freinant
    private final double[] ts = new double[(int) ((TUNNEL_MAX + 6) / STEP) + 2], tv = new double[ts.length]; // mouvement prévu

    // Ce qui est affiché
    private boolean init;
    private double lastMs;
    private double s, v, a;            // distance le long de la route adoucie, vitesse, accélération
    private double ox, oy, ovx, ovy, oax, oay; // décalage par rapport à la route (m, m/s, m/s²), qui s'efface
    private double w = W_POS, wo = W_SIDE;
    private double x, y, vx, vy, ax, ay; // position, vitesse et accélération affichées (d'après ce qui précède)
    private double h, hv;              // cap affiché (degrés, 0 = nord, sens horaire) et vitesse de rotation (°/s)

    private final double[] tmp = new double[4], ref = new double[3], e3 = new double[3];

    synchronized boolean ready() { return init; }

    synchronized double lat() { return lat0 + y / ky; }

    synchronized double lon() { return lon0 + x / kx; }

    synchronized double heading() { return h; }

    /** Moment (ms) de la position affichée. */
    synchronized double time() { return lastMs; }

    /** Vitesse affichée (m/s). */
    synchronized double speed() { return Math.sqrt(vx * vx + vy * vy); }

    synchronized double x() { return x; }

    synchronized double y() { return y; }

    synchronized boolean holding() { return holding; }

    /** Position, cap, vitesse et moment affichés, pris ensemble : lat, lon, cap, m/s, ms. */
    synchronized boolean read(double[] out) {
        if (!init) return false;
        out[0] = lat(); out[1] = lon(); out[2] = h; out[3] = speed(); out[4] = lastMs;
        return true;
    }

    /** Coordonnées locales (m) d'un point, dans le repère de ce mouvement. */
    synchronized double toX(double lon) { return (lon - lon0) * kx; }

    synchronized double toY(double lat) { return (lat - lat0) * ky; }

    /** Nouveau repère centré ici ; ce qui est affiché reste exactement au même endroit. */
    private void origin(double lat, double lon) {
        double olat = lat0, olon = lon0, okx = kx;
        lat0 = lat;
        lon0 = lon;
        kx = 111320.0 * Math.cos(Math.toRadians(lat));
        if (Double.isNaN(olat)) return;
        double fx = kx / okx, dx = (olon - lon0) * kx, dy = (olat - lat0) * ky;
        x = x * fx + dx;
        y += dy;
        for (double[] q : new double[][]{rx, qx}) if (q != null) for (int i = 0; i < q.length; i++) q[i] = q[i] * fx + dx;
        for (double[] q : new double[][]{ry, qy}) if (q != null) for (int i = 0; i < q.length; i++) q[i] += dy;
    }

    /**
     * Nouvelle position GPS.
     * @param ms        moment de la mesure (ms, même horloge que {@link #step})
     * @param mps       vitesse (m/s)
     * @param measured  vrai si la vitesse est mesurée par la puce GPS (précise) ; faux si elle est calculée
     *                  à partir des positions (imprécise) : elle est alors estimée ici, plus finement
     * @param bearing   cap du GPS (degrés), utilisé seulement si bearingOk et sans route connue
     * @param pathLat   route devant la voiture, en commençant par la position reçue (collée à la route), ou null
     */
    void onFix(double ms, double lat, double lon, double mps, boolean measured, double bearing, boolean bearingOk,
               double[] pathLat, double[] pathLon) {
        onFix(ms, lat, lon, mps, measured, bearing, bearingOk, pathLat, pathLon, false);
    }

    /**
     * @param onRoute vrai si la route devant est l'itinéraire de la navigation (la voiture va vraiment par là) ;
     *                faux si c'est seulement la route la plus droite devant elle (elle peut tourner au carrefour)
     */
    void onFix(double ms, double lat, double lon, double mps, boolean measured, double bearing, boolean bearingOk,
               double[] pathLat, double[] pathLon, boolean onRoute) {
        onFix(ms, lat, lon, mps, measured, bearing, bearingOk, pathLat, pathLon, onRoute, 0, 0, Double.NaN, Double.NaN);
    }

    /**
     * @param start  la route donnée commence derrière la voiture : la position reçue est à cette distance de son début (m)
     * @param lag    retard connu du GPS (s) : ms est le moment de la mesure, déjà passé de cette durée
     * @param accel  accélération estimée (m/s²), NaN pour la calculer ici
     * @param gateM  distance (m) jusqu'au prochain carrefour si l'on ne sait pas où ira la voiture, sinon NaN ;
     *               négative : la route finit à ce carrefour, la voiture n'ira pas plus loin tout droit
     */
    synchronized void onFix(double ms, double lat, double lon, double mps, boolean measured, double bearing, boolean bearingOk,
                            double[] pathLat, double[] pathLon, boolean onRoute, double start, double lag, double accel, double gateM) {
        if (!ok(ms) || !ok(lat) || !ok(lon)) return;
        mps = ok(mps) ? Math.max(0, Math.min(90, mps)) : 0;
        if (!ok(bearing)) { bearing = 0; bearingOk = false; }
        if (Double.isNaN(lat0) || Math.abs(lat - lat0) > 0.05 || Math.abs(lon - lon0) > 0.07) origin(lat, lon);
        double mx = (lon - lon0) * kx, my = (lat - lat0) * ky;
        double dtFix = (ms - fixMs) / 1000.0;
        boolean first = !init;
        boolean wasEstimating = hasFix && tunnelOk && dtFix > maxAge(); // la voiture avançait seule (tunnel)

        // 1. Où la voiture devrait être à ce moment, d'après les positions précédentes
        boolean pred = hasFix && dtFix > 0.02 && dtFix < 3 && qx != null;
        double prx = 0, pry = 0, pdx = 0, pdy = 1, prs = 0;
        if (pred) {
            prs = s0;
            if (holding) prs += 0.5 * Math.max(0, mps) * Math.min(dtFix, 1); // vient de redémarrer
            else { refAt(dtFix); prs = ref[0]; }
            at(prs, tmp);
            prx = tmp[0]; pry = tmp[1]; pdx = tmp[2]; pdy = tmp[3];
        }

        // 2. Vitesse et accélération
        double nv = Math.max(0, mps);
        if (!measured && pred && !holding && nv >= STOP_MPS) {
            // vitesse calculée par le suivi GPS (bruitée) : moyenne glissante, corrigée par l'avance réelle
            double r = clamp((mx - prx) * pdx + (my - pry) * pdy, 25);
            nv = Math.max(STOP_MPS, Math.min(90, fv + GAMMA * (nv - fv) + BETA * r / Math.max(0.2, dtFix)));
        }
        double dv = (ms - prevVMs) / 1000.0;
        if (ok(prevVMs) && dv > 0.05 && dv < 2.5) {
            double g = 1 - Math.pow(measured ? 0.28 : 0.6, dv);
            fa += g * (clamp((nv - prevV) / dv, A_MAX) - fa);
        } else if (!(dv > 0) || dv >= 2.5) fa = 0;
        prevV = nv;
        prevVMs = ms;
        if (ok(accel)) fa = clamp(accel, A_MAX);
        if (nv < STOP_MPS) fa = Math.max(0, ok(accel) ? fa : 0);
        fv = nv;
        fixMs = ms;
        hasFix = true;
        lagS = ok(lag) ? Math.max(0, Math.min(4, lag)) : 0;
        given = ok(start) ? Math.max(0, start) : 0;
        gate = Double.NaN;

        // 3. La route devant, si elle est connue
        px = py = cum = null;
        qv = null;
        if (pathLat != null && pathLon != null && pathLat.length >= 2 && pathLat.length == pathLon.length) readPath(pathLat, pathLon);
        if (px != null) { mx = px[0]; my = py[0]; } // la route commence à la position reçue, collée à la route

        double off = pred ? Math.hypot(mx - prx, my - pry) : 0;
        boolean wasHolding = holding;
        if (qx != null) at(s, tmp);
        double wasX = tmp[0], wasY = tmp[1], wasTx = tmp[2], wasTy = tmp[3]; // point de la route où est la voiture affichée
        double ds = s - (qx == null ? 0 : pred ? prs : s0); // avance de l'affichage sur la prévision, avant de changer de route
        // 4. Position : un GPS se trompe de quelques mètres à chaque point. On garde une partie de la
        //    prévision (qui utilise la vitesse, bien plus régulière) : la voiture avance sans à-coups.
        double k = 1 - Math.pow(1 - (measured ? ALPHA_MEASURED : ALPHA), Math.min(2, Math.max(0, dtFix)));
        // prévision nettement fausse (virage pas pris, GPS qui se corrige) : on croit davantage la mesure
        k = Math.max(k, Math.min(0.8, (off - GATE_M) / 14));
        if (first && !init) {
            init = true;
            h = bearingOk ? norm(bearing) : 0;
            lastMs = ms;
            holding = fv < STOP_MPS;
            newLine(mx, my, bearing, bearingOk, true);
            place(s0);
        } else if (fv < STOP_MPS) {
            // À l'arrêt : on reste où on s'est arrêté, sauf si le GPS indique clairement un autre endroit
            if (!holding) {
                holding = true;
                if (px == null && pred && off < 25) s0 = prs + k * ((mx - prx) * pdx + (my - pry) * pdy);
                else newLine(mx, my, bearing, false, false);
            } else {
                at(s0, tmp);
                if (Math.hypot(mx - tmp[0], my - tmp[1]) > HOLD_M) newLine(mx, my, bearing, false, false);
            }
        } else {
            holding = false;
            if (px != null) {
                newPath();
                limits();
                if (pred && off < 25) {
                    double sp = project(prx, pry, s0, 60);
                    if (ok(sp)) s0 = sp + (wasHolding ? Math.max(k, 0.3) : k) * (s0 - sp);
                }
            } else {
                double fx = mx, fy = my;
                if (pred && off < 25) {
                    double kl = 1 - Math.pow(1 - ALPHA_SIDE, Math.min(2, dtFix));
                    double ex = mx - prx, ey = my - pry, al = ex * pdx + ey * pdy, cr = -ex * pdy + ey * pdx;
                    fx = prx + k * al * pdx - kl * cr * pdy;
                    fy = pry + k * al * pdy + kl * cr * pdx;
                }
                newLine(fx, fy, bearing, bearingOk && fv >= HEAD_MPS, false);
            }
        }

        // 5. Ce qui est affiché ne bouge pas : même position, vitesse et accélération, exprimées sur la nouvelle route
        rebase(s0 + (Math.abs(ds) < 60 ? ds : 0), wasX, wasY, wasTx, wasTy);
        if (holding) {
            // s'arrêter là où la voiture affichée peut s'arrêter normalement, jamais en marche arrière
            double min = s + v * v / (2 * A_STOP);
            if (s0 < min) s0 = min;
        }

        // sans navigation, on ne sait pas si la voiture tournera au prochain carrefour : sans GPS, elle
        // n'avance que jusqu'au premier vrai virage de la route
        if (cum != null && ok(gateM) && gateM != 0) { gate = s0 + Math.abs(gateM); hard = gateM < 0; }
        pathLeft = cum == null ? 0 : onRoute ? Math.max(0, qc[qc.length - 1] - 2 * SMOOTH - s0) : straightFrom(0);
        tunnelOk = !holding && fv >= TUNNEL_MIN_MPS && pathLeft >= TUNNEL_MIN_PATH;

        // 6. Grand écart : pas d'animation (GPS retrouvé loin d'ici, ou sortie de tunnel avec trop d'avance)
        at(s0, tmp);
        double gx = x - tmp[0], gy = y - tmp[1], ahead = gx * tmp[2] + gy * tmp[3];
        if (Math.hypot(gx, gy) > 150 || (wasEstimating && ahead > REWIND_M)) {
            boolean far = Math.hypot(gx, gy) > 150;
            place(s0);
            v = fv;
            if (far && fv >= HEAD_MPS) { h = norm(headAt(s0)); hv = 0; }
        }
        plan();
        // rattrapage d'autant plus doux que l'écart est grand
        refAt((lastMs - fixMs) / 1000.0);
        double gap = Math.abs(s - ref[0]);
        w = Math.max(W_MIN, Math.min(W_POS, Math.sqrt(25 / Math.max(0.1, gap))));
        wo = Math.max(W_MIN, Math.min(W_SIDE, Math.sqrt(25 / Math.max(0.1, Math.hypot(ox, oy)))));
        show();
    }

    private static boolean ok(double d) { return !Double.isNaN(d) && !Double.isInfinite(d); }

    private static double clamp(double d, double m) { return Math.max(-m, Math.min(m, d)); }

    /** Pose la voiture affichée exactement sur la route, à l'arrêt. */
    private void place(double at) {
        s = at;
        v = a = 0;
        ox = oy = ovx = ovy = oax = oay = 0;
        at(s, tmp);
        x = tmp[0];
        y = tmp[1];
        vx = vy = ax = ay = 0;
    }

    private void readPath(double[] la, double[] lo) {
        int n = la.length, m = 0;
        double[] ax = new double[n], ay = new double[n], c = new double[n];
        for (int i = 0; i < n; i++) {
            double qx = (lo[i] - lon0) * kx, qy = (la[i] - lat0) * ky;
            if (!ok(qx) || !ok(qy) || Math.abs(qx) > 1e5 || Math.abs(qy) > 1e5) return;
            double d = m == 0 ? 0 : Math.hypot(qx - ax[m - 1], qy - ay[m - 1]);
            if (m > 0 && d < 0.05) continue; // point en double
            ax[m] = qx;
            ay[m] = qy;
            c[m] = m == 0 ? 0 : c[m - 1] + d;
            m++;
            if (c[m - 1] > MAX_LEN) break;
        }
        if (m < 2 || c[m - 1] < 0.5) return;
        if (given > 0.5 && given < c[m - 1] - 0.5) {
            // la position reçue est au milieu : on garde ce qui est derrière à part
            int i = 1;
            while (i < m - 1 && c[i] < given) i++;
            double t = (given - c[i - 1]) / (c[i] - c[i - 1]), bx = ax[i - 1] + t * (ax[i] - ax[i - 1]), by = ay[i - 1] + t * (ay[i] - ay[i - 1]);
            hx = java.util.Arrays.copyOf(ax, i);
            hy = java.util.Arrays.copyOf(ay, i);
            int k = m - i + 1;
            px = new double[k];
            py = new double[k];
            cum = new double[k];
            px[0] = bx;
            py[0] = by;
            for (int j = 1; j < k; j++) {
                px[j] = ax[i + j - 1];
                py[j] = ay[i + j - 1];
                cum[j] = cum[j - 1] + Math.max(1e-3, Math.hypot(px[j] - px[j - 1], py[j] - py[j - 1]));
            }
            return;
        }
        hx = hy = null;
        px = java.util.Arrays.copyOf(ax, m);
        py = java.util.Arrays.copyOf(ay, m);
        cum = java.util.Arrays.copyOf(c, m);
    }

    /**
     * La voiture suit la route reçue (px, py). On garde derrière elle la route déjà suivie, si la nouvelle en est
     * la suite : la ligne reste la même d'une position à l'autre, et la voiture affichée ne change pas de trajectoire.
     */
    private void newPath() {
        if (hx != null) { // l'appli donne aussi la route derrière la voiture
            int k = hx.length;
            rx = java.util.Arrays.copyOf(hx, k + px.length);
            ry = java.util.Arrays.copyOf(hy, k + py.length);
            System.arraycopy(px, 0, rx, k, px.length);
            System.arraycopy(py, 0, ry, k, py.length);
            double back = 0;
            for (int i = 1; i <= k; i++) back += Math.hypot(rx[i] - rx[i - 1], ry[i] - ry[i - 1]);
            smooth(back);
            return;
        }
        double dx = px[1] - px[0], dy = py[1] - py[0];
        int cut = -1;
        double cxx = 0, cyy = 0;
        if (rx != null) {
            double best = 2.0;
            for (int i = 1; i < rx.length; i++) {
                double sx = rx[i] - rx[i - 1], sy = ry[i] - ry[i - 1], l2 = sx * sx + sy * sy;
                if (l2 < 1e-9 || sx * dx + sy * dy < 0) continue; // sens opposé
                double t = Math.max(0, Math.min(1, ((px[0] - rx[i - 1]) * sx + (py[0] - ry[i - 1]) * sy) / l2));
                double qx = rx[i - 1] + t * sx, qy = ry[i - 1] + t * sy, d = Math.hypot(qx - px[0], qy - py[0]);
                if (d < best) { best = d; cut = i; cxx = qx; cyy = qy; }
            }
            // la nouvelle route commence avant l'ancienne : rien à garder (sinon la ligne se replierait)
            if (cut == 1 && (px[0] - rx[0]) * dx + (py[0] - ry[0]) * dy < 0) cut = -1;
        }
        int from = cut, keep = 0;
        double back = 0;
        if (cut > 0) {
            back = Math.hypot(cxx - rx[cut - 1], cyy - ry[cut - 1]);
            from = cut - 1;
            while (from > 0 && back < BEHIND) { back += Math.hypot(rx[from] - rx[from - 1], ry[from] - ry[from - 1]); from--; }
            keep = cut - from;
        }
        double[] nx = new double[keep + px.length], ny = new double[nx.length];
        if (keep > 0) { System.arraycopy(rx, from, nx, 0, keep); System.arraycopy(ry, from, ny, 0, keep); }
        System.arraycopy(px, 0, nx, keep, px.length);
        System.arraycopy(py, 0, ny, keep, px.length);
        rx = nx;
        ry = ny;
        smooth(back);
    }

    /** Ligne brute rx, ry -> ligne adoucie, un point par mètre ; s0 = la position reçue (à « start » m du début). */
    private void smooth(double start) {
        int n = rx.length;
        double len = 0;
        for (int i = 1; i < n; i++) len += Math.hypot(rx[i] - rx[i - 1], ry[i] - ry[i - 1]);
        // la ligne est prolongée tout droit aux deux bouts
        pre = Math.max(0, (int) Math.ceil(BEHIND - start)) + 2 * SMOOTH;
        int m = pre + (int) Math.ceil(len) + 4 * SMOOTH;
        double[] ux = new double[m], uy = new double[m];
        int i = 1;
        double c0 = 0, seg = Math.hypot(rx[1] - rx[0], ry[1] - ry[0]);
        for (int j = 0; j < m; j++) {
            double r = j - pre;
            while (i < n - 1 && c0 + seg < r) { c0 += seg; i++; seg = Math.hypot(rx[i] - rx[i - 1], ry[i] - ry[i - 1]); }
            double t = seg < 1e-9 ? 0 : (r - c0) / seg;
            ux[j] = rx[i - 1] + t * (rx[i] - rx[i - 1]);
            uy[j] = ry[i - 1] + t * (ry[i] - ry[i - 1]);
        }
        ux = box(box(ux));
        uy = box(box(uy));
        setLine(ux, uy);
        s0 = arc(pre + start - 2 * SMOOTH);
    }

    /** Moyenne glissante sur 2 x SMOOTH + 1 points (le résultat est plus court de SMOOTH points à chaque bout). */
    private static double[] box(double[] u) {
        int k = 2 * SMOOTH + 1, n = u.length - k + 1;
        double[] r = new double[n];
        double sum = 0;
        for (int i = 0; i < k; i++) sum += u[i];
        for (int i = 0; i < n; i++) {
            r[i] = sum / k;
            if (i + 1 < n) sum += u[i + k] - u[i];
        }
        return r;
    }

    private void setLine(double[] lx, double[] ly) {
        double[] c = new double[lx.length];
        for (int i = 1; i < c.length; i++) c[i] = c[i - 1] + Math.max(1e-6, Math.hypot(lx[i] - lx[i - 1], ly[i] - ly[i - 1]));
        qx = lx;
        qy = ly;
        qc = c;
    }

    /** Distance le long de la ligne adoucie du point numéro « index » (fractionnaire). */
    private double arc(double index) {
        int i = (int) Math.max(0, Math.min(qc.length - 2, Math.floor(index)));
        return qc[i] + (index - i) * (qc[i + 1] - qc[i]);
    }

    /** Route inconnue : un arc de cercle par ce point, dans la direction du GPS, qui continue le virage en cours. */
    private void newLine(double fx, double fy, double bearing, boolean useBearing, boolean start) {
        double dir;
        if (start) dir = Math.toRadians(h);
        else if (useBearing) dir = Math.toRadians(bearing);
        else if (qx != null) dir = Math.toRadians(headAt(Math.max(s, s0)));
        else dir = Math.toRadians(h);
        double kap = 0, dt = (fixMs - lastBearingMs) / 1000.0;
        if (useBearing) {
            if (ok(lastBearing) && dt > 0.05 && dt < 2.5) {
                double c = clamp(Math.toRadians(wrap(bearing - lastBearing)) / (Math.max(2, fv) * dt), 0.12);
                double g = 1 - Math.pow(0.35, dt);
                turn += g * (c - turn);
            } else turn = 0;
            lastBearing = bearing;
            lastBearingMs = fixMs;
            kap = turn;
        } else { turn = 0; lastBearing = Double.NaN; }
        rx = ry = null;
        int n = BEHIND + 90;
        double[] lx = new double[n + 1], ly = new double[n + 1];
        lx[BEHIND] = fx;
        ly[BEHIND] = fy;
        double fade = Math.max(8, fv * 1.6); // le virage ne dure pas éternellement
        double d = dir;
        for (int i = BEHIND; i < n; i++) {
            double kk = kap * Math.exp(-(i - BEHIND) / fade);
            lx[i + 1] = lx[i] + Math.sin(d + kk / 2);
            ly[i + 1] = ly[i] + Math.cos(d + kk / 2);
            d += kk;
        }
        d = dir;
        for (int i = BEHIND; i > 0; i--) {
            double kk = kap * Math.exp(-(BEHIND - i) / fade);
            lx[i - 1] = lx[i] - Math.sin(d - kk / 2);
            ly[i - 1] = ly[i] - Math.cos(d - kk / 2);
            d -= kk;
        }
        setLine(lx, ly);
        s0 = qc[BEHIND];
    }

    /** La ligne vient de changer : retrouve s et le décalage pour que rien ne bouge à l'écran. */
    private void rebase(double guess, double wasX, double wasY, double wasTx, double wasTy) {
        double sp = Double.NaN;
        boolean same = false;
        {
            // la même route (ou sa suite) passe exactement où était la voiture : elle y garde sa place
            double q = project(wasX, wasY, guess, 5);
            if (!ok(q) || far(q, wasX, wasY)) q = project(wasX, wasY, guess, 25);
            if (ok(q)) {
                at(q, tmp);
                if (Math.hypot(tmp[0] - wasX, tmp[1] - wasY) < 0.7 && tmp[2] * wasTx + tmp[3] * wasTy > 0.8) { sp = q; same = true; }
            }
        }
        if (!ok(sp)) sp = project(x, y, guess, 80);
        if (!ok(sp)) sp = Math.max(0, Math.min(qc[qc.length - 1], guess));
        // vitesse et accélération affichées : la part le long de la route, et le reste (de côté) dans le décalage
        double bx = bend(sp, 0), by = bend(sp, 1);
        at(sp, tmp);
        s = sp;
        if (!same) {
            v = Math.max(0, vx * tmp[2] + vy * tmp[3]);
            a = clamp(ax * tmp[2] + ay * tmp[3], 12);
        }
        ox = x - tmp[0];
        oy = y - tmp[1];
        ovx = vx - v * tmp[2];
        ovy = vy - v * tmp[3];
        oax = clamp(ax - a * tmp[2] - v * v * bx, 15);
        oay = clamp(ay - a * tmp[3] - v * v * by, 15);
    }

    private boolean far(double d, double px, double py) {
        at(d, tmp);
        return Math.hypot(tmp[0] - px, tmp[1] - py) > 0.7;
    }

    /** Courbure de la route adoucie à la distance d (composante x ou y), en 1/m. */
    private double bend(double d, int axis) {
        at(d - 0.5, tmp);
        double t0 = tmp[2 + axis];
        at(d + 0.5, tmp);
        return tmp[2 + axis] - t0;
    }


    /**
     * Distance (m) le long de la route prévue, depuis s, jusqu'au premier vrai virage : la route tourne de plus
     * de CORNER_DEG sur moins de CORNER_M mètres (carrefour, angle de rue). Les longues courbes douces (tunnel,
     * autoroute) ne l'arrêtent pas.
     */
    private double straightFrom(double s) {
        int n = cum.length;
        int i = 1;
        while (i < n - 1 && cum[i] <= s) i++;
        // caps des segments rencontrés (et où ils commencent), pour comparer avec celui d'il y a CORNER_M mètres
        double[] hs = new double[n], at = new double[n];
        int m = 0;
        for (int k = i; k < n; k++) {
            if (cum[k] - cum[k - 1] < 1) continue; // points presque confondus : pas de direction fiable
            double hk = Math.toDegrees(Math.atan2(px[k] - px[k - 1], py[k] - py[k - 1]));
            double start = Math.max(s, cum[k - 1]);
            for (int j = m - 1; j >= 0; j--) {
                if (Math.abs(wrap(hk - hs[j])) > CORNER_DEG) return Math.max(0, start - s - 2 * SMOOTH);
                if (start - at[j] > CORNER_M) break;
            }
            hs[m] = hk;
            at[m] = start;
            m++;
        }
        return Math.max(0, cum[n - 1] - s);
    }

    /** Distance le long de la route du point le plus proche de (gx, gy), cherché autour de « near » ; NaN si loin. */
    private double project(double gx, double gy, double near, double range) {
        double best = 40, bs = Double.NaN;
        for (int i = 1; i < qx.length; i++) {
            if (qc[i] < near - range) continue;
            if (qc[i - 1] > near + range) break;
            double sx = qx[i] - qx[i - 1], sy = qy[i] - qy[i - 1], l2 = sx * sx + sy * sy;
            double t = l2 < 1e-12 ? 0 : Math.max(0, Math.min(1, ((gx - qx[i - 1]) * sx + (gy - qy[i - 1]) * sy) / l2));
            double d = Math.hypot(qx[i - 1] + t * sx - gx, qy[i - 1] + t * sy - gy);
            if (d < best) { best = d; bs = qc[i - 1] + t * (qc[i] - qc[i - 1]); }
        }
        return bs;
    }

    /** Point à la distance d le long de la route adoucie : x, y, direction x, direction y (courbe sans aucun angle). */
    private void at(double d, double[] out) {
        int n = qx.length;
        if (d <= 0 || d >= qc[n - 1]) {
            int i = d <= 0 ? 1 : n - 1, j = d <= 0 ? 0 : n - 1;
            double l = Math.max(1e-9, qc[i] - qc[i - 1]), ux = (qx[i] - qx[i - 1]) / l, uy = (qy[i] - qy[i - 1]) / l;
            out[0] = qx[j] + (d - qc[j]) * ux;
            out[1] = qy[j] + (d - qc[j]) * uy;
            unit(out, ux, uy);
            return;
        }
        int lo = 0, hi = n - 2;
        while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (qc[m] <= d) lo = m; else hi = m - 1; }
        double l = qc[lo + 1] - qc[lo], t = (d - qc[lo]) / l;
        double tax = slope(qx, lo), tay = slope(qy, lo), tbx = slope(qx, lo + 1), tby = slope(qy, lo + 1);
        double t2 = t * t, t3 = t2 * t;
        double h00 = 2 * t3 - 3 * t2 + 1, h10 = (t3 - 2 * t2 + t) * l, h01 = 3 * t2 - 2 * t3, h11 = (t3 - t2) * l;
        out[0] = h00 * qx[lo] + h10 * tax + h01 * qx[lo + 1] + h11 * tbx;
        out[1] = h00 * qy[lo] + h10 * tay + h01 * qy[lo + 1] + h11 * tby;
        double g = (6 * t2 - 6 * t) / l, g1 = 3 * t2 - 4 * t + 1, g3 = 3 * t2 - 2 * t;
        unit(out, g * (qx[lo] - qx[lo + 1]) + g1 * tax + g3 * tbx, g * (qy[lo] - qy[lo + 1]) + g1 * tay + g3 * tby);
    }

    private double slope(double[] q, int i) {
        int a0 = Math.max(0, i - 1), b0 = Math.min(q.length - 1, i + 1);
        return (q[b0] - q[a0]) / (qc[b0] - qc[a0]);
    }

    private static void unit(double[] out, double ux, double uy) {
        double l = Math.hypot(ux, uy);
        if (l < 1e-9) { out[2] = 0; out[3] = 1; } else { out[2] = ux / l; out[3] = uy / l; }
    }

    /** Ce que la voiture devrait faire « age » secondes après la dernière position : distance, vitesse, accélération. */
    private void refAt(double age) {
        ref[1] = ref[2] = 0;
        ref[0] = s0;
        if (holding) return;
        if (age <= 0) { ref[0] = s0 + fv * age; ref[1] = fv; return; }
        double x = age / STEP;
        int i = (int) x;
        if (i >= ts.length - 1) { ref[0] = s0 + ts[ts.length - 1]; return; }
        double f = x - i, a = (tv[i + 1] - tv[i]) / STEP;
        ref[0] = s0 + ts[i] + tv[i] * f * STEP + 0.5 * a * f * f * STEP * STEP;
        ref[1] = tv[i] + a * f * STEP;
        ref[2] = a;
    }

    private double maxAge() { return MAX_AGE + lagS; }

    /** Prévoit le mouvement depuis la position qu'on vient de recevoir : distances ts et vitesses tv, tous les STEP. */
    private void plan() {
        double v = fv, d = 0, hold = maxAge(), end = tunnelOk ? TUNNEL_MAX : hold;
        double max = tunnelOk ? Math.max(fv * hold, pathLeft) : Double.MAX_VALUE, tau = fa < 0 ? B_TAU : A_TAU;
        boolean gated = ok(gate) && (hard || fv < 4.5 || (fa < -0.7 && fv < 9));
        for (int i = 0; i < ts.length; i++) {
            ts[i] = d;
            tv[i] = v;
            double t = i * STEP;
            if (v <= 0) { v = 0; continue; }
            double n = Math.max(0, v + (t < hold ? fa * Math.exp(-t / tau) : 0) * STEP);
            if (t > TUNNEL_FULL) n *= Math.exp(-STEP / TUNNEL_TAU);
            if (qv != null && t < hold + 4) {
                double l = limitAt(s0 + d);
                if (n > l) n = Math.max(l, v - 3.2 * STEP);
            }
            if (gated && t < hold) {
                double g = gate - s0 - d;
                if (g > -3) { double l = Math.sqrt(2 * 2.6 * Math.max(0, g)); if (n > l) n = Math.max(l, v - 4.5 * STEP); }
            }
            if (t >= end) n = Math.max(0, v - 4 * STEP);
            if (d >= max) n = 0;
            d += (v + n) / 2 * STEP;
            v = n;
        }
    }

    private double limitAt(double d) {
        int lo = 0, hi = qc.length - 1;
        if (d >= qc[hi]) return qv[hi];
        while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (qc[m] <= d) lo = m; else hi = m - 1; }
        return qv[lo];
    }

    /** Vitesse possible à chaque mètre de la route : une voiture ralentit avant un virage serré. */
    private void limits() {
        int n = qx.length, c = 5;
        double[] l = new double[n];
        for (int i = 0; i < n; i++) {
            l[i] = 60;
            if (i < c || i + c >= n) continue;
            double a = Math.atan2(qx[i] - qx[i - c], qy[i] - qy[i - c]), b = Math.atan2(qx[i + c] - qx[i], qy[i + c] - qy[i]);
            double k = Math.abs(Math.toRadians(wrap(Math.toDegrees(b - a)))) / Math.max(1, (qc[i + c] - qc[i - c]) / 2);
            if (k > 1e-3) l[i] = Math.max(3.2, Math.sqrt(V_LAT / k));
        }
        for (int i = n - 2; i >= 0; i--) l[i] = Math.min(l[i], Math.sqrt(l[i + 1] * l[i + 1] + 2 * V_DEC * (qc[i + 1] - qc[i])));
        qv = l;
    }

    /** État du suivi (mode test). */
    synchronized String debug() {
        return String.format(java.util.Locale.ROOT, "vitesse %.1f m/s, accélération %.1f, route devant %.0f m, peut continuer %s, arrêt %s",
                fv, fa, pathLeft, tunnelOk ? "oui" : "non", holding ? "oui" : "non");
    }

    /** La voiture affichée avance sans GPS, le long de la route connue (tunnel). */
    synchronized boolean estimating(double nowMs) {
        double age = (nowMs - fixMs) / 1000.0;
        return hasFix && tunnelOk && age > maxAge() && age < TUNNEL_MAX;
    }

    /** Cap (degrés) autour de la distance d : direction d'une corde de part et d'autre (virages adoucis). */
    private double headAt(double d) {
        double c = Math.max(3, Math.min(9, fv * 0.4));
        at(d - c, tmp);
        double ax = tmp[0], ay = tmp[1];
        at(d + c, tmp);
        double bx = tmp[0] - ax, by = tmp[1] - ay;
        if (bx * bx + by * by < 1e-6) return h;
        return Math.toDegrees(Math.atan2(bx, by));
    }

    /**
     * Écart e (position, vitesse, accélération) après dt secondes : il s'efface sans dépasser, et son accélération
     * reste continue (solution exacte : stable quelle que soit la durée de l'image).
     */
    private static void fade(double[] e, double w, double dt) {
        double c0 = e[0], c1 = e[1] + w * e[0], c2 = 0.5 * (e[2] + 2 * w * e[1] + w * w * e[0]);
        double g = Math.exp(-w * dt), p = c0 + c1 * dt + c2 * dt * dt, p1 = c1 + 2 * c2 * dt, p2 = 2 * c2;
        e[0] = p * g;
        e[1] = (p1 - w * p) * g;
        e[2] = (p2 - 2 * w * p1 + w * w * p) * g;
    }

    /**
     * Avance l'affichage jusqu'au moment nowMs (une image). Renvoie vrai tant que quelque chose bouge encore.
     */
    synchronized boolean step(double nowMs) {
        if (!init || !hasFix || !ok(nowMs)) return false;
        double dt = (nowMs - lastMs) / 1000.0;
        if (dt <= 0) return !settled();
        if (dt > 0.5) dt = 0.5;
        double hs0 = headAt(s);

        // Le long de la route : l'écart avec le mouvement prévu s'efface en douceur
        refAt((nowMs - fixMs) / 1000.0);
        double r0 = ref[0], r1 = ref[1], r2 = ref[2];
        e3[0] = s - (r0 - r1 * dt + 0.5 * r2 * dt * dt);
        e3[1] = v - (r1 - r2 * dt);
        e3[2] = a - r2;
        fade(e3, w, dt);
        double ns = r0 + e3[0], nv = r1 + e3[1], na = r2 + e3[2];
        // Jamais de marche arrière à l'écran : si la prévision était trop en avance, la voiture attend
        if (ns < s) ns = s;
        if (nv <= 0) { nv = 0; if (na < 0) na = 0; }
        s = ns; v = nv; a = na;

        // Décalage de côté : s'efface aussi
        e3[0] = ox; e3[1] = ovx; e3[2] = oax;
        fade(e3, wo, dt);
        ox = e3[0]; ovx = e3[1]; oax = e3[2];
        e3[0] = oy; e3[1] = ovy; e3[2] = oay;
        fade(e3, wo, dt);
        oy = e3[0]; ovy = e3[1]; oay = e3[2];

        // Cap : celui de la route à cet endroit ; l'écart éventuel s'efface
        double target, rate;
        if (v > 0.05 && (!holding || rx != null)) {
            target = headAt(s);
            rate = clamp(wrap(target - hs0) / dt, 200);
        } else { target = h; rate = 0; hs0 = h; }
        double dech = Math.exp(-W_HEAD * dt), eh = wrap(h - hs0), uh = hv - rate, ch = uh + W_HEAD * eh;
        h = norm(target + (eh + ch * dt) * dech);
        hv = rate + (uh - ch * W_HEAD * dt) * dech;
        lastMs = nowMs;
        show();
        return !settled();
    }

    /** Position et vitesse affichées, d'après la distance sur la route et le décalage. */
    private void show() {
        double bx = v < 0.01 ? 0 : bend(s, 0), by = v < 0.01 ? 0 : bend(s, 1);
        at(s, tmp);
        ax = a * tmp[2] + v * v * bx + oax;
        ay = a * tmp[3] + v * v * by + oay;
        x = tmp[0] + ox;
        y = tmp[1] + oy;
        vx = v * tmp[2] + ovx;
        vy = v * tmp[3] + ovy;
    }

    /** Vrai quand plus rien ne bouge (voiture arrêtée, écarts effacés) : l'animation peut s'arrêter. */
    synchronized boolean settled() {
        if (!init) return true;
        if (!holding && hasFix) return false;
        return v < 0.02 && Math.abs(a) < 0.05 && s0 - s < 0.03 && Math.hypot(ox, oy) < 0.02 && Math.hypot(ovx, ovy) < 0.02
                && Math.abs(hv) < 0.05;
    }

    static double wrap(double d) {
        d = ((d + 180) % 360 + 360) % 360 - 180;
        return d;
    }

    static double norm(double d) { return ((d % 360) + 360) % 360; }
}
