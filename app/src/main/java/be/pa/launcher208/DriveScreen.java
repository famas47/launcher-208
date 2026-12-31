package be.pa.launcher208;

import android.media.session.MediaController;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.mapsforge.map.android.view.MapView;

/**
 * Mode conduite : le GPS prend tout l'écran (vue 3D, ou carte normale) ; sans carte : grande vitesse, 3 tuiles et gros
 * boutons. CarPlay, la radio et le volume sont sur l'accueil (bouton « Accueil »).
 * S'affiche dès la vitesse choisie, 1 km/h par défaut (ou après un temps choisi depuis le contact) et revient à l'accueil après l'arrêt.
 */
final class DriveScreen extends Screen {
    private TextView speed, clock, weather, street, tripKm, tripMin, mapStreet, mapTrip, radioName, radioLabel, volVal, mapMsg;
    private TextView gpsMsg; // « Signal GPS perdu » (tunnel, parking couvert…)
    private Widgets.Bar volBar;
    private FrameLayout mapBox;
    private MiniMap mini;
    private Widgets.Marker marker;
    private TextView north;
    private LinearLayout navBanner;
    private TextView navTitle, navInfo;
    private NavViews.Arrow navArrow;
    private NavViews.LaneRow navLanes;
    private NavViews.Gauge gauge;
    private NavViews.Progress progress;
    private int speedInk;            // couleur normale du chiffre de la vitesse
    private NavViews.Sign sign;
    private ImageView playIcon;
    private boolean withMap, shown, mapPending;
    private boolean real3d;                 // vue 3D réelle, sur tout le panneau du milieu
    private View cover3d;                    // cache la surface tant que la première image n'est pas prête
    private Drive3D view3d;
    private int lastInk;
    private int lastSpeed = Integer.MIN_VALUE, radioPoll; // -1 = vitesse inconnue (tiret)

    DriveScreen(HomeActivity a) { super(a); }

    @Override View build() {
        withMap = P.minimap() && MiniMap.available(a);
        real3d = withMap && MiniMap.real3d(a);
        if (real3d) return center3d(); // tout l'écran, bord à bord
        LinearLayout row = U.row(a);
        row.setGravity(0);
        row.setBackgroundColor(Pal.bg);
        U.pad(row, 16, 16, 16, 16);
        if (withMap) { row.addView(centerMap(), U.lpW(1)); return row; }
        row.addView(rail(), U.lp(U.s(104), U.M));
        row.addView(U.gap(a, 16, 1));
        row.addView(centerTiles(), U.lpW(1));
        row.addView(U.gap(a, 16, 1));
        row.addView(right(), U.lp(U.s(400), U.M));
        return row;
    }

    // ---------- Barre de gauche : 4 grosses icônes avec leur nom ----------
    private View rail() {
        LinearLayout l = U.col(a);
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        U.card(l, Pal.card, 28);
        U.pad(l, 0, 10, 0, 10);
        bigItem(l, R.drawable.ic_carplay, 0xFF4C8DFF, 0xFF2563EB, "CarPlay", 36, new Runnable() {
            @Override public void run() { a.openCarplay(); }
        });
        bigItem(l, R.drawable.ic_radio, 0xFFFFB547, 0xFFF08A1C, "Radio", 36, new Runnable() {
            @Override public void run() { a.openRole(P.PKG_RADIO, AppsRepo.RADIO, "Radio"); }
        });
        bigItem(l, R.drawable.ic_music, 0xFFA78BFA, 0xFF7C3AED, "Musique", 36, new Runnable() {
            @Override public void run() { a.openRole(P.PKG_MUSIC, AppsRepo.MUSIC, "Musique"); }
        });
        bigItem(l, R.drawable.ic_phone, 0xFF4ADE80, 0xFF16A34A, "Téléphone", 34, new Runnable() {
            @Override public void run() { a.openRole(P.PKG_PHONE, AppsRepo.PHONE, "Téléphone"); }
        });
        return l;
    }

    private void bigItem(LinearLayout parent, int icon, int c1, int c2, String label, float iconSize, Runnable click) {
        LinearLayout it = U.col(a);
        it.setGravity(Gravity.CENTER);
        FrameLayout b = U.box(a, 76, U.grad(c1, c2, 24), icon, iconSize, Pal.WHITE);
        U.shadow(b, 6);
        it.addView(b, U.lp(U.s(76), U.s(76)));
        it.addView(U.tv(a, label, 14, Pal.text, 600), U.lpm(U.WR, U.WR, 0, 8, 0, 0));
        U.click(it, 20, click);
        parent.addView(it, U.lpH(1));
    }

