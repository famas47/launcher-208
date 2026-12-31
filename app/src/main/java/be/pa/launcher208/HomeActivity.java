package be.pa.launcher208;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.util.List;

/** L'écran d'accueil (launcher). Une seule activité : on change de « page » sans rien recharger. */
public class HomeActivity extends Activity {
    static final int S_HOME = 0, S_APPS = 1, S_SETTINGS = 2, S_CONN = 3, S_TEST = 4;
    static final int REQ_LOC = 1, REQ_BT = 2, REQ_MAP = 3;

    private final Handler h = new Handler(Looper.getMainLooper());
    private FrameLayout root, content;
    private LinearLayout mainRow;
    private Rail rail;
    private final Screen[] screens = new Screen[5];
    private int screen = S_HOME;
    private DriveScreen drive;
    private NavSearch navSearch;
    private SoundWizard soundWizard;
    private boolean driving, resumed, nightNow;
    private final DriveRule rule = new DriveRule();
    private int lastMinute = -1;
    private boolean firstFrameDone;
    private static java.lang.ref.WeakReference<HomeActivity> live;
    /** Vrai quand l'écran d'accueil est devant (pour ne pas ouvrir CarPlay par-dessus une autre appli). */
    static volatile boolean visible;
    private long createdAt;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        createdAt = SystemClock.uptimeMillis();
        App.mark("activité créée");
        // les touches volume de l'autoradio règlent la musique quand l'accueil est affiché
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        // Une seule page d'accueil à la fois : si Android en crée une deuxième (par exemple ouverte une fois
        // depuis la liste des applis, puis bouton accueil), l'ancienne est fermée pour ne pas garder deux écrans en mémoire.
        HomeActivity old = live != null ? live.get() : null;
        // (seulement une autre page encore vivante dans une autre tâche : jamais celle qu'Android est en train de reconstruire)
        if (old != null && old != this && !old.isFinishing() && !old.isDestroyed() && old.getTaskId() != getTaskId()) old.finish();
        live = new java.lang.ref.WeakReference<>(this);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        nightNow = App.I.night.isNight(Clock.now());
        Pal.set(nightNow);
        root = new FrameLayout(this);
        build();
        App.mark("interface construite");
        setContentView(root);
        applyWindow();
        root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                if (!firstFrameDone) {
                    firstFrameDone = true;
                    if (App.firstFrameMs < 0) {
                        // Si Android avait déjà lancé l'appli en arrière-plan (pour un de ses services) bien avant
                        // d'afficher l'accueil, on mesure depuis l'ouverture de l'accueil et non depuis ce lancement-là.
                        long from = createdAt - App.appReady > 300 ? createdAt : App.processStart;
                        App.firstFrameMs = SystemClock.uptimeMillis() - from;
                    }
                    App.mark("première image prête à dessiner");
                    h.post(afterFirstFrame);
                }
                return true;
            }
        });
    }

    /** Tout ce qui n'est pas nécessaire pour afficher le premier écran est fait ensuite. */
    private final Runnable afterFirstFrame = new Runnable() {
        @Override public void run() {
            App.I.apps.onLoaded = new Runnable() {
                @Override public void run() {
                    for (Screen s : screens) if (s != null) s.refresh();
                    maybeOpenCarplayAtStart();
                }
            };
            App.I.apps.load();
            App.I.night.onChange = new Runnable() {
                @Override public void run() { checkNight(); }
            };
            App.I.night.start();
            App.I.weather.onUpdate = new Runnable() {
                @Override public void run() { refreshAll(); }
            };
            LauncherService.start(HomeActivity.this);
            if (!App.I.loc.permitted()) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
            }
            App.I.weather.maybeRefresh(HomeActivity.this);
            CarView.preload(HomeActivity.this);
            h.postDelayed(prewarmDrive, 4000);
            App.mark("tâches d'après la première image lancées");
        }
    };

    /**
     * Quelques secondes après le démarrage, quand rien ne bouge : l'écran de conduite est préparé une fois
     * hors de l'écran puis jeté. Les polices en grande taille et le code sont alors déjà chargés, et la
     * toute première entrée en mode conduite est aussi fluide que les suivantes.
     */
    private final Runnable prewarmDrive = new Runnable() {
        @Override public void run() {
            if (driving || !resumed || isFinishing() || root.getWidth() == 0) return;
            long t = SystemClock.uptimeMillis();
            try {
                DriveScreen d = new DriveScreen(HomeActivity.this);
                View v = d.view();
                d.refresh();
                d.tick();
                v.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
                v.layout(0, 0, root.getWidth(), root.getHeight());
                d.destroy();
            } catch (Throwable ignored) {
            }
            App.mark("mode conduite préparé en " + (SystemClock.uptimeMillis() - t));
        }
    };

    private void maybeOpenCarplayAtStart() {
        long boot = bootId();
        if (boot == P.l(P.LAST_BOOT, -1)) return;
        P.put(P.LAST_BOOT, boot);
        if (SystemClock.elapsedRealtime() > 10L * 60000L) return; // seulement juste après l'allumage
        if (P.btAuto()) startBluetooth();
        int mode = P.carplayAuto();
        if (mode == PhoneWatch.AUTO_BOOT) openCarplayAtStart("ouvert au démarrage");
        else if (mode == PhoneWatch.AUTO_PHONE) watchPhoneAtStart();
    }

    /**
     * Bluetooth allumé tout de suite (il l'est en général déjà : l'appli l'allume dès son lancement).
     * S'il manque l'autorisation, on la demande ; si Android refuse quand même, il propose de l'allumer (un toucher).
     */
    private void startBluetooth() {
        int r = BtPower.ensureOn(this);
        if (r == BtPower.NO_PERMISSION && Build.VERSION.SDK_INT >= 31) {
            requestPerm(android.Manifest.permission.BLUETOOTH_CONNECT, REQ_BT);
        } else if (r == BtPower.REFUSED) {
            askBluetoothOn();
        }
    }

    @android.annotation.SuppressLint("MissingPermission") // seulement après un refus d'allumer, donc autorisation donnée
    private void askBluetoothOn() {
        try {
            startActivity(new Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE));
            BtPower.last += " · demande d'allumage affichée";
        } catch (Exception ignored) { }
    }

    /**
     * Comme le logiciel d'origine : CarPlay ne s'ouvre PAS au démarrage, seulement quand ton iPhone se connecte.
     * Il s'est peut-être connecté avant que le launcher soit prêt : on vérifie à 8 s puis à 28 s.
     */
    private void watchPhoneAtStart() {
        App.I.main.postDelayed(new Runnable() {
            @Override public void run() {
                if (BtPower.isOn(App.I)) {
                    if (PhoneWatch.lastAction.isEmpty()) PhoneWatch.lastAction = "Bluetooth allumé : en attente de ton iPhone";
                    PhoneWatch.checkConnected(App.I);
                    App.I.main.postDelayed(new Runnable() {
                        @Override public void run() { PhoneWatch.checkConnected(App.I); }
                    }, 20000);
                } else {
                    PhoneWatch.lastAction = "Bluetooth éteint (" + BtPower.last + ")";
                }
            }
        }, 8000);
    }

    private void openCarplayAtStart(String why) {
        if (!visible) { PhoneWatch.lastAction = why + " (annulé : une autre appli est à l'écran)"; return; }
        String pkg = App.I.apps.carplayPkg();
        if (pkg.isEmpty()) return;
        if (App.I.apps.launch(this, pkg)) {
            PhoneWatch.lastAction = why;
            if (LauncherService.I != null) LauncherService.I.carplayOpened();
        }
    }

    private long bootId() {
        if (Build.VERSION.SDK_INT >= 24) {
            try { return Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT); } catch (Exception ignored) { }
        }
        return (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 120000L; // à 2 min près
    }

    // ---------- Construction ----------
    private void build() {
        for (Screen s : screens) if (s != null) s.destroy();
        for (int i = 0; i < screens.length; i++) screens[i] = null;
        if (drive != null) { drive.onHide(); drive.destroy(); drive = null; }
        boolean navOpen = navSearch != null && navSearch.view().getParent() != null;
        if (navSearch != null) { navSearch.destroy(); navSearch = null; }
        if (soundWizard != null) { soundWizard.destroy(); soundWizard = null; }
        root.removeAllViews();
        root.setBackgroundColor(Pal.bg);
        mainRow = U.row(this);
        mainRow.setGravity(0);
        U.pad(mainRow, 16, 16, 16, 16);
        rail = new Rail(this);
        mainRow.addView(rail.view(), U.lp(U.s(84), U.M));
        mainRow.addView(U.gap(this, 16, 1));
        content = new FrameLayout(this);
        mainRow.addView(content, U.lpW(1));
        root.addView(mainRow, new FrameLayout.LayoutParams(U.M, U.M));
        showScreen(screen);
        if (driving) {
            driving = false;
            enterDrive();
        }
        if (navOpen) openNav();
    }

    // ---------- Navigation ----------
    /** Écran « Aller à » (recherche d'une destination), par-dessus tout le reste. */
    /** Bouton « Réactiver » du mode sans échec : la carte et la navigation remarchent tout de suite. */
    void resumeSafeMode() {
        CrashLog.resume();
        App.I.nav.init();
        rebuildForSettings();
    }

    void openNav() {
        if (CrashLog.navPaused()) {
            Toast.makeText(this, "Navigation en pause (mode sans échec) : touche le bandeau orange de l'accueil pour la réactiver",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (navSearch == null) navSearch = new NavSearch(this);
        View v = navSearch.view();
        if (v.getParent() == null) root.addView(v, new FrameLayout.LayoutParams(U.M, U.M));
        v.bringToFront();
        navSearch.onShow();
    }

    void closeNav() {
        if (navSearch != null && navSearch.view().getParent() != null) root.removeView(navSearch.view());
    }

    boolean navOpen() { return navSearch != null && navSearch.view().getParent() != null; }

    // ---------- Assistant « Régler le son » ----------
    void openSoundWizard() {
        if (soundWizard == null) soundWizard = new SoundWizard(this);
        View v = soundWizard.view();
        if (v.getParent() == null) root.addView(v, new FrameLayout.LayoutParams(U.M, U.M));
        v.bringToFront();
        soundWizard.onShow();
    }

    void closeSoundWizard() {
        if (soundWizard != null && soundWizard.view().getParent() != null) root.removeView(soundWizard.view());
        if (screens[S_SETTINGS] != null) screens[S_SETTINGS].refresh();
    }

    boolean soundWizardOpen() { return soundWizard != null && soundWizard.view().getParent() != null; }

    /** Navigation démarrée : on passe en mode conduite pour voir le trajet sur la carte. */
    void showNavigation() {
        if (!driving) {
            rule.entered(false);
            enterDrive();
        } else if (drive != null) drive.refresh();
    }

    Screen screen(int i) {
        if (screens[i] == null) {
            switch (i) {
                case S_HOME: screens[i] = new HomeScreen(this); break;
                case S_APPS: screens[i] = new AppsScreen(this); break;
                case S_SETTINGS: screens[i] = new SettingsScreen(this); break;
                case S_CONN: screens[i] = new ConnScreen(this); break;
                default: screens[i] = new TestScreen(this); break;
            }
        }
        return screens[i];
    }

    void showScreen(int i) {
        if (screens[screen] != null && screen != i) screens[screen].onHide();
        screen = i;
        content.removeAllViews();
        Screen s = screen(i);
        View v = s.view();
        if (v.getParent() != null) ((android.view.ViewGroup) v.getParent()).removeView(v);
        content.addView(v, new FrameLayout.LayoutParams(U.M, U.M));
        rail.select(i);
        s.onShow();
    }

    int current() { return screen; }

    HomeScreen home() { return (HomeScreen) screen(S_HOME); }

    void refreshAll() {
        Screen s = screens[screen];
        if (s != null) s.refresh();
        if (drive != null && driving) drive.refresh();
    }

    /** Thème jour/nuit : on reconstruit l'interface (une fois au coucher du soleil, invisible). */
    void checkNight() {
        boolean n = App.I.night.isNight(Clock.now());
        if (n != nightNow) {
            nightNow = n;
            Pal.set(n);
            build();
            applyWindow();
        }
    }

    void rebuildForSettings() {
        Pal.set(nightNow = App.I.night.isNight(Clock.now()));
        build();
        applyWindow();
    }

    private void applyWindow() {
        Window w = getWindow();
        w.setStatusBarColor(Pal.bg);
        w.setNavigationBarColor(Pal.bg);
        int f = 0;
        if (P.fullscreen()) {
            f = View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
        } else if (!Pal.night) {
            f = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        }
        w.getDecorView().setSystemUiVisibility(f);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyWindow();
    }

    // ---------- Mode conduite ----------
    void enterDrive() {
        if (driving) return;
        driving = true;
        App.I.droveThisContact = true;
        App.mark("conduite : début");
        if (drive == null) drive = new DriveScreen(this);
        View v = drive.view();
        App.mark("conduite : écran construit");
        if (v.getParent() == null) root.addView(v, new FrameLayout.LayoutParams(U.M, U.M));
        mainRow.setVisibility(View.GONE);
        drive.onShow();
    }

    void exitDrive() {
        if (!driving) return;
        driving = false;
        if (drive != null) {
            drive.onHide();
            root.removeView(drive.view());
            drive.destroy();
            drive = null;
        }
        mainRow.setVisibility(View.VISIBLE);
        Screen s = screens[screen];
        if (s != null) s.refresh();
    }

    boolean driving() { return driving; }

    /** Bouton « Accueil » du mode conduite. */
    void leaveDriveByHand() {
        rule.leftByHand();
        exitDrive();
    }

    private void driveLogic() {
        if (!P.drive()) { if (driving) exitDrive(); return; }
        // affiché pendant ce contact (même s'il était déjà affiché quand le contact a été remis)
        if (driving) App.I.droveThisContact = true;
        rule.setEnterKmh(P.driveKmh());
        int r = rule.tick(driving, App.I.speed(), SystemClock.uptimeMillis(), App.I.sinceContact(),
                P.driveAfter(), App.I.droveThisContact, P.driveReturn());
        if (r == DriveRule.ENTER_SPEED || r == DriveRule.ENTER_TIMER) {
            rule.entered(r == DriveRule.ENTER_SPEED);
            App.mark(r == DriveRule.ENTER_SPEED ? "conduite : vitesse" : "conduite : minuteur après le contact");
            enterDrive();
        } else if (r == DriveRule.EXIT && !App.I.nav.active) {
            // pendant une navigation, le mode conduite reste affiché même à l'arrêt
            exitDrive();
        }
    }

    // ---------- Tic chaque seconde (seulement quand l'accueil est visible) ----------
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            // une erreur dans une seconde ne doit pas arrêter l'horloge, la vitesse et le mode conduite
            try {
                driveLogic();
                int m = (int) (Clock.now() / 60000L);
                if (m != lastMinute) {
                    lastMinute = m;
                    checkNight();
                    App.I.weather.maybeRefresh(HomeActivity.this);
                    refreshAll();
                }
                if (driving && drive != null) drive.tick();
                else {
                    Screen s = screens[screen];
                    if (s != null) s.tick();
                }
            } catch (Throwable t) {
                if (t instanceof OutOfMemoryError) throw (OutOfMemoryError) t;
                CrashLog.soft("tic de l'accueil", t);
            }
            h.postDelayed(this, 1000);
        }
    };

    private final Runnable onDoors = new Runnable() {
        @Override public void run() {
            if (screens[S_HOME] != null) home().doorsChanged();
        }
    };

    private final Runnable onVolume = new Runnable() {
        @Override public void run() {
            if (screens[S_HOME] != null) home().volumeChanged();
            if (drive != null) drive.volumeChanged();
        }
    };

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        visible = true;
        App.I.doors.add(onDoors);
        App.I.vol.add(onVolume);
        lastMinute = -1;
        h.removeCallbacks(tick);
        h.post(tick);
        if (screens[screen] != null) screens[screen].onShow();
        if (drive != null && driving) drive.onShow();
        if (firstFrameDone) {
            LauncherService.start(this);
            CarView.preload(this); // ne fait rien si les vues sont déjà en mémoire
        }
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Envoyé seulement quand l'autoradio manque vraiment de mémoire et que l'accueil est caché.
        if (level >= TRIM_MEMORY_BACKGROUND && !resumed) CarView.trim();
    }

    @Override protected void onPause() {
        visible = false;
        resumed = false;
        h.removeCallbacks(tick);
        App.I.doors.remove(onDoors);
        App.I.vol.remove(onVolume);
        if (screens[screen] != null) screens[screen].onHide();
        if (drive != null && driving) drive.onHide();
        super.onPause();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (BuildConfig.TEST_HOOKS && intent != null && intent.getExtras() != null) { testHook(intent); return; }
        // Bouton « accueil » pressé alors qu'on est déjà dans le launcher : retour à la page principale.
        if (!driving && screen != S_HOME) showScreen(S_HOME);
        else if (!driving && screens[S_HOME] != null) home().tab(0);
    }

    /** Ordres du test automatique sur émulateur (verifier.yml). N'existe pas dans l'APK installé dans la voiture. */
    private void testHook(Intent i) {
        if (i.hasExtra("test_theme")) { P.put(P.THEME, i.getIntExtra("test_theme", 0)); rebuildForSettings(); }
        if (i.hasExtra("test_carplay")) P.put(P.PKG_CARPLAY, i.getStringExtra("test_carplay"));
        if (i.hasExtra("test_ecran")) showScreen(i.getIntExtra("test_ecran", S_HOME));
        if (i.hasExtra("test_onglet")) { showScreen(S_HOME); home().tab(i.getIntExtra("test_onglet", 0)); }
        if (i.hasExtra("test_porte")) App.I.doors.set(i.getIntExtra("test_porte", 0), "test automatique");
        if (i.hasExtra("test_ecart_compteur")) P.put(P.SPEED_OFFSET, i.getIntExtra("test_ecart_compteur", 3));
        if (i.hasExtra("test_vitesse")) {
            App.I.simSpeed = i.getIntExtra("test_vitesse", -1);
            if (App.I.simSpeed < 0) exitDrive();
        }
        if (i.hasExtra("test_trajets")) {
            // trois trajets d'exemple aujourd'hui et quelques-uns les jours d'avant (test de l'affichage)
            long day = 86400000L, now = Clock.now(), today = now - Fmt.minuteOfDay(now) * 60000L;
            float[][] ex = {{7 * 60 + 24, 34, 14.2f, 92}, {12 * 60 + 10, 11, 4.1f, 70}, {17 * 60 + 45, 7, 4.7f, 50}};
            for (int d = 6; d >= 0; d--) {
                for (int k = 0; k < (d == 0 ? 3 : 1 + d % 3); k++) {
                    long st = today - d * day + (long) ex[k][0] * 60000L;
                    if (st + (long) ex[k][1] * 60000L > now) continue;
                    App.I.trips.add(new TripStore.Trip(st, st + (long) ex[k][1] * 60000L, ex[k][2] * (1 + d % 2), ex[k][3]));
                }
            }
            showScreen(S_HOME);
            home().tab(1);
        }
        if (i.hasExtra("test_bt")) BtPower.ensureOn(this);
        if (i.hasExtra("test_ecoute")) {
            VolumeSpy.start(this);
            App.mark("ecoute volume demarree");
        }
        if (i.hasExtra("test_ecoute_resultat")) {
            android.util.Log.i("Test208", "ecoute volume : " + VolumeSpy.text().replace("\n", " | "));
        }
        if (i.hasExtra("test_carte_vue")) P.put(P.MAP_VIEW, i.getIntExtra("test_carte_vue", 0));
        if (i.hasExtra("test_carte_couleurs")) P.put(P.MAP_COLORS, i.getIntExtra("test_carte_couleurs", 0));
        if (i.hasExtra("test_kmh")) P.put(P.DRIVE_KMH, i.getIntExtra("test_kmh", 1));
        if (i.hasExtra("test_vol_methode")) P.put(P.VOL_METHOD, i.getIntExtra("test_vol_methode", 0));
        if (i.hasExtra("test_vol_pas")) App.I.vol.step(i.getIntExtra("test_vol_pas", 1));
        if (i.hasExtra("test_conduite_apres")) P.put(P.DRIVE_AFTER, i.getIntExtra("test_conduite_apres", 0));
        if (i.hasExtra("test_retour")) P.put(P.DRIVE_RETURN, i.getIntExtra("test_retour", 60));
        if (i.hasExtra("test_contact")) { // contact mis il y a N secondes (nouveau démarrage)
            App.I.contactOn();
            App.I.contactAt -= i.getIntExtra("test_contact", 0) * 1000L;
        }
        if (i.hasExtra("test_quitter")) leaveDriveByHand();
        if (i.hasExtra("test_nav_chercher")) { openNav(); if (navSearch != null) navSearch.testType(i.getStringExtra("test_nav_chercher")); }
        if (i.hasExtra("test_nav_choisir") && navSearch != null) navSearch.testPick(i.getIntExtra("test_nav_choisir", 0));
        if (i.hasExtra("test_nav_demarrer") && navSearch != null) navSearch.testStart();
        if (i.hasExtra("test_nav_ouvrir")) openNav();
        if (i.hasExtra("test_nav_arreter")) App.I.nav.stop();
        if (i.hasExtra("test_3d_fixe")) Drive3D.auto = i.getIntExtra("test_3d_fixe", 1) == 1 ? 0 : 1;
        if (i.hasExtra("test_meteo")) MiniMap.testWeather = i.getIntExtra("test_meteo", -1);
        if (i.hasExtra("test_profonde")) P.put(P.DEEP_NIGHT, i.getIntExtra("test_profonde", 0) == 1);
        if (i.hasExtra("test_bandes")) {
            Guide.Lane w = new Guide.Lane();
            w.turns = new int[]{Lanes.LEFT, Lanes.THROUGH, Lanes.THROUGH | Lanes.RIGHT};
            w.ok = new boolean[]{false, true, true};
            Nav.testLanes = i.getIntExtra("test_bandes", 0) == 1 ? w : null;
        }
        if (i.hasExtra("test_mois")) MiniMap.testMonth = i.getIntExtra("test_mois", -1);
        if (i.hasExtra("test_soleil")) MiniMap.testSun = new double[]{i.getIntExtra("test_soleil_az", 240), i.getIntExtra("test_soleil", 1)};
        if (i.hasExtra("test_3d_cran")) P.put(P.LEVEL_3D, i.getIntExtra("test_3d_cran", 0));
        if (i.hasExtra("test_3d")) { P.put(P.VIEW_3D, i.getIntExtra("test_3d", 1) == 1); rebuildForSettings(); }
        if (i.hasExtra("test_3d_telecharger")) App.I.data3d.download(this);
        if (i.hasExtra("test_nav_telecharger")) App.I.navData.download(this);
        if (i.hasExtra("test_plantage")) {
            int k = i.getIntExtra("test_plantage", 1);
            if (k == 1) root.post(new Runnable() {
                @Override public void run() { throw new RuntimeException("Plantage volontaire (test)"); }
            });
            else if (k == 2) new Thread(new Runnable() {
                @Override public void run() { throw new IllegalStateException("Erreur volontaire en arrière-plan (test)"); }
            }, "test-erreur").start();
            else if (k == 3) root.post(new Runnable() {
                @Override public void run() { MiniMap.testCrash(); }
            });
        }
        if (i.hasExtra("test_sans_echec") && i.getIntExtra("test_sans_echec", 0) == 0) resumeSafeMode();
        if (i.hasExtra("test_plantages_effacer")) CrashLog.clear();
        if (i.hasExtra("test_gps_chaos")) android.util.Log.i("Test208", "chaos GPS : " + DriveSim.chaos());
        if (i.hasExtra("test_son")) {
            int v = i.getIntExtra("test_son", 1);
            if (v == 1) { openSoundWizard(); soundWizard.begin(); }
            else if (soundWizard != null && soundWizardOpen()) soundWizard.close();
        }
        if (i.hasExtra("test_son_fait") && soundWizard != null) soundWizard.listenDone();
        if (i.hasExtra("test_son_reponse") && soundWizard != null) soundWizard.answer(i.getIntExtra("test_son_reponse", 0) == 1);
        if (i.hasExtra("test_reactivite")) P.put(P.SPEED_REACT, i.getIntExtra("test_reactivite", 1));
        if (i.hasExtra("test_simu")) DriveSim.start(i.getIntExtra("test_simu", 1), i.getIntExtra("test_simu_ecart", 0) == 1,
                i.getIntExtra("test_simu_retard", 0), i.getIntExtra("test_simu_nmea", 0) == 1, i.getIntExtra("test_simu_panne", 0));
        if (i.hasExtra("test_simu_stop")) DriveSim.stopNow();
        if (i.hasExtra("test_coller")) P.put(P.MAP_SNAP, i.getIntExtra("test_coller", 1) == 1);
        if (i.hasExtra("test_maj")) App.I.upd.check(this);
        if (i.hasExtra("test_carte")) {
            if (i.getIntExtra("test_carte", 0) == 1) App.I.mapdl.download(this);
            else App.I.mapdl.cancel();
        }
        if (i.hasExtra("test_meteo")) { P.put(P.W_TIME, 0L); App.I.weather.maybeRefresh(this); }
        if (i.hasExtra("test_etat")) {
            android.util.Log.i("Test208", "etat maj=" + App.I.upd.status + " | carte=" + App.I.mapdl.status + " " + (App.I.mapdl.done >> 10)
                    + " Ko | meteo=" + (App.I.weather.fresh() ? App.I.weather.temp() + "°" : "aucune") + " | heure_suspecte=" + Clock.suspicious()
                    + " | ecart_internet_s=" + (Net.offset() / 1000) + " | tls=" + Net.lastTlsFix + " | conduite=" + driving + " | contact_s=" + (App.I.sinceContact() / 1000)
                    + " | apres_min=" + P.driveAfter() + " | attente_arret=" + rule.waitingAfterHand()
                    + " | kmh=" + P.driveKmh() + " | vitesse_affichee=" + App.I.speedShown() + " ecart_compteur=" + P.speedOffset() + " | plantages=" + CrashLog.count() + " evitees=" + CrashLog.softCount()
                    + " pause=" + (CrashLog.safeMode() ? CrashLog.pausedText().replace(' ', '_') : "non")
                    + " gps_coupe=" + (App.I.loc.gpsOff ? "oui" : "non") + " gps_sauts=" + App.I.loc.jumps + " gps_impossibles=" + App.I.loc.badFixes + " gps_relances=" + App.I.loc.restarts
                    + " | vol=" + App.I.vol.get() + "/" + App.I.vol.max() + " methode=" + P.volMethod() + " canal=" + P.volStream()
                    + " trouve=" + P.volFound() + " assistant=" + (soundWizardOpen() ? soundWizard.state() : -1)
                    + " fixe=" + App.I.vol.fixed() + " err=" + App.I.vol.lastError + " | carplay_auto=" + P.carplayAuto()
                    + " | bt=" + (BtPower.present(this) ? (BtPower.isOn(this) ? "on" : "off") : "absent") + " btlast=" + BtPower.last
                    + " | cp_action=" + PhoneWatch.lastAction + " | cap=" + Math.round(App.I.loc.bearing)
                    + " | gps_hz=" + String.format(java.util.Locale.ROOT, "%.1f", App.I.loc.fixRate()) + " | carte_stats=" + MiniMap.statsNow()
                    + " | vue3d=" + (MiniMap.real3d(this) ? "oui" : "non") + " cran=" + P.level3d() + " dl3d=" + App.I.data3d.status + " " + (App.I.data3d.done >> 20) + "/" + (App.I.data3d.total >> 20) + (App.I.data3d.running ? " (en cours)" : "")
                    + " | nav=" + (App.I.nav.active ? App.I.nav.dest.name + " reste " + Math.round(App.I.nav.remainingM) + " m "
                    + Math.round(App.I.nav.remainingS) + " s etat=" + App.I.nav.state + " prochaine=" + (App.I.nav.next == null ? "-" : App.I.nav.next.action
                    + " dans " + Math.round(App.I.nav.nextM) + " m") + " recalculs=" + App.I.nav.reroutes : "non") + " | nav_donnees=" + NavData.available(this)
                    + " | limite=" + App.I.nav.limit + " | voix=" + NavVoice.last
                    + " | nav_dl=" + App.I.navData.status + " " + (App.I.navData.done >> 20) + "/" + (App.I.navData.total >> 20) + " Mo"
                    + (App.I.navData.running ? " (en cours)" : ""));
        }
        if (i.hasExtra("test_info")) root.post(new Runnable() {
            @Override public void run() { testLog(root); }
        });
    }

    /** Le test automatique lit dans le journal où se trouve la voiture à l'écran (pour la faire tourner au doigt). */
    private static void testLog(View v) {
        if (v instanceof CarView && v.isShown()) {
            int[] p = new int[2];
            v.getLocationOnScreen(p);
            android.util.Log.i("Test208", "voiture " + p[0] + " " + p[1] + " " + v.getWidth() + " " + v.getHeight());
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int k = 0; k < g.getChildCount(); k++) testLog(g.getChildAt(k));
        }
    }

    /** Écoute du volume (mode test) : note les touches que l'autoradio envoie. */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        VolumeSpy.onKey(e);
        SoundWizard.onKey(e);
        return super.dispatchKeyEvent(e);
    }

    @Override public void onBackPressed() {
        if (soundWizardOpen()) { soundWizard.close(); return; }
        if (navOpen()) { navSearch.close(); return; }
        if (screen == S_CONN || screen == S_TEST) showScreen(S_SETTINGS);
        else if (screen != S_HOME) showScreen(S_HOME);
        else if (screens[S_HOME] != null) home().tab(0);
    }

    @Override protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        for (Screen s : screens) if (s != null) s.destroy();
        if (drive != null) drive.destroy();
        if (navSearch != null) navSearch.destroy();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_LOC && App.I.loc.permitted()) {
            LauncherService.start(this);
            App.I.loc.start();
        }
        if (req == REQ_BT && PhoneWatch.permitted(this) && P.btAuto()) {
            // autorisation donnée : on allume le Bluetooth maintenant et on cherche l'iPhone
            if (BtPower.ensureOn(this) == BtPower.REFUSED) askBluetoothOn();
            if (P.carplayAuto() == PhoneWatch.AUTO_PHONE) watchPhoneAtStart();
        }
        refreshAll();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_MAP && res == RESULT_OK && data != null && data.getData() != null) {
            App.I.mapdl.importFrom(this, data.getData());
            refreshAll();
        }
    }

    // ---------- Actions communes ----------
    void openCarplay() {
        String pkg = App.I.apps.carplayPkg();
        if (App.I.apps.launch(this, pkg)) {
            if (LauncherService.I != null) LauncherService.I.carplayOpened();
        } else {
            Toast.makeText(this, "Choisis l'application CarPlay (S-Play)", Toast.LENGTH_LONG).show();
            chooseApp("Application CarPlay", P.PKG_CARPLAY, null);
        }
    }

    void openRole(String key, int cat, String title) {
        String pkg = App.I.apps.pkgFor(key, cat);
        if (!App.I.apps.launch(this, pkg)) {
            Toast.makeText(this, "Choisis l'application « " + title + " »", Toast.LENGTH_LONG).show();
            chooseApp(title, key, null);
        }
    }

    /** Liste des applications pour choisir celle d'un rôle (CarPlay, radio...). */
    void chooseApp(String title, final String key, final Runnable done) {
        final List<AppsRepo.AppInfo> l = App.I.apps.list();
        if (l.isEmpty()) {
            Toast.makeText(this, "Liste des applications en cours de chargement…", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[l.size()];
        for (int i = 0; i < names.length; i++) names[i] = l.get(i).label;
        dialog().setTitle(title).setItems(names, new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int which) {
                P.put(key, l.get(which).pkg);
                refreshAll();
                if (done != null) done.run();
            }
        }).setNegativeButton("Annuler", null).show();
    }

    AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this, Pal.night ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert);
    }

    /** « Écran d'origine » : ouvre l'ancien écran d'accueil, ou le choix de l'écran par défaut. */
    void originalHome() {
        final List<android.content.pm.ResolveInfo> homes = App.I.apps.otherHomes();
        dialog().setTitle("Revenir à l'écran d'origine")
                .setMessage("Rien n'est effacé. Tu peux ouvrir l'écran d'origine juste une fois, ou le remettre comme écran d'accueil par défaut.")
                .setPositiveButton("Choisir l'écran par défaut", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        AppsRepo.openSettings(HomeActivity.this, Settings.ACTION_HOME_SETTINGS);
                    }
                })
                .setNeutralButton("Ouvrir une fois", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (homes.isEmpty()) {
                            Toast.makeText(HomeActivity.this, "Écran d'origine introuvable", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        android.content.pm.ActivityInfo ai = homes.get(0).activityInfo;
                        try {
                            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                                    .setClassName(ai.packageName, ai.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        } catch (Exception e) {
                            Toast.makeText(HomeActivity.this, "Impossible d'ouvrir l'écran d'origine", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Annuler", null).show();
    }

    void pickMapFile() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            startActivityForResult(i, REQ_MAP);
        } catch (Exception e) {
            java.io.File f = MapDl.findOnUsb();
            if (f != null) App.I.mapdl.importFile(this, f);
            else Toast.makeText(this, "Mets belgium.map à la racine de la clé USB, puis réessaie", Toast.LENGTH_LONG).show();
        }
    }

    void requestPerm(String perm, int req) { requestPermissions(new String[]{perm}, req); }

    static Uri pkgUri(String p) { return Uri.parse("package:" + p); }
}