    // ---------- Centre avec minimap ----------
    private View centerMap() {
        LinearLayout c = U.col(a);
        c.setBackground(new Widgets.RadialBg(Pal.c0, Pal.c1, Pal.c2, 28, 0.5f, 0.26f, 0.70f, 0.50f));
        U.shadow(c, 8);
        U.pad(c, 16, 18, 16, 16);
        c.addView(topBar(), U.lpm(U.M, U.WR, 8, 0, 8, 0));
        c.addView(U.flexV(a));
        LinearLayout sp = U.row(a);
        sp.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        speed = U.tv(a, "0", 150, Pal.text, 300);
        U.spacing(speed, -6, 150);
        speed.setFontFeatureSettings("tnum"); // chiffres de même largeur : le nombre ne bouge pas
        sp.addView(speed);
        sp.addView(U.tv(a, "km/h", 28, Pal.text2, 500), U.lpm(U.WR, U.WR, 14, 0, 0, 0)); // alignés sur la ligne de base
        sign = new NavViews.Sign(a);
        sign.setVisibility(View.GONE);
        sp.addView(sign, U.lpm(U.s(74), U.s(74), 26, 0, 0, 30));
        c.addView(sp, U.lp(U.M, U.WR));
        // sous la vitesse (le chiffre devient « – ») : la voiture sur la carte reste bien visible
        gpsMsg = U.tv(a, "", 17, 0xFFF08A1C, 600);
        gpsMsg.setGravity(Gravity.CENTER);
        gpsMsg.setVisibility(View.GONE);
        c.addView(gpsMsg, U.lpm(U.M, U.WR, 0, 2, 0, 0));
        c.addView(U.flexV(a));

        mapBox = new FrameLayout(a);
        mapBox.setBackground(U.rr(MiniMap.bg(MiniMap.night()), 22));
        mapBox.setClipToOutline(true);
        U.shadow(mapBox, 6);
        mapMsg = U.tvMulti(a, "Carte indisponible.\nRéglages → Carte de Belgique", 15, Pal.text2, 500, 2);
        mapMsg.setGravity(Gravity.CENTER);
        mapBox.addView(mapMsg, U.flm(U.M, U.WR, Gravity.CENTER, 20, 0, 20, 0));
        mapStreet = pill("", 14, 600);
        mapStreet.setMaxWidth(U.s(540));
        mapBox.addView(mapStreet, U.flm(U.WR, U.s(36), Gravity.TOP | Gravity.LEFT, 14, 14, 0, 0));
        north = U.tv(a, "N", 15, 0xFFDC2626, 700);
        north.setGravity(Gravity.CENTER);
        north.setBackground(U.oval(Pal.card));
        U.shadow(north, 3);
        mapBox.addView(north, U.flm(U.s(42), U.s(42), Gravity.TOP | Gravity.RIGHT, 0, 12, 12, 0));
        mapTrip = pill("", 15, 600);
        mapBox.addView(mapTrip, U.flm(U.WR, U.s(40), Gravity.BOTTOM | Gravity.LEFT, 14, 0, 0, 14));
        // Navigation en cours : destination, distance, durée, heure d'arrivée, et bouton pour arrêter
        navBannerView();
        mapBox.addView(navBanner, U.flm(U.WR, U.WR, Gravity.TOP | Gravity.LEFT, 14, 14, 70, 0));
        TextView osm = U.tv(a, "© OpenStreetMap", 11, Pal.text2, 400);
        osm.setBackground(U.rr(Pal.night ? 0xD916181C : 0xD9FFFFFF, 6));
        U.pad(osm, 7, 2, 7, 2);
        mapBox.addView(osm, U.flm(U.WR, U.WR, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 10, 8));
        c.addView(mapBox, U.lp(U.M, U.s(360)));
        return c;
    }

    /** Navigation en cours : flèche, distance, rue, et bouton pour arrêter. */
    private void navBannerView() {
        navBanner = U.row(a);
        navBanner.setGravity(Gravity.CENTER_VERTICAL);
        navBanner.setBackground(U.rr(Pal.night ? 0xF516181C : 0xF5FFFFFF, 20));
        U.shadow(navBanner, 5);
        U.pad(navBanner, 14, 8, 8, 8);
        FrameLayout ab = new FrameLayout(a);
        ab.setBackground(U.grad(0xFF4C8DFF, 0xFF2563EB, 14));
        navArrow = new NavViews.Arrow(a);
        ab.addView(navArrow, new FrameLayout.LayoutParams(U.M, U.M));
        navBanner.addView(ab, U.lp(U.s(58), U.s(58)));
        LinearLayout nt = U.col(a);
        navTitle = U.tv(a, "", 26, Pal.text, 700);
        navTitle.setSingleLine(true);
        navTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nt.addView(navTitle);
        navInfo = U.tv(a, "", 15, Pal.text2, 500);
        navInfo.setSingleLine(true);
        navInfo.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nt.addView(navInfo, U.lpm(U.WR, U.WR, 0, 1, 0, 0));
        navLanes = new NavViews.LaneRow(a);
        navLanes.setVisibility(View.GONE);
        nt.addView(navLanes, U.lpm(U.WR, U.s(40), 0, 6, 0, 3));
        progress = new NavViews.Progress(a);
        nt.addView(progress, U.lpm(U.M, U.s(5), 0, 7, 0, 4));
        navBanner.addView(nt, U.lpm(U.WR, U.WR, 12, 0, 12, 0));
        TextView stop = U.tv(a, "✕", 20, Pal.text, 600);
        stop.setGravity(Gravity.CENTER);
        stop.setBackground(U.oval(Pal.card2));
        U.click(stop, 22, new Runnable() {
            @Override public void run() { App.I.nav.stop(); }
        });
        stop.setContentDescription("Arrêter la navigation");
        navBanner.addView(stop, U.lp(U.s(44), U.s(44)));
        navBanner.setVisibility(View.GONE);
        navBanner.setMinimumWidth(U.s(400));
        ((LinearLayout.LayoutParams) nt.getLayoutParams()).weight = 1;
    }

    // ---------- La vue 3D réelle : elle occupe tout l'écran, le reste est posé dessus ----------
    private View center3d() {
        boolean n = MiniMap.night();
        int fg = n ? 0xFFF2F3F5 : 0xFF0F1216, fg2 = n ? 0xFFB4BAC3 : 0xFF47505B;
        mapBox = new FrameLayout(a);
        mapBox.setBackgroundColor(Pal.bg);
        // (la vue 3D se glisse ici, tout en dessous)
        cover3d = new View(a);
        cover3d.setBackgroundColor(MiniMap.bg(n));
        mapBox.addView(cover3d, new FrameLayout.LayoutParams(U.M, U.M));
        // voile clair (ou sombre) derrière la vitesse : lisible même devant un immeuble
        View veil = new View(a);
        int c = n ? 0x10151E : 0xF1F5FA;
        veil.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xC8000000 | c, 0x70000000 | c, c}));
        mapBox.addView(veil, U.flm(U.M, U.s(190), Gravity.TOP, 0, 0, 0, 0));

        // en haut à gauche : la vitesse, et la limitation juste à côté
        LinearLayout sp = U.row(a);
        sp.setGravity(Gravity.BOTTOM);
        speed = U.tv(a, "0", 118, fg, 300);
        U.spacing(speed, -5, 118);
        speed.setFontFeatureSettings("tnum"); // chiffres de même largeur : le nombre ne bouge pas
        sp.addView(speed);
        sp.addView(U.tv(a, "km/h", 24, fg2, 500), U.lpm(U.WR, U.WR, 12, 0, 0, 0));
        sign = new NavViews.Sign(a);
        sign.setVisibility(View.GONE);
        sp.addView(sign, U.lpm(U.s(82), U.s(82), 22, 0, 0, 24));
        mapBox.addView(sp, U.flm(U.WR, U.WR, Gravity.TOP | Gravity.LEFT, 28, 4, 0, 0));
        gpsMsg = U.tv(a, "", 17, n ? 0xFFF5A524 : 0xFFB45309, 700);
        gpsMsg.setVisibility(View.GONE);
        mapBox.addView(gpsMsg, U.flm(U.WR, U.WR, Gravity.TOP | Gravity.LEFT, 30, P.gauge() ? 172 : 140, 0, 0));
        speedInk = fg;
        lastInk = 0;
        gauge = null;
        if (P.gauge()) {
            gauge = new NavViews.Gauge(a);
            mapBox.addView(gauge, U.flm(U.s(250), U.s(40), Gravity.TOP | Gravity.LEFT, 24, 128, 0, 0));
        }

        // en haut au milieu : la prochaine manœuvre ; en haut à droite : l'heure et la température
        navBannerView();
        mapBox.addView(navBanner, U.flm(U.s(480), U.WR, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 16, 0, 0));
        LinearLayout hour = U.row(a);
        hour.setGravity(Gravity.CENTER_VERTICAL);
        clock = U.tv(a, "", 34, fg, 500);
        hour.addView(clock);
        weather = U.tv(a, "", 19, fg2, 500);
        hour.addView(weather, U.lpm(U.WR, U.WR, 14, 0, 0, 0));
        mapBox.addView(hour, U.flm(U.WR, U.WR, Gravity.TOP | Gravity.RIGHT, 0, 20, 28, 0));

        // en bas à gauche : le trajet et la rue ; en bas à droite : les deux boutons utiles
        LinearLayout pills = U.row(a);
        mapTrip = pill("", 16, 600);
        pills.addView(mapTrip, U.lp(U.WR, U.s(44)));
        mapStreet = pill("", 16, 600);
        mapStreet.setMaxWidth(U.s(300));
        pills.addView(mapStreet, U.lpm(U.WR, U.s(44), 10, 0, 0, 0));
        mapBox.addView(pills, U.flm(U.WR, U.s(44), Gravity.BOTTOM | Gravity.LEFT, 20, 0, 0, 20));
        LinearLayout btns = U.row(a);
        btns.setClipChildren(false);
        btns.addView(bigPill(R.drawable.ic_search, "Aller à", "Chercher une destination", new Runnable() {
            @Override public void run() { a.openNav(); }
        }), U.lp(U.WR, U.s(60)));
        btns.addView(bigPill(R.drawable.ic_home, "Accueil", "Quitter le mode conduite", new Runnable() {
            @Override public void run() { a.leaveDriveByHand(); }
        }), U.lpm(U.WR, U.s(60), 12, 0, 0, 0));
        btns.setClipToPadding(false);
        U.pad(btns, 12, 12, 12, 12); // place pour l'ombre des boutons
        mapBox.addView(btns, U.flm(U.WR, U.s(84), Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 8, 20));
        TextView osm = U.tv(a, "© OpenStreetMap · EUBUCCO", 11, fg2, 400);
        osm.setBackground(U.rr(n ? 0xB016181C : 0xB0FFFFFF, 6));
        U.pad(osm, 7, 2, 7, 2);
        mapBox.addView(osm, U.flm(U.WR, U.WR, Gravity.BOTTOM | Gravity.RIGHT, 0, 0, 20, 7));
        return mapBox;
    }

    private View bigPill(int icon, String label, String what, Runnable click) {
        LinearLayout p = U.row(a);
        p.setGravity(Gravity.CENTER_VERTICAL);
        p.setBackground(U.rr(Pal.night ? 0xF016181C : 0xF5FFFFFF, 30));
        U.shadow(p, 4);
        U.pad(p, 18, 0, 24, 0);
        p.addView(U.icon(a, icon, 26, Pal.text));
        p.addView(U.tv(a, label, 19, Pal.text, 600), U.lpm(U.WR, U.WR, 10, 0, 0, 0));
        U.click(p, 30, click);
        p.setContentDescription(what);
        return p;
    }

    private void create3d() {
        mini = new MiniMap();
        final MiniMap mine = mini;
        view3d = mini.create3d(a, new Drive3D.Listener() {
            @Override public void onFirstFrame() {
                if (mini != mine || cover3d == null) return;
                cover3d.animate().alpha(0f).setDuration(220).start();
                App.mark("conduite : vue 3D en place");
            }

            @Override public void onFailed(String why) {
                if (mini != mine) return;
                // cette puce graphique ne suit pas (ou fichier abîmé) : on revient à la carte normale, pour de bon
                P.put(P.VIEW_3D, false);
                App.I.data3d.status = "Désactivée : " + why;
                Toast.makeText(a, "Vue 3D désactivée (" + why + ") : retour à la carte normale", Toast.LENGTH_LONG).show();
                a.rebuildForSettings();
            }
        });
        if (view3d == null) {
            mini = null;
            P.put(P.VIEW_3D, false);
            mapBox.post(new Runnable() { @Override public void run() { a.rebuildForSettings(); } });
            return;
        }
        mapBox.addView(view3d, 0, new FrameLayout.LayoutParams(U.M, U.M));
        LocationTracker l = App.I.loc;
        mini.follow(l.lat, l.lon, App.I.speed());
    }

    private TextView pill(String t, float size, int weight) {
        TextView p = U.tv(a, t, size, Pal.text, weight);
        p.setGravity(Gravity.CENTER_VERTICAL);
        p.setBackground(U.rr(Pal.night ? 0xF016181C : 0xF0FFFFFF, 18));
        U.pad(p, 12, 0, 12, 0);
        return p;
    }

    private View topBar() {
        LinearLayout t = U.row(a);
        LinearLayout pill = U.row(a);
        pill.setBackground(U.rr(Pal.night ? 0xFFF2F3F5 : 0xFF15181C, 20));
        U.pad(pill, 12, 0, 16, 0);
        int fg = Pal.night ? 0xFF0A0B0D : Pal.WHITE;
        pill.addView(U.icon(a, R.drawable.ic_steer, 20, fg));
        pill.addView(U.tv(a, "Mode conduite", 15, fg, 600), U.lpm(U.WR, U.WR, 8, 0, 0, 0));
        t.addView(pill, U.lp(U.WR, U.s(40)));
        // Sortie à la main (utile si le mode conduite s'est ouvert avec le minuteur et que le GPS ne capte pas)
        LinearLayout home = U.row(a);
        home.setGravity(Gravity.CENTER_VERTICAL);
        home.setBackground(U.rr(Pal.card, 20));
        U.shadow(home, 3);
        U.pad(home, 10, 0, 16, 0);
        home.addView(U.icon(a, R.drawable.ic_home, 20, Pal.text));
        home.addView(U.tv(a, "Accueil", 15, Pal.text, 600), U.lpm(U.WR, U.WR, 8, 0, 0, 0));
        U.click(home, 20, new Runnable() {
            @Override public void run() { a.leaveDriveByHand(); }
        });
        home.setContentDescription("Quitter le mode conduite");
        t.addView(home, U.lpm(U.WR, U.s(40), 10, 0, 0, 0));
        LinearLayout go = U.row(a);
        go.setGravity(Gravity.CENTER_VERTICAL);
        go.setBackground(U.rr(Pal.card, 20));
        U.shadow(go, 3);
        U.pad(go, 10, 0, 16, 0);
        go.addView(U.icon(a, R.drawable.ic_search, 20, Pal.text));
        go.addView(U.tv(a, "Aller à", 15, Pal.text, 600), U.lpm(U.WR, U.WR, 8, 0, 0, 0));
        U.click(go, 20, new Runnable() {
            @Override public void run() { a.openNav(); }
        });
        go.setContentDescription("Chercher une destination");
        t.addView(go, U.lpm(U.WR, U.s(40), 10, 0, 0, 0));
        t.addView(U.flex(a));
        clock = U.tv(a, "", 30, Pal.text, 400);
        t.addView(clock);
        weather = U.tv(a, "", 17, Pal.text2, 400);
        t.addView(weather, U.lpm(U.WR, U.WR, 12, 0, 0, 0));
        return t;
    }

    // ---------- Centre sans minimap : 3 tuiles dont la radio ----------
    private View centerTiles() {
        FrameLayout f = new FrameLayout(a);
        f.setBackground(new Widgets.RadialBg(Pal.c0, Pal.c1, Pal.c2, 28, 0.5f, 0.40f, 0.70f, 0.55f));
        U.shadow(f, 8);
        f.addView(topBar(), U.flm(U.M, U.WR, Gravity.TOP, 26, 22, 26, 0));

        LinearLayout mid = U.col(a);
        mid.setGravity(Gravity.CENTER_HORIZONTAL);
        speed = U.tv(a, "0", 210, Pal.text, 300);
        U.spacing(speed, -9, 210);
        speed.setFontFeatureSettings("tnum"); // chiffres de même largeur : le nombre ne bouge pas
        speed.setGravity(Gravity.CENTER_HORIZONTAL);
        mid.addView(speed, U.lp(U.M, U.WR));
        mid.addView(U.tv(a, "km/h", 28, Pal.text2, 500), U.lpm(U.WR, U.WR, 0, 6, 0, 0));
        // sans carte aussi : le GPS perdu est dit sous la vitesse
        gpsMsg = U.tv(a, "", 17, 0xFFF08A1C, 600);
        gpsMsg.setGravity(Gravity.CENTER);
        gpsMsg.setVisibility(View.GONE);
        mid.addView(gpsMsg, U.lpm(U.M, U.WR, 0, 4, 0, 0));
        street = U.tv(a, "", 18, Pal.text, 600);
        street.setGravity(Gravity.CENTER_VERTICAL);
        street.setBackground(U.rr(Pal.card, 23));
        U.shadow(street, 4);
        android.graphics.drawable.Drawable pin = U.dr(a, R.drawable.ic_pin, Pal.accent);
        if (pin != null) pin.setBounds(0, 0, U.s(22), U.s(22));
        street.setCompoundDrawablesRelative(pin, null, null, null);
        street.setCompoundDrawablePadding(U.s(8));
        U.pad(street, 14, 0, 20, 0);
        street.setMaxWidth(U.s(600));
        mid.addView(street, U.lpm(U.WR, U.s(46), 0, 22, 0, 0));
        f.addView(mid, U.flm(U.M, U.WR, Gravity.CENTER, 0, 70, 0, 172)); // centré entre la barre du haut et les tuiles
        sign = new NavViews.Sign(a);
        sign.setVisibility(View.GONE);
        f.addView(sign, U.flm(U.s(96), U.s(96), Gravity.TOP | Gravity.RIGHT, 0, 96, 34, 0));

        LinearLayout tiles = U.row(a);
        tiles.setGravity(0);
        View t1 = stat(R.drawable.ic_route, "Trajet en cours");
        tripKm = (TextView) ((LinearLayout) t1).getChildAt(2);
        View t2 = stat(R.drawable.ic_timer, "Depuis le départ");
        tripMin = (TextView) ((LinearLayout) t2).getChildAt(2);
        tiles.addView(t1, new LinearLayout.LayoutParams(0, U.M, 1f));
        tiles.addView(U.gap(a, 12, 1));
        tiles.addView(t2, new LinearLayout.LayoutParams(0, U.M, 1f));
        tiles.addView(U.gap(a, 12, 1));
        tiles.addView(radioTile(), new LinearLayout.LayoutParams(0, U.M, 1.35f));
        f.addView(tiles, U.flm(U.M, U.s(134), Gravity.BOTTOM, 28, 0, 28, 28));
        return f;
    }

    private View stat(int icon, String label) {
        LinearLayout c = U.col(a);
        U.card(c, Pal.card, 22);
        U.pad(c, 20, 18, 20, 18);
        LinearLayout h = U.row(a);
        h.addView(U.icon(a, icon, 18, Pal.text2));
        h.addView(U.tv(a, label, 14, Pal.text2, 500), U.lpm(U.WR, U.WR, 8, 0, 0, 0));
        c.addView(h);
        c.addView(U.flexV(a));
        c.addView(U.tv(a, "", 36, Pal.text, 600));
        c.addView(U.flexV(a));
        return c;
    }

    private View radioTile() {
        LinearLayout c = U.col(a);
        U.card(c, Pal.card, 22);
        U.pad(c, 16, 14, 16, 14);
        LinearLayout top = U.row(a);
        top.addView(U.box(a, 30, U.grad(0xFFFFB547, 0xFFF08A1C, 9), R.drawable.ic_radio, 18, Pal.WHITE));
        radioName = U.tv(a, "Radio", 19, Pal.text, 700);
        top.addView(radioName, U.lpm(0, U.WR, 10, 0, 8, 0));
        ((LinearLayout.LayoutParams) radioName.getLayoutParams()).weight = 1;
        radioLabel = U.tv(a, "Radio", 13, Pal.text2, 500);
        radioLabel.setVisibility(View.GONE);
        top.addView(radioLabel);
        U.click(top, 10, new Runnable() {
            @Override public void run() { a.openRole(P.PKG_RADIO, AppsRepo.RADIO, "Radio"); }
        });
        c.addView(top);
        c.addView(U.flexV(a));
        LinearLayout b = U.row(a);
        b.addView(mediaBtn(R.drawable.ic_prev, KeyEvent.KEYCODE_MEDIA_PREVIOUS, false));
        b.addView(U.flex(a));
        View play = mediaBtn(R.drawable.ic_pause, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, true);
        playIcon = (ImageView) ((FrameLayout) play).getChildAt(0);
        b.addView(play);
        b.addView(U.flex(a));
        b.addView(mediaBtn(R.drawable.ic_next, KeyEvent.KEYCODE_MEDIA_NEXT, false));
        c.addView(b);
        return c;
    }

    private View mediaBtn(int icon, final int key, boolean main) {
        FrameLayout f = U.box(a, 64, main ? U.grad(0xFFFFB547, 0xFFF08A1C, 20) : U.rr(Pal.card2, 20), icon, 28, main ? Pal.WHITE : Pal.text);
        if (main) U.shadow(f, 6);
        U.click(f, 20, new Runnable() {
            @Override public void run() {
                App.I.media.key(key, App.I.apps.radioPkg());
                radioPoll = 0;
            }
        });
        return f;
    }

    // ---------- Colonne de droite : CarPlay + volume ----------
    private View right() {
        LinearLayout col = U.col(a);
        LinearLayout cp = U.col(a);
        cp.setBackground(U.gradDiag(0xFF2563EB, 0xFF1A47B8, 28));
        U.shadow(cp, 10);
        U.pad(cp, 26, 26, 26, 26);
        LinearLayout h = U.row(a);
        h.addView(U.box(a, 64, U.rr(Pal.WHITE, 20), R.drawable.ic_carplay, 32, Pal.BLUE));
        LinearLayout tt = U.col(a);
        // largeur explicite : dans une colonne « selon le contenu », un texte ajouté sans dimensions
        // serait réduit à la largeur de la ligne du dessous (« CarP… »)
        tt.addView(U.tv(a, "CarPlay", 32, Pal.WHITE, 700), U.lp(U.WR, U.WR));
        String pkg = App.I.apps.carplayPkg();
        tt.addView(U.tv(a, pkg.isEmpty() ? "Appli à choisir" : App.I.apps.label(pkg), 16, Pal.WHITE, 400), U.lpm(U.WR, U.WR, 0, 2, 0, 0));
        h.addView(tt, U.lpm(U.WR, U.WR, 16, 0, 0, 0));
        cp.addView(h);
        cp.addView(U.flexV(a));
        TextView open = U.tv(a, "Ouvrir CarPlay", 24, Pal.BLUE_D, 700);
        open.setGravity(Gravity.CENTER);
        open.setBackground(U.rr(Pal.WHITE, 20));
        U.click(open, 20, new Runnable() {
            @Override public void run() { a.openCarplay(); }
        });
        cp.addView(open, U.lp(U.M, U.s(84)));
        col.addView(cp, U.lpH(1));
        col.addView(U.gap(a, -1, 16));

        LinearLayout v = U.col(a);
        U.card(v, Pal.card, 28);
        U.pad(v, 22, 20, 22, 20);
        LinearLayout vh = U.row(a);
        vh.addView(U.tv(a, "Volume", 16, Pal.text2, 500), U.lpW(1));
        ((LinearLayout.LayoutParams) vh.getChildAt(0).getLayoutParams()).height = U.WR;
        volVal = U.tv(a, "", 34, Pal.text, 600);
        vh.addView(volVal);
        v.addView(vh);
        v.addView(U.flexV(a));
        volBar = new Widgets.Bar(a, 0, Pal.accent);
        v.addView(volBar, U.lp(U.M, U.s(14)));
        v.addView(U.flexV(a));
        LinearLayout b = U.row(a);
        b.addView(volBtn(R.drawable.ic_vol_minus, -1), new LinearLayout.LayoutParams(0, U.s(84), 1f));
        b.addView(U.gap(a, 14, 1));
        b.addView(volBtn(R.drawable.ic_vol_plus, 1), new LinearLayout.LayoutParams(0, U.s(84), 1f));
        v.addView(b);
        col.addView(v, U.lp(U.M, U.s(236)));
        return col;
    }

    private View volBtn(int icon, final int step) {
        FrameLayout f = U.box(a, 84, U.rr(Pal.card2, 22), icon, 34, Pal.text);
        U.click(f, 22, new Runnable() {
            @Override public void run() { App.I.vol.step(step); }
        });
        return f;
    }

    // ---------- Vie de l'écran ----------
    private final Runnable navChanged = new Runnable() {
        @Override public void run() { updateNav(); }
    };

    /** Bandeau de navigation : prochaine manœuvre (flèche, distance, rue) ; en bas : ce qu'il reste et l'heure d'arrivée. */
    private void updateNav() {
        if (navBanner == null) return;
        Nav n = App.I.nav;
        if (!n.active || n.dest == null) {
            navBanner.setVisibility(View.GONE);
        } else {
            if (navBanner.getVisibility() != View.VISIBLE) { // arrive en douceur depuis le haut
                navBanner.setAlpha(0f);
                navBanner.setTranslationY(-U.f(24));
                navBanner.animate().alpha(1f).translationY(0).setDuration(260).start();
            }
            navBanner.setVisibility(View.VISIBLE);
            if (n.route != null && n.route.meters > 0) progress.set(n.arrived ? 1 : 1 - n.remainingM / Math.max(n.totalM, n.remainingM));
            Guide.Step st = n.next;
            if (n.arrived || st == null) {
                navArrow.set("arrivee", 0, 0);
                U.text(navTitle, n.arrived ? "Tu es arrivé" : n.dest.name);
                U.text(navInfo, n.arrived ? n.dest.name : n.state);
            } else {
                navArrow.set(st.action, st.angle, st.exit);
                U.text(navTitle, Nav.dist(n.nextM));
                String what = st.action.equals("arrivee") ? "Arrivée : " + n.dest.name
                        : Guide.text(st) + (st.street.isEmpty() ? "" : " · " + st.street);
                U.text(navInfo, n.state.isEmpty() ? what : n.state);
            }
        }
        navLanes.set(n.active && !n.arrived && n.state.isEmpty() ? n.lanes : null);
        if (mapStreet != null && n.active) mapStreet.setVisibility(View.GONE);
        if (mapTrip != null && n.active) {
            U.text(mapTrip, n.arrived ? "Arrivée à " + Fmt.hhmm(n.arrivedClock)
                    : Nav.dist(n.remainingM) + "   ·   " + Fmt.dur(Math.max(1, Math.round(n.remainingS / 60)))
                    + "   ·   " + Fmt.hhmm(n.arrival()));
        }
        if (mini != null) mini.syncRoute();
    }

    @Override void onShow() {
        shown = true;
        if (speed != null) {
            speed.removeCallbacks(speedRun);
            speed.post(speedRun);
        }
        App.I.nav.add(navChanged);
        updateNav();
        if (withMap && mapBox != null && mini == null && !mapPending) {
            // L'écran de conduite s'affiche tout de suite ; la carte est préparée juste après sa première image.
            mapPending = true;
            final View v = mapBox;
            v.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    v.getViewTreeObserver().removeOnPreDrawListener(this);
                    v.post(createMap);
                    return true;
                }
            });
        }
        if (mapMsg != null) mapMsg.setVisibility(withMap ? View.GONE : View.VISIBLE);
        refresh();
    }

    private final Runnable createMap = new Runnable() {
        @Override public void run() {
            if (!mapPending) return;
            mapPending = false;
            if (!shown || mini != null || mapBox == null) return;
            App.mark("conduite : création de la carte");
            if (real3d) { create3d(); return; }
            mini = new MiniMap();
            int view = P.mapView();
            boolean night = MiniMap.night();
            int bw = mapBox.getWidth(), bh = mapBox.getHeight();
            if (bw <= 0 || bh <= 0) { bw = U.s(1216); bh = U.s(360); }
            // hauteur de la voiture dans le cadre : plus bas quand la carte tourne, pour voir la route devant
            float carY = view == MiniMap.VIEW_3D ? 0.74f : view == MiniMap.VIEW_FLAT ? 0.70f : 0.5f;
            int above = Math.round(carY * bh), mw = bw, mh = bh, left = 0, top = 0;
            // La voiture reste au centre de la carte (le plus simple et le plus sûr pour la faire tourner) :
            // c'est la carte, plus haute que le cadre, qui est placée pour que la voiture tombe plus bas.
            if (view == MiniMap.VIEW_FLAT) {
                mh = 2 * above;
            } else if (view == MiniMap.VIEW_3D) {
                // Vue inclinée : la carte est penchée de 40° (comme une caméra derrière la voiture). Le haut
                // s'éloigne et rétrécit : il faut plus de carte devant et un peu sur les côtés.
                int ahead = Math.round(above * 1.8f);
                mw = Math.round(bw * 1.3f);
                mh = 2 * ahead;
                left = (bw - mw) / 2;
                top = above - ahead;
            }
            MapView mv = mini.create(a, view, night);
            if (mv != null) {
                MiniMap.Frame fr = new MiniMap.Frame(a);
                fr.setClipChildren(false);
                FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(mw, mh);
                mlp.leftMargin = left;
                mlp.topMargin = top;
                fr.addView(mv, mlp);
                if (view == MiniMap.VIEW_3D) {
                    mv.setPivotX(mw / 2f);
                    mv.setPivotY(mh / 2f);
                    mv.setCameraDistance(1280f * bh / 360f); // même perspective quelle que soit la taille de l'écran
                    mv.setRotationX(40f);
                }
                mapBox.addView(fr, 0, new FrameLayout.LayoutParams(U.M, U.M));
                if (view == MiniMap.VIEW_NORTH) {
                    marker = new Widgets.Marker(a);
                    mapBox.addView(marker, 1, U.flm(U.s(84), U.s(84), Gravity.CENTER, 0, 0, 0, 0));
                    // la flèche tourne à chaque image, en douceur, avec le cap affiché
                    final Widgets.Marker mk = marker;
                    mini.setHeadingListener(new MiniMap.HeadingListener() {
                        @Override public void onHeading(float d) { mk.setBearing(d); }
                    });
                } else {
                    // ta 208 vue de derrière, posée sur la route, avec un léger halo bleu dessous
                    View glow = new View(a);
                    android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
                    g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                    g.setGradientType(android.graphics.drawable.GradientDrawable.RADIAL_GRADIENT);
                    g.setGradientRadius(U.s(36));
                    g.setColors(new int[]{night ? 0x663B82F6 : 0x4D3B82F6, 0x003B82F6});
                    glow.setBackground(g);
                    int gw = U.s(76), gh = U.s(52);
                    FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(gw, gh);
                    glp.leftMargin = bw / 2 - gw / 2;
                    glp.topMargin = above - gh / 2 + U.s(6);
                    mapBox.addView(glow, 1, glp);
                    android.widget.ImageView car = new android.widget.ImageView(a);
                    car.setImageResource(R.drawable.car_chase);
                    car.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
                    car.setContentDescription("Ta voiture");
                    int cw = U.s(72), ch = U.s(99);
                    FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(cw, ch);
                    clp.leftMargin = bw / 2 - cw / 2;
                    clp.topMargin = above - Math.round(ch * 0.486f);
                    mapBox.addView(car, 2, clp);
                    if (north != null) {
                        mini.setHeadingListener(new MiniMap.HeadingListener() {
                            @Override public void onHeading(float d) { north.setRotation(-d); }
                        });
                    }
                }
                LocationTracker l = App.I.loc;
                mini.follow(l.lat, l.lon, App.I.speed());
            } else {
                mini = null;
            }
            if (mapMsg != null) mapMsg.setVisibility(mini == null ? View.VISIBLE : View.GONE);
            App.mark("conduite : carte en place");
        }
    };

    @Override void onHide() {
        shown = false;
        if (speed != null) speed.removeCallbacks(speedRun);
        App.I.nav.remove(navChanged);
        mapPending = false;
        if (mapBox != null) mapBox.removeCallbacks(createMap);
        if (mini != null) {
            mini.destroy();
            mini = null;
            if (view3d != null) {
                if (mapBox != null) mapBox.removeView(view3d);
                view3d = null;
                if (cover3d != null) { cover3d.animate().cancel(); cover3d.setAlpha(1f); }
            } else if (mapBox != null) {
                // Enlève la carte, la voiture ou la flèche (on garde les étiquettes)
                while (mapBox.getChildCount() > 6) mapBox.removeViewAt(0);
                if (north != null) north.setRotation(0);
            }
            marker = null;
        }
    }

    @Override void destroy() { onHide(); }

    /** Chiffre de la vitesse, 10 fois par seconde : il suit la voiture comme le compteur. */
    private final Runnable speedRun = new Runnable() {
        @Override public void run() {
            if (!shown || speed == null) return;
            // écran caché (CarPlay devant, autoradio en veille) : on attend sans rien calculer
            boolean visible = speed.getWindowVisibility() == View.VISIBLE && speed.isShown();
            try {
                if (visible) updateSpeed();
            } catch (Throwable t) {
                CrashLog.soft("chiffre de la vitesse", t);
            }
            speed.postDelayed(this, visible ? 100 : 500);
        }
    };

    private void updateSpeed() {
        if (speed == null) return;
        // sans GPS on affiche un tiret plutôt qu'un « 0 » qui ferait croire que la voiture est à l'arrêt
        int s = App.I.speedShown();
        if (s != lastSpeed) {
            lastSpeed = s;
            speed.setText(s < 0 ? "–" : String.valueOf(s));
        }
        // couleur : orange au-dessus de la limitation, rouge à plus de 10 km/h au-dessus
        if (speedInk != 0) {
            int lim = App.I.nav.limit, over = lim > 0 && s >= 0 ? s - P.speedOffset() - lim : -1;
            int ink = !P.speedColor() || over < 3 ? 0 : over > 10 ? (MiniMap.night() ? 0xFFFF6B6B : 0xFFD92D3A) : (MiniMap.night() ? 0xFFFFB454 : 0xFFC25B00);
            if (ink != lastInk) { lastInk = ink; speed.setTextColor(ink == 0 ? speedInk : ink); }
            if (gauge != null) gauge.set(s, lim, ink == 0 ? (MiniMap.night() ? 0xFF5B9BFF : 0xFF2F6BFF) : ink);
        }
    }

    @Override void tick() {
        float v = App.I.speed();
        updateSpeed();
        LocationTracker l = App.I.loc;
        if (mini != null) mini.follow(l.lat, l.lon, v);
        String st = l.street;
        if (mapStreet != null) {
            U.text(mapStreet, st);
            mapStreet.setVisibility(st.isEmpty() || App.I.nav.active ? View.GONE : View.VISIBLE);
        }
        if (App.I.nav.active) updateNav(); // heure d'arrivée qui avance même à l'arrêt
        if (street != null) {
            U.text(street, st);
            street.setVisibility(st.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        }
        TripStore t = App.I.trips;
        long mins = t.curStart > 0 ? Math.max(0, (Clock.now() - t.curStart) / 60000L) : 0;
        if (tripKm != null) {
            U.text(tripKm, HomeScreen.vu(Fmt.km(t.curKm), " km", 16));
            U.text(tripMin, HomeScreen.vu(String.valueOf(mins), " min", 16));
        }
        if (mapTrip != null && !App.I.nav.active) U.text(mapTrip, Fmt.km(t.curKm) + " km   ·   " + Fmt.dur(mins));
        if (sign != null) sign.set(App.I.nav.limit);
        if (gpsMsg != null) {
            String g = gpsText(l);
            U.text(gpsMsg, g);
            gpsMsg.setVisibility(g.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (radioName != null && radioPoll-- <= 0) {
            radioPoll = 3;
            updateRadio();
        }
    }

    /** Message quand le GPS ne donne plus de position : la vitesse et la carte ne sont alors plus à jour. */
    static String gpsText(LocationTracker l) {
        if (!l.permitted()) return "";
        if (l.gpsOff) return "GPS coupé dans les réglages d'Android";
        if (l.lastFixUptime == 0) return "Recherche du signal GPS…";
        long age = android.os.SystemClock.uptimeMillis() - l.lastFixUptime;
        return age > 3000 ? "Signal GPS perdu" : "";
    }

    private void updateRadio() {
        String pkg = App.I.apps.radioPkg();
        MediaController mc = App.I.media.controller(pkg);
        String title = mc == null ? "" : Media.title(mc);
        U.text(radioName, title.isEmpty() ? "Radio" : title);
        radioLabel.setVisibility(title.isEmpty() ? View.GONE : View.VISIBLE);
        boolean playing = mc == null || Media.isPlaying(mc);
        playIcon.setImageDrawable(U.dr(a, playing ? R.drawable.ic_pause : R.drawable.ic_play, Pal.WHITE));
    }

    @Override void refresh() {
        if (root == null) return;
        long now = Clock.now();
        clock.setText(Fmt.hhmm(now));
        Weather w = App.I.weather;
        weather.setText(w.has() && w.fresh() ? w.temp() + "°" : "");
        volumeChanged();
        lastSpeed = Integer.MIN_VALUE;
        tick();
    }

    void volumeChanged() {
        if (root == null) return;
        int v = App.I.vol.get(), mx = App.I.vol.max();
        if (volVal == null || volBar == null) return; // GPS en plein écran : pas de volume ici
        volVal.setText(String.valueOf(v));
        volBar.set(v / (float) mx);
    }
}
