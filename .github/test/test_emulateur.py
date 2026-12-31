#!/usr/bin/env python3
"""
Test automatique du launcher sur un émulateur Android 1280x720 (lancé par .github/workflows/verifier.yml).

Il installe l'APK de test, mesure le démarrage, fait tourner la voiture au doigt, ouvre les portières,
passe sur tous les écrans, simule la conduite avec la vraie carte de Belgique, teste la bulle de volume,
cherche les fuites de mémoire, puis fouille le journal d'Android à la recherche du moindre plantage.

Pour juger la fluidité honnêtement : l'émulateur dessine sans carte graphique (tout au processeur),
donc chaque mesure sépare le travail de l'appli (fil principal) du dessin (fil de rendu), et on mesure
aussi une référence : l'appli Paramètres d'Android, sur le même émulateur.

Utilisation : test_emulateur.py <apk> <dossier-sortie> <api> [belgium.map]
"""
import os
import re
import statistics
import subprocess
import sys
import time

APK, OUT, API = sys.argv[1], sys.argv[2], int(sys.argv[3])
MAP = sys.argv[4] if len(sys.argv) > 4 else ''
PKG = 'be.pa.launcher208'
ACT = PKG + '/.HomeActivity'
SETTINGS = 'com.android.settings'
os.makedirs(OUT, exist_ok=True)
RES = open(os.path.join(OUT, 'resume.txt'), 'w', encoding='utf-8')
ROOT = False


def log(*a):
    s = ' '.join(str(x) for x in a)
    print(s, flush=True)
    RES.write(s + '\n')
    RES.flush()


def adb(cmd, timeout=180):
    try:
        r = subprocess.run('adb ' + cmd, shell=True, capture_output=True, text=True, timeout=timeout,
                           encoding='utf-8', errors='replace')
        return (r.stdout or '') + (r.stderr or '')
    except subprocess.TimeoutExpired:
        return 'DELAI DEPASSE'


def last(s):
    s = s.strip().splitlines()
    return s[-1] if s else '(rien)'


def phase(name):
    """Repère dans le journal d'Android, pour savoir pendant quelle étape un souci arrive."""
    adb('shell log -t Test208 "PHASE ' + name.replace('"', '') + '"')


def shot(name, wait=1.5):
    time.sleep(wait)
    try:
        png = subprocess.run('adb exec-out screencap -p', shell=True, capture_output=True, timeout=60).stdout
        with open(os.path.join(OUT, name + '.png'), 'wb') as f:
            f.write(png)
    except Exception as e:
        log('  capture impossible', name, e)


def hook(**kw):
    args = []
    for k, v in kw.items():
        # texte entre guillemets pour le shell de l'émulateur (les espaces restent dans le texte)
        args.append(('--es test_%s "\'%s\'"' % (k, v)) if isinstance(v, str) else ('--ei test_%s %d' % (k, v)))
    adb('shell am start -n %s %s' % (ACT, ' '.join(args)))


def pid():
    return adb('shell pidof ' + PKG).strip()


def swipe(x1, y1, x2, y2, ms):
    adb('shell input swipe %d %d %d %d %d' % (x1, y1, x2, y2, ms))


def gfx_reset(pkg=PKG):
    adb('shell dumpsys gfxinfo %s reset' % pkg)


def pct(v, p):
    v = sorted(v)
    return v[min(len(v) - 1, int(len(v) * p))] if v else 0


def frame_split(pkg):
    """Temps par image : travail de l'appli (fil principal) et dessin (fil de rendu + processeur graphique)."""
    t = adb('shell dumpsys gfxinfo %s framestats' % pkg)
    ui, rt = [], []
    for block in t.split('---PROFILEDATA---')[1::2]:
        rows = [r for r in block.strip().splitlines() if r.strip()]
        if len(rows) < 2:
            continue
        head = rows[0].strip().strip(',').split(',')
        ix = {h: i for i, h in enumerate(head)}
        need = ('Flags', 'HandleInputStart', 'SyncQueued', 'SyncStart', 'FrameCompleted')
        if not all(n in ix for n in need):
            continue
        for r in rows[1:]:
            c = r.strip().strip(',').split(',')
            try:
                if int(c[ix['Flags']]) != 0:
                    continue
                u = (int(c[ix['SyncQueued']]) - int(c[ix['HandleInputStart']])) / 1e6
                d = (int(c[ix['FrameCompleted']]) - int(c[ix['SyncStart']])) / 1e6
                if 0 <= u < 5000 and 0 <= d < 5000:
                    ui.append(u)
                    rt.append(d)
            except (ValueError, IndexError):
                pass
    return ui, rt


def gfx(label, pkg=PKG):
    t = adb('shell dumpsys gfxinfo ' + pkg)
    with open(os.path.join(OUT, 'fluidite_' + re.sub(r'\W+', '_', label) + '.txt'), 'w', encoding='utf-8') as f:
        f.write(t)

    def g(p):
        m = re.search(p, t)
        return m.group(1) if m else '?'
    ui, rt = frame_split(pkg)
    split = ''
    if ui:
        split = ' | appli : médiane %.1f ms (90 %% sous %.1f) ; dessin : médiane %.1f ms (90 %% sous %.1f)' % (
            statistics.median(ui), pct(ui, 0.9), statistics.median(rt), pct(rt, 0.9))
    log('  %s : %s images, lentes %s, médiane %s ms, 90 %% sous %s ms, 99 %% sous %s ms%s' % (
        label, g(r'Total frames rendered: (\d+)'), g(r'Janky frames: (\d+ \([\d.]+%\))'),
        g(r'50th percentile: (\d+)ms'), g(r'90th percentile: (\d+)ms'), g(r'99th percentile: (\d+)ms'), split))
    causes = []
    for key, name in (('Slow UI thread', 'appli trop lente'), ('Slow bitmap uploads', 'envoi d\'images'),
                      ('Slow issue draw commands', 'dessin trop long'), ('Frame deadline missed', 'image en retard'),
                      ('High input latency', 'toucher en retard')):
        m = re.search(r'Number %s: (\d+)' % key, t)
        if m and int(m.group(1)) > 0:
            causes.append('%s %s' % (name, m.group(1)))
    if causes:
        log('      causes signalées par Android : ' + ', '.join(causes))


def gc():
    """Force le ramasse-miettes avant de mesurer la mémoire (sinon on compte aussi les déchets)."""
    p = pid()
    if ROOT and p:
        adb('shell kill -10 ' + p)
        time.sleep(3)


def memory(label):
    gc()
    t = adb('shell dumpsys meminfo ' + PKG)
    with open(os.path.join(OUT, 'memoire_' + re.sub(r'\W+', '_', label) + '.txt'), 'w', encoding='utf-8') as f:
        f.write(t)
    m = re.search(r'TOTAL PSS:\s+(\d+)', t) or re.search(r'\n\s+TOTAL\s+(\d+)', t)
    gr = re.search(r'Graphics:\s+(\d+)', t)
    nat = re.search(r'Native Heap:\s+(\d+)', t)
    java = re.search(r'Java Heap:\s+(\d+)', t)
    views = re.search(r'\n\s+Views:\s+(\d+)', t)
    acts = re.search(r'Activities:\s+(\d+)', t)
    mb = lambda x: ('%.0f Mo' % (int(x.group(1)) / 1024)) if x else '?'
    log('  mémoire %s : total %s (Java %s, natif/images %s, graphique %s) ; vues %s, activités %s' % (
        label, mb(m), mb(java), mb(nat), mb(gr), views.group(1) if views else '?', acts.group(1) if acts else '?'))
    return int(m.group(1)) // 1024 if m else -1


def bubble_shown():
    return 'Bulle volume 208' in adb('shell dumpsys window windows')


def etat(label, wait=0):
    """Demande à l'appli son état (mise à jour, carte, météo, heure, conduite) et l'écrit dans le rapport."""
    if wait:
        time.sleep(wait)
    hook(etat=1)
    time.sleep(1.5)
    l = re.findall(r'etat (.*)', adb('logcat -d -s Test208:I'))
    log('  %s : %s' % (label, l[-1] if l else '(pas de réponse)'))
    return l[-1] if l else ''


def car_bounds():
    hook(info=1)
    time.sleep(1.5)
    t = adb('logcat -d -s Test208:I')
    m = re.findall(r'voiture (\d+) (\d+) (\d+) (\d+)', t)
    if m:
        return tuple(int(v) for v in m[-1])
    log('  (position de la voiture introuvable, valeur par défaut)')
    return 154, 120, 720, 360


log('=== Test du launcher sur émulateur Android (API %d) ===' % API)
log('Android', adb('shell getprop ro.build.version.release').strip())
log('Écran :', adb('shell wm size').strip().replace('\n', ' | '), '|', adb('shell wm density').strip().replace('\n', ' | '))
r = adb('root', 60)
time.sleep(3)
adb('wait-for-device', 120)
ROOT = adb('shell id -u').strip() == '0'
log('Mesure de mémoire après nettoyage :', 'oui' if ROOT else 'non (émulateur sans accès administrateur)')

# ---------- Installation et autorisations ----------
log('\n--- Installation ---')
adb('logcat -G 16M')
adb('logcat -c')
log(' ', last(adb('install -r -g "%s"' % APK, 300)))
for op in ('SYSTEM_ALERT_WINDOW', 'GET_USAGE_STATS'):
    adb('shell appops set %s %s allow' % (PKG, op))
adb('shell cmd notification allow_listener %s/%s.NotifListener' % (PKG, PKG))
log('  écran d\'accueil par défaut :', last(adb('shell cmd package set-home-activity ' + ACT)))
adb('shell settings put system screen_off_timeout 1800000')
# Le message d'Android « Viewing full screen / plein écran » (affiché une seule fois) cachait le haut des captures.
adb('shell settings put secure immersive_mode_confirmations confirmed')
adb('shell svc power stayon true')
adb('emu geo fix 3.9517 50.4542')  # Grand-Place de Mons

if MAP and os.path.exists(MAP):
    d = '/sdcard/Android/data/%s/files' % PKG
    adb('shell mkdir -p ' + d)
    log('  carte de Belgique copiée :', last(adb('push "%s" %s/belgium.map' % (MAP, d), 900)))

# ---------- Démarrage ----------
log('\n--- Démarrage à froid (appli complètement fermée), 3 essais ---')
phase('démarrage')
times = []
for k in range(3):
    adb('shell am start -W -a android.settings.SETTINGS')
    time.sleep(1)
    adb('shell am force-stop ' + PKG)
    time.sleep(1)
    t = adb('shell am start -W -n ' + ACT)
    m = re.search(r'TotalTime: (\d+)', t)
    times.append(int(m.group(1)) if m else -1)
    time.sleep(4)
log('  temps total mesuré par Android, du lancement à la première image : %s ms' % ', '.join(map(str, times)))
marks = re.findall(r'temps (.+?) (\d+) ms', adb('logcat -d -s Test208:I'))
if marks:
    log('  détail du dernier démarrage (depuis la création du processus) :')
    for what, ms in marks[-5:]:
        log('    %-45s %5s ms' % (what, ms))
hook(theme=1)  # jour pour les captures
time.sleep(2)
p0 = pid()
log('  numéro du processus :', p0)
shot('01-accueil', 3)
mem_home = memory('accueil (72 vues préchargées)')

pm_ = re.findall(r'mode conduite préparé en (\d+)', adb('logcat -d -s Test208:I'))
log('  écran de conduite préparé en avance (hors écran) :', (pm_[-1] + ' ms') if pm_ else 'pas encore')
phase('repos')
gfx_reset()
time.sleep(6)
gfx('accueil au repos 6 s (doit être presque 0 image)')

# ---------- Référence : l'appli Paramètres d'Android sur le même émulateur ----------
log('\n--- Référence : défilement dans Paramètres d\'Android (même émulateur) ---')
phase('référence')
adb('shell am start -W -a android.settings.SETTINGS')
time.sleep(2)
gfx_reset(SETTINGS)
for k in range(3):
    swipe(640, 600, 640, 150, 500)
    time.sleep(1)
    swipe(640, 150, 640, 600, 500)
    time.sleep(1)
gfx('Paramètres d\'Android (référence)', SETTINGS)
adb('shell am start -n ' + ACT)
time.sleep(2)

# ---------- Internet à la bonne date ----------
log('\n--- Internet (date juste) : météo, mise à jour, carte ---')
phase('internet')
hook(meteo=1)
hook(maj=1)
hook(carte=1)
etat('après 15 s', 15)
hook(carte=0)
time.sleep(2)

# ---------- Voiture 360° ----------
log('\n--- Voiture 360° au doigt ---')
phase('voiture')
x, y, w, h = car_bounds()
cx, cy = x + w // 2, y + h // 2
log('  voiture à l\'écran : x=%d y=%d, %dx%d' % (x, y, w, h))
time.sleep(1)
gfx_reset()
for k in range(2):
    swipe(cx - w // 3, cy, cx + w // 3, cy, 1400)   # glisser lentement vers la droite
    time.sleep(1)
    swipe(cx + w // 3, cy, cx - w // 3, cy, 1400)   # puis vers la gauche
    time.sleep(1)
swipe(cx - w // 4, cy, cx + w // 4, cy, 120)        # lancer d'un coup sec (élan)
time.sleep(2.5)
swipe(cx + w // 4, cy, cx - w // 4, cy, 120)
time.sleep(2.5)
gfx('rotation de la voiture')
swipe(cx - w // 3, cy, cx, cy, 700)
shot('02-voiture-tournee', 1.5)

# ---------- Portières ----------
log('\n--- Portières (simulation CAN) ---')
phase('portières')
gfx_reset()
hook(porte=1)
shot('03-porte-conducteur', 2.5)
hook(porte=0)
shot('04-porte-fermee-retour', 2.5)
hook(porte=16)
shot('05-coffre', 2.5)
hook(porte=2)
shot('06-porte-passager', 2.5)
hook(porte=0)
time.sleep(2.5)
gfx('portières (rotation automatique)')

# ---------- Écrans ----------
log('\n--- Tous les écrans ---')
phase('écrans')
hook(onglet=1); shot('07-trajets')
hook(onglet=2); shot('08-entretien')
hook(onglet=0)
gfx_reset()
hook(ecran=1); shot('09-applications', 2.5)
swipe(700, 550, 700, 200, 400); shot('09b-applications-defilement', 1.5)
hook(ecran=2); shot('10-reglages')
swipe(700, 600, 700, 150, 500); shot('10b-reglages-bas', 1.5)
swipe(700, 600, 700, 150, 500); shot('10c-reglages-fin', 1.5)
hook(ecran=3); shot('11-connexions')
hook(ecran=4); shot('12-mode-test', 2.5)
swipe(700, 600, 700, 150, 500); shot('12b-mode-test-bas', 1.5)
gfx('changement d\'écrans et défilement')
hook(ecran=0)
time.sleep(1)

# ---------- Mode conduite avec la carte ----------
log('\n--- Mode conduite (50 km/h simulés, GPS qui avance dans Mons) ---')
phase('conduite')
hook(vitesse=50)
time.sleep(3)
gfx_reset()
lat, lon = 50.4542, 3.9517
for k in range(20):                        # environ 14 m par seconde vers l'est
    lon += 0.000197
    adb('emu geo fix %.6f %.6f' % (lon, lat))
    time.sleep(1)
gfx('conduite avec minimap')
dm = re.findall(r'temps (conduite : .+?) (\d+) ms', adb('logcat -d -s Test208:I'))
if len(dm) >= 2:
    log('  passage en mode conduite (fil principal) :')
    t0 = int(dm[-4][1]) if len(dm) >= 4 else int(dm[0][1])
    for what, ms in dm[-4:]:
        log('    %-35s +%d ms' % (what, int(ms) - t0))
shot('13-conduite', 0.5)
rues = re.findall(r'Test208\s*: (rue .*)', adb('logcat -d -s Test208:I'))

log('  noms de rue trouvés pendant le trajet (position, sens, choix | candidates distance/note) :')
for l_ in rues[-6:]:
    log('    ' + l_[:400])
memory('conduite avec la carte')
# ---------- Les 3 vues de la carte (3D par défaut, à plat, nord en haut) + couleurs de nuit forcées ----------
for vue, couleurs, nom in ((1, 0, 'a-plat'), (2, 0, 'nord-en-haut'), (0, 2, '3d-nuit-forcee')):
    hook(vitesse=-1)
    time.sleep(1.5)
    hook(carte_vue=vue, carte_couleurs=couleurs)
    hook(vitesse=50)
    time.sleep(3)
    for k in range(6):
        lon += 0.000197
        adb('emu geo fix %.6f %.6f' % (lon, lat))
        time.sleep(1)
    shot('13-carte-' + nom, 0.5)
    etat('vue %s : cap calculé (doit être vers 90 = est)' % nom, 0)
hook(vitesse=-1)
time.sleep(1)
hook(carte_vue=0, carte_couleurs=0)
log('  vues de la carte : captures 13-carte-a-plat, 13-carte-nord-en-haut, 13-carte-3d-nuit-forcee')


# ---------- Trajet simulé sur de vraies routes : précision et fluidité de la carte ----------
def simu(nom, hz=1, coller=1, video=False, captures=False, retard=0, nmea=0, panne=0):
    """Trajet d'environ 1 km dans Mons (démarrage, virages, arrêt) avec un GPS réaliste (erreur de 2,5 m)."""
    hook(vitesse=-1)
    time.sleep(1.5)
    adb('emu geo fix 3.9517 50.4542')
    time.sleep(1.5)
    hook(coller=coller, carte_vue=0, carte_couleurs=0)
    t = adb('logcat -d -s Test208:I')
    avant = len(re.findall(r'simu (?:fin|arrêté|remplacé)', t))
    tun0 = t.count('simu tunnel : début')
    gfx_reset()
    hook(simu_retard=retard, simu_nmea=nmea, simu_panne=panne, simu=hz)
    rec = None
    if video:
        rec = subprocess.Popen('adb shell screenrecord --time-limit 25 --bit-rate 6000000 /sdcard/simu.mp4',
                               shell=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    t0 = time.time()
    fin = ''
    n = 0
    while time.time() - t0 < 260:
        time.sleep(3)
        if captures and n < 3 and time.time() - t0 > 12 + n * 14:
            shot('27-simu-%s-%d' % (nom, n + 1), 0)
            n += 1
        t = adb('logcat -d -s Test208:I')
        if panne == 2 and n == 0 and t.count('simu tunnel : début') > tun0:
            shot('27t-tunnel-signal-perdu', 4)  # pendant les 15 s sans GPS
            n = 1
        m = re.findall(r'(simu (?:fin|arrêté|remplacé).*)', t)
        if len(m) > avant:
            fin = m[-1]
            break
    t = adb('logcat -d -s Test208:I')
    par = re.findall(r'(simu parcours.*)', t)
    log('  [%s] %s' % (nom, par[-1] if par else '(parcours introuvable)'))
    log('  [%s] %s' % (nom, fin if fin else '(pas de fin après 260 s)'))
    va = re.findall(r'(vitesse affichée : .*)', t)
    log('  [%s] %s' % (nom, va[-1] if va else '(vitesse affichée non mesurée)'))
    for motif in {1: [r'(pannes GPS : .*)'], 2: [r'(simu tunnel : début.*)', r'(tunnel de 15 s.*)']}.get(panne, []):
        x = re.findall(motif, t)
        if x:
            log('  [%s] %s' % (nom, x[-1]))
    gfx('trajet simulé ' + nom)
    if rec:
        try:
            rec.wait(timeout=40)
        except Exception:
            rec.kill()
        time.sleep(2)
        adb('pull /sdcard/simu.mp4 "%s"' % os.path.join(OUT, 'simu-%s.mp4' % nom), 120)
    hook(simu_stop=1)
    time.sleep(1)


# ---------- Navigation : chercher une destination, voir le trajet, le suivre ----------
NAVF = ['belgique-routes.bin', 'belgique-adresses.bin']
if all(os.path.exists(f) for f in NAVF):
    log('\n--- Navigation (recherche, calcul du trajet, guidage sur la carte) ---')
    phase('navigation')
    d = '/sdcard/Android/data/%s/files' % PKG
    # Comme dans la voiture : téléchargement depuis l'appli (Réglages → Navigation → Télécharger)
    adb('shell rm -f %s/belgique-routes.bin %s/belgique-adresses.bin %s/belgique-routes.bin.part %s/belgique-adresses.bin.part' % (d, d, d, d))
    hook(nav_telecharger=1)
    t0 = time.time()
    ok = False
    e = ''
    while time.time() - t0 < 420:
        time.sleep(8)
        hook(etat=1)
        time.sleep(1.5)
        l_ = re.findall(r'etat (.*)', adb('logcat -d -s Test208:I'))
        e = l_[-1] if l_ else ''
        if 'nav_donnees=true' in e and '(en cours)' not in e:
            ok = True
            break
        if 'nav_dl=Interrompu' in e:
            break
    m = re.search(r'nav_dl=([^|]*)', e)
    log('  téléchargement depuis l\'appli : %s en %.0f s (%s)' % ('RÉUSSI' if ok else 'PROBLÈME', time.time() - t0, m.group(1).strip() if m else '?'))
    log('  ' + ' ; '.join(x.strip() for x in adb('shell ls -l %s' % d).splitlines() if 'belgique' in x))
    if not ok:
        for f in NAVF:
            log('  %s copié : %s' % (f, last(adb('push "%s" %s/%s' % (f, d, f), 600))))
    hook(vitesse=-1)
    time.sleep(1)
    adb('emu geo fix 3.9517 50.4542')
    time.sleep(2)
    hook(nav_ouvrir=1)
    shot('28-nav-ouverte', 2)
    # vraie frappe au clavier de l'émulateur
    adb('shell input text "condorcet"')
    shot('28-nav-clavier', 2.5)
    for q in ('gare de mons', 'rue de nimy 15 mons', 'hopital mons', 'grand place bruxelles', 'pairi daiza'):
        hook(nav_chercher=q)
        time.sleep(2.5)
    shot('28-nav-resultats', 0.5)
    t = adb('logcat -d -s Test208:I')
    for l_ in re.findall(r'(recherche « .*)', t)[-6:]:
        log('  ' + l_[:300])
    hook(nav_choisir=0)
    time.sleep(5)
    shot('28-nav-apercu', 1)
    t = adb('logcat -d -s Test208:I')
    tv = re.findall(r'(trajet vers .*)', t)
    log('  ' + (tv[-1] if tv else '(pas de trajet calculé)'))
    # un long trajet aussi (temps de calcul sur l'émulateur)
    hook(nav_chercher='liege')
    time.sleep(3)
    hook(nav_choisir=0)
    time.sleep(8)
    t = adb('logcat -d -s Test208:I')
    tv = re.findall(r'(trajet vers .*)', t)
    log('  long trajet : ' + (tv[-1] if tv else '(pas de trajet calculé)'))
    hook(nav_chercher='hopital mons')
    time.sleep(3)
    hook(nav_choisir=0)
    time.sleep(5)
    hook(nav_demarrer=1)
    shot('28-nav-conduite', 4)
    etat('navigation démarrée')
    avant = len(re.findall(r'simu (?:fin|arrêté|remplacé)', adb('logcat -d -s Test208:I')))
    hook(simu=1)
    t0 = time.time()
    pris = 0
    while time.time() - t0 < 200:
        time.sleep(3)
        if pris < 2 and time.time() - t0 > 25 + pris * 22:
            # la ligne bleue doit partir de la voiture : rien derrière elle
            shot('28-nav-en-route' + ('' if pris == 0 else '-2'), 0)
            etat('en route')
            pris += 1
        m = re.findall(r'(simu (?:fin|arrêté|remplacé).*)', adb('logcat -d -s Test208:I'))
        if len(m) > avant:
            log('  ' + m[-1][:400])
            t = adb('logcat -d -s Test208:I')
            for motif in (r'(vitesse affichée : .*)', r'(ligne bleue : .*)'):
                x = re.findall(motif, t)
                log('  ' + (x[-1] if x else '(%s : pas de mesure)' % motif[1:14]))
            break
    shot('28-nav-arrivee', 1)
    etat('à l\'arrivée (navigation arrêtée ou « Tu es arrivé »)')
    t = adb('logcat -d -s Test208:I')
    g_ = re.findall(r'(guidage .*)', t)
    log('  instructions : ' + (g_[-1][:500] if g_ else '(aucune)'))
    log('  voix entendue pendant le trajet : ' + ', '.join(re.findall(r'voix : (\S+)', t)[-14:]))
    hook(nav_arreter=1)
    hook(vitesse=-1)
    time.sleep(1)

    # Mauvais chemin : la voiture continue tout droit au lieu de tourner -> nouvel itinéraire
    log('  -- mauvais chemin (la voiture ne prend pas le premier virage) --')
    adb('emu geo fix 3.9517 50.4542')
    time.sleep(2)
    hook(nav_chercher='gare de mons')
    time.sleep(3)
    hook(nav_choisir=0)
    time.sleep(5)
    hook(nav_demarrer=1)
    time.sleep(3)
    t = adb('logcat -d -s Test208:I')
    avant_rc = len(re.findall(r'trajet recalculé', t))
    avant = len(re.findall(r'simu (?:fin|arrêté|remplacé)', t))
    hook(simu=1, simu_ecart=1)
    t0 = time.time()
    vu = False
    while time.time() - t0 < 220:
        time.sleep(3)
        t = adb('logcat -d -s Test208:I')
        rc = re.findall(r'(trajet recalculé .*)', t)
        if not vu and len(rc) > avant_rc:
            vu = True
            log('  ' + rc[-1])
            shot('29-nav-nouvel-itineraire', 2)
            etat('après le nouveau calcul')
        m = re.findall(r'(simu (?:fin|arrêté|remplacé).*)', t)
        if len(m) > avant:
            log('  ' + m[-1][:300])
            break
    if not vu:
        log('  PROBLÈME : pas de nouvel itinéraire calculé après le mauvais chemin')
    t = adb('logcat -d -s Test208:I')
    p_ = re.findall(r'simu parcours : (.*)', t)
    log('  parcours simulé : ' + (p_[-1] if p_ else '?'))
    log('  voix : ' + ', '.join(re.findall(r'voix : (\S+)', t)[-10:]))
    shot('29-nav-fin-ecart', 0.5)
    etat('fin du test du mauvais chemin')
    hook(nav_arreter=1)
    hook(vitesse=-1)
    time.sleep(1)

    if API >= 34:
        # Tunnel pendant la navigation : 15 s sans GPS, la voiture doit continuer sur l'itinéraire
        log('  -- tunnel pendant la navigation (15 s sans GPS) --')
        adb('emu geo fix 3.9517 50.4542')
        time.sleep(2)
        hook(nav_chercher='hopital mons')
        time.sleep(3)
        hook(nav_choisir=0)
        time.sleep(5)
        hook(nav_demarrer=1)
        time.sleep(3)
        t = adb('logcat -d -s Test208:I')
        avant = len(re.findall(r'simu (?:fin|arrêté|remplacé)', t))
        tun0 = t.count('simu tunnel : début')
        hook(simu=1, simu_panne=2)
        t0 = time.time()
        vu = False
        while time.time() - t0 < 220:
            time.sleep(3)
            t = adb('logcat -d -s Test208:I')
            if not vu and t.count('simu tunnel : début') > tun0:
                vu = True
                shot('29t-nav-tunnel', 5)
            m = re.findall(r'(simu (?:fin|arrêté|remplacé).*)', t)
            if len(m) > avant:
                log('  ' + m[-1][:400])
                for motif in (r'(simu tunnel : début.*)', r'(tunnel de 15 s.*)'):
                    x = re.findall(motif, t)
                    log('  ' + (x[-1] if x else '(tunnel : pas de mesure)'))
                break
        hook(nav_arreter=1)
        hook(vitesse=-1)
        time.sleep(1)
else:
    log('\n--- Navigation : données absentes, test sauté ---')

log('\n--- Trajet simulé sur de vraies routes de Mons (GPS 1 par seconde, erreur 2,5 m) ---')
phase('trajet simulé')
simu('3d-collee', video=True, captures=True)
simu('3d-sans-collage', coller=0)
if API >= 35:
    simu('3d-gps-5hz', hz=5)
    # GPS lent comme sur beaucoup d'autoradios : position 0,8 s en retard, datée de son arrivée
    log('  GPS lent (position 0,8 s en retard) : réactivité normale, rapide, puis trames NMEA en avance')
    hook(reactivite=0)
    simu('gps-lent-normale', retard=800)
    hook(reactivite=1)
    simu('gps-lent-rapide', retard=800)
    simu('gps-lent-nmea', retard=800, nmea=1)
    etat('après les trajets GPS lent')
    # pannes du GPS : positions folles de temps en temps, puis un tunnel de 15 s
    log('  GPS en panne : positions folles (sauts de 300 m à 1,8 km, valeurs impossibles), puis tunnel de 15 s')
    simu('gps-sauts', panne=1)
    simu('gps-tunnel', panne=2)
    etat('après les pannes du GPS')
hook(coller=1)
hook(vitesse=-1)
time.sleep(1)
hook(vitesse=-1)
shot('14-retour-accueil', 2)
hook(onglet=1)
shot('14b-trajets-apres-conduite', 1.5)
hook(onglet=2)
shot('14c-entretien', 1.5)
hook(trajets=1)
shot('14d-trajets-avec-donnees', 2)
hook(onglet=0)

# ---------- Seuil du mode conduite ----------
log('\n--- Seuil du mode conduite (réglage par défaut 1 km/h, puis 5 km/h) ---')
phase('seuil')
d0 = etat('réglages au départ (kmh doit valoir 1)', 1)
hook(vitesse=0)
r0 = etat('à 0 km/h pendant 5 s (ne doit PAS passer en conduite)', 5)
hook(vitesse=1)
r1 = etat('à 1 km/h pendant 5 s (doit passer en conduite)', 5)
hook(vitesse=-1)
time.sleep(1)
hook(kmh=5)
hook(vitesse=4)
r4 = etat('réglage 5 km/h : à 4 km/h pendant 4 s (ne doit PAS passer en conduite)', 4)
hook(vitesse=6)
r6 = etat('réglage 5 km/h : à 6 km/h pendant 4 s (doit passer en conduite)', 4)
hook(vitesse=-1)
hook(kmh=1)
time.sleep(1)
ok = ('kmh=1' in d0 and 'conduite=false' in r0 and 'conduite=true' in r1
      and 'conduite=false' in r4 and 'conduite=true' in r6)
log('  verdict seuil :', 'OK' if ok else 'ANORMAL')

# ---------- Bluetooth : le launcher le rallume (comme l'écran d'accueil d'origine) ----------
log('\n--- Bluetooth : coupé puis rallumé par le launcher ---')
phase('bluetooth')
bt0 = etat('au départ (carplay_auto doit valoir 2 = iPhone)', 0.5)
if 'bt=absent' in bt0:
    log('  pas de Bluetooth sur cet émulateur : test sauté')
    log('  verdict bluetooth :', 'OK' if 'carplay_auto=2' in bt0 else 'ANORMAL')
else:
    adb('shell cmd bluetooth_manager disable')
    adb('shell svc bluetooth disable')
    time.sleep(5)
    bt1 = etat('Bluetooth coupé (doit être off)', 0.5)
    hook(bt=1)
    bt2 = etat('le launcher le rallume (doit être on)', 8)
    # comme un démarrage de l'autoradio : Bluetooth coupé, appli relancée de zéro
    adb('shell cmd bluetooth_manager disable')
    adb('shell svc bluetooth disable')
    time.sleep(5)
    adb('shell am force-stop ' + PKG)
    adb('shell am start -W -n ' + ACT)
    bt3 = etat('appli relancée avec le Bluetooth coupé (doit être on, sans ouvrir CarPlay)', 8)
    ok = ('carplay_auto=2' in bt0 and 'bt=off' in bt1 and 'bt=on' in bt2 and 'bt=on' in bt3
          and 'CarPlay ouvert' not in bt3)
    log('  verdict bluetooth :', 'OK' if ok else 'ANORMAL')

# ---------- Volume : les 3 façons de régler le son ----------
log('\n--- Volume : les 3 façons (sur l\'émulateur, chacune doit au moins changer le volume musique) ---')
phase('volume')
okv = True
hook(vol_methode=0)
hook(vol_pas=-6)                            # pour pouvoir monter ensuite
time.sleep(1)
for meth, name in enumerate(['Android', 'Auto', 'Tout']):
    hook(vol_methode=meth)
    time.sleep(0.5)
    b = re.search(r'vol=(\d+)/', etat('façon %s : avant' % name, 0.5))
    hook(vol_pas=2)
    a_ = re.search(r'vol=(\d+)/', etat('façon %s : après « + »' % name, 1.5))
    hook(vol_pas=-2)
    time.sleep(1)
    changed = b and a_ and int(a_.group(1)) > int(b.group(1))
    log('  façon %s : %s' % (name, 'le volume a monté' if changed else 'PAS de changement'))
    if name != 'Auto':                       # « Auto » : Android choisit le son qui joue (rien ne joue ici)
        okv = okv and bool(changed)
hook(vol_methode=0)
log('  verdict volume :', 'OK' if okv else 'ANORMAL')

# ---------- Écoute du volume (mode test) : voit-elle les boutons volume de l'autoradio ? ----------
log('\n--- Écoute du volume : touches volume simulées comme les boutons de l\'autoradio ---')
phase('ecoute')
hook(ecoute=1)
time.sleep(1)
adb('shell input keyevent KEYCODE_VOLUME_UP')
time.sleep(1.5)
adb('shell input keyevent KEYCODE_VOLUME_DOWN')
time.sleep(1.5)
hook(ecoute_resultat=1)
time.sleep(1.5)
ec = re.findall(r'ecoute volume : (.*)', adb('logcat -d -s Test208:I'))
ec = ec[-1] if ec else '(pas de réponse)'
log('  ce que l\'écoute a vu :', ec)
log('  verdict écoute :', 'OK' if ('VOLUME_UP' in ec and 'VOLUME_DOWN' in ec) else 'ANORMAL')

# ---------- Assistant « Régler le son » ----------
log('\n--- Assistant « Régler le son » (bouton de l\'autoradio simulé, réponses données par le test) ---')
phase('assistant son')


def etat_q():
    hook(etat=1)
    time.sleep(1.2)
    l = re.findall(r'etat (.*)', adb('logcat -d -s Test208:I'))
    return l[-1] if l else ''


def attendre_question(maxs=12):
    t0 = time.time()
    while time.time() - t0 < maxs:
        if 'assistant=3' in etat_q():
            return True
        time.sleep(0.8)
    return False


hook(son=1)
time.sleep(1.5)
shot('40-son-ecoute', 0)
adb('shell input keyevent KEYCODE_VOLUME_UP')
time.sleep(0.8)
adb('shell input keyevent KEYCODE_VOLUME_DOWN')
time.sleep(1.5)
shot('41-son-vu', 0)
hook(son_fait=1)
time.sleep(2.5)
shot('42-son-essai', 0)
q = attendre_question()
shot('43-son-question', 0)
hook(son_reponse=1)
time.sleep(1.5)
shot('44-son-trouve', 0)
r = etat('assistant (oui au 1er essai)', 0.5)
log('  verdict assistant trouvé :', 'OK' if q and 'trouve=1' in r and 'assistant=4' in r else 'ANORMAL')
hook(son=0)
time.sleep(1)
# « non » à tous les essais : l'assistant doit le dire et proposer la photo
hook(son=1)
time.sleep(1)
hook(son_fait=1)
n_ess = 0
for k in range(8):
    if not attendre_question():
        break
    hook(son_reponse=0)
    n_ess += 1
    time.sleep(1)
time.sleep(1)
shot('45-son-pas-trouve', 0)
r = etat('assistant (non partout, %d essais)' % n_ess, 0.5)
log('  verdict assistant pas trouvé :', 'OK' if 'trouve=2' in r and 'assistant=5' in r and 'methode=0' in r else 'ANORMAL')
hook(son=0)
time.sleep(1)
hook(ecran=2)
shot('46-reglages-son', 2)
hook(ecran=0)

# ---------- Mode conduite après le contact (réglage « Activer après le contact ») ----------
log('\n--- Mode conduite après le contact (réglage 2 min, GPS sans vitesse) ---')
phase('minuteur')
hook(vitesse=-1)
hook(contact=60)                             # d'abord le contact, puis le réglage (sinon l'heure du démarrage compte)
hook(conduite_apres=2, retour=30)
m1 = etat('contact mis il y a 1 min (ne doit PAS passer en conduite)', 3)
hook(contact=125)
m2 = etat('contact mis il y a 2 min 05 (doit passer en conduite)', 3)
shot('26-conduite-minuteur', 0.5)
m3 = etat('40 s plus tard, toujours sans vitesse (doit RESTER en conduite)', 40)
hook(quitter=1)
m4 = etat('bouton « Accueil » touché (doit revenir à l\'accueil)', 2)
m5 = etat('5 s plus tard (ne doit PAS revenir tout seul)', 5)
hook(conduite_apres=0, retour=60)
hook(contact=0)
hook(vitesse=6)
m6 = etat('nouveau contact puis 6 km/h (doit passer en conduite)', 4)
hook(vitesse=-1)
time.sleep(1)
ok = all('conduite=false' in m for m in (m1, m4, m5)) and all('conduite=true' in m for m in (m2, m3, m6))
log('  verdict minuteur :', 'OK' if ok else 'ANORMAL')

# ---------- Nuit ----------
log('\n--- Mode nuit ---')
phase('nuit')
hook(theme=2)
shot('15-nuit-accueil', 2.5)
hook(vitesse=50)
shot('16-nuit-conduite', 4)
hook(vitesse=-1)
hook(onglet=1); shot('16b-nuit-trajets', 2)
hook(onglet=0)
hook(ecran=2); shot('17-nuit-reglages')
hook(ecran=0)
hook(theme=1)
time.sleep(2)

# ---------- Bulle de volume par-dessus « CarPlay » ----------
# Paramètres d'Android ne convient pas : depuis Android 12, il cache volontairement les bulles des autres applis.
pkgs = adb('shell pm list packages')
installed = {l.strip()[8:] for l in pkgs.splitlines() if l.strip().startswith('package:')}
STANDIN = next((p for p in ('com.android.deskclock', 'com.google.android.deskclock', 'com.android.contacts',
                            'com.android.documentsui', 'com.android.gallery3d') if p in installed), SETTINGS)
log('\n--- Bulle de volume (%s joue le rôle de S-Play) ---' % STANDIN)
phase('bulle')
hook(carplay=STANDIN)
time.sleep(1)
adb('shell monkey -p %s -c android.intent.category.LAUNCHER 1' % STANDIN)
shot('18-bulle-sur-carplay', 4)
log('  bulle affichée par-dessus « CarPlay » :', 'oui' if bubble_shown() else 'NON (ANORMAL)')
m = re.findall(r'(\d+)x(\d+)', adb('shell wm size'))
W, H = (int(m[-1][0]), int(m[-1][1])) if m else (1280, 720)
k = min(W / 1280.0, H / 720.0)
bx, by = int(W - 14 * k - 30 * k), int(H * 22 / 100 + 30 * k)
adb('shell input tap %d %d' % (bx, by))
shot('19-bulle-ouverte', 1.2)
log('  grand panneau ouvert au toucher :', 'oui' if 'Panneau volume 208' in adb('shell dumpsys window windows') else 'NON (ANORMAL)')
time.sleep(4)                                   # se referme seule après 3 s
shot('20-bulle-refermee', 0.5)
w = adb('shell dumpsys window windows')
log('  panneau refermé seul après 3 s :', 'oui' if 'Panneau volume 208' not in w and 'Bulle volume 208' in w else 'NON (ANORMAL)')
swipe(bx, by, bx - 400, by - 200, 800)          # déplacer la bulle au doigt
shot('21-bulle-deplacee', 1.5)
adb('shell input keyevent 3')                   # bouton accueil
time.sleep(2)
hook(carplay='')
shot('22-retour-accueil-bouton', 1)
log('  bulle cachée quand on revient à l\'accueil :', 'non (ANORMAL)' if bubble_shown() else 'oui')

# ---------- Fuites de mémoire : on répète 5 fois les actions lourdes ----------
log('\n--- Fuites de mémoire : 5 conduites et 5 jour/nuit d\'affilée ---')
phase('fuites')
m0 = memory('avant les répétitions')
for k in range(5):
    hook(vitesse=50); time.sleep(4)
    hook(vitesse=-1); time.sleep(2)
m1 = memory('après 5 entrées/sorties du mode conduite')
for k in range(5):
    hook(theme=2); time.sleep(2)
    hook(theme=1); time.sleep(2)
m2 = memory('après 5 passages jour/nuit')
for k in range(5):
    hook(ecran=k % 5); time.sleep(1)
hook(ecran=0); time.sleep(1)
m3 = memory('après le tour des écrans')
if min(m0, m1, m2, m3) > 0:
    log('  évolution : %+d Mo, puis %+d Mo, puis %+d Mo (stable = pas de fuite)' % (m1 - m0, m2 - m1, m3 - m2))

# ---------- Autoradio à une date fausse (comme après un démarrage complet) ----------
log('\n--- Date fausse : l\'autoradio croit être le 1er janvier 2025 ---')
phase('date fausse')
adb('shell settings put global auto_time 0')
adb('shell date -u 010112002025.00')
log('  date de l\'autoradio :', adb('shell date').strip())
adb('shell am force-stop ' + PKG)            # comme un redémarrage : l'appli repart de zéro
time.sleep(1)
adb('shell am start -W -n ' + ACT)
time.sleep(3)
p0 = pid()  # redémarrage volontaire de l'appli pour ce test : on compare désormais avec ce processus-ci
hook(meteo=1)
hook(maj=1)
hook(carte=1)
etat('après 20 s', 20)
hook(carte=0)
shot('24-date-fausse-accueil', 1)
hook(ecran=2)
shot('25-date-fausse-reglages', 2)
hook(ecran=0)
# remise à l'heure de l'émulateur
adb('shell date -u ' + time.strftime('%m%d%H%M%Y.%S', time.gmtime()))
adb('shell settings put global auto_time 1')
log('  date remise :', adb('shell date').strip())
time.sleep(2)

# ---------- Vue 3D réelle ----------
V3D = 'belgique-3d.bin'
if os.path.exists(V3D):
    log('\n--- Vue 3D (bâtiments de Belgique) ---')
    phase('vue 3D')
    d = '/sdcard/Android/data/%s/files' % PKG
    p3 = pid()
    hook(vitesse=-1)
    # téléchargement depuis l'appli, comme dans la voiture
    hook(**{'3d_fixe': 1, '3d_telecharger': 1})
    t0 = time.time()
    e = ''
    while time.time() - t0 < 420:
        time.sleep(6)
        hook(etat=1)
        time.sleep(1.5)
        l_ = re.findall(r'etat (.*)', adb('logcat -d -s Test208:I'))
        e = l_[-1] if l_ else ''
        if 'dl3d=Prêt' in e or 'dl3d=Interrompu' in e:
            break
    m = re.search(r'dl3d=([^|]*)', e)
    log('  téléchargement depuis l\'appli : %s (%.0f s)' % (m.group(1).strip() if m else '?', time.time() - t0))
    if 'dl3d=Prêt' not in e:
        log('  copié :', last(adb('push %s %s/%s' % (V3D, d, V3D), 600)))
    hook(ecran=2)
    shot('50-3d-reglages', 2)
    hook(ecran=0)
    hook(**{'3d': 1, 'theme': 1})
    time.sleep(2)

    def stats3d(label):
        hook(etat=1)
        time.sleep(1.5)
        l_ = re.findall(r'etat (.*)', adb('logcat -d -s Test208:I'))
        m = re.search(r'carte_stats=([^|]*\|[^|]*)', l_[-1]) if l_ else None
        v = re.search(r'vue3d=([^|]*)', l_[-1]) if l_ else None
        log('  %s : %s · %s' % (label, m.group(1).strip() if m else '?', v.group(1).strip() if v else '?'))

    for nom, la, lo in (('mons', 50.4542, 3.9517), ('bruxelles', 50.8467, 4.3525), ('gand', 51.0536, 3.7253), ('anvers', 51.2177, 4.4003), ('liege', 50.6401, 5.5717), ('namur', 50.4669, 4.8675), ('parking', 50.4489, 3.9140), ('rue-bordee', 50.4524, 3.9579)):
        adb('emu geo fix %.4f %.4f' % (lo, la))
        time.sleep(4)
        hook(vitesse=30)
        shot('51-3d-' + nom, 7)
        stats3d(nom)
        hook(vitesse=-1)
        time.sleep(1.5)
    adb('emu geo fix 3.9517 50.4542')
    time.sleep(3)
    # navigation et trajet simulé en 3D, jour puis nuit
    for nuit in (0, 1):
        hook(theme=2 if nuit else 1)
        hook(meteo=63 if nuit else 0)  # nuit : sous la pluie ; jour : coucher de soleil pour les deux dernières images
        time.sleep(2)
        hook(nav_chercher='gare de mons' if nuit else 'hopital mons')
        time.sleep(3)
        hook(nav_choisir=0)
        time.sleep(5)
        hook(nav_demarrer=1)
        time.sleep(3)
        avant = len(re.findall(r'simu (?:fin|arrêté|remplacé)', adb('logcat -d -s Test208:I')))
        hook(simu=1)
        rec = None if nuit else subprocess.Popen('adb shell screenrecord --time-limit 25 --bit-rate 8000000 /sdcard/simu3d.mp4', shell=True,
                                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        t0 = time.time()
        n = 0
        while time.time() - t0 < 200:
            time.sleep(2)
            if n < 4 and time.time() - t0 > 10 + n * 12:
                shot('52-3d-trajet-%s-%d' % ('nuit' if nuit else 'jour', n + 1), 0)
                n += 1
                if n == 1:
                    hook(bandes=1)
                if n == 2 and not nuit:
                    hook(soleil=2, soleil_az=300)
                if n == 3 and nuit:
                    hook(profonde=1)
                if n == 3:
                    stats3d('en route')
            m = re.findall(r'(simu (?:fin|arrêté|remplacé).*)', adb('logcat -d -s Test208:I'))
            if len(m) > avant:
                log('  ' + m[-1][:420])
                break
        if rec:
            try:
                rec.wait(timeout=40)
            except Exception:
                rec.kill()
            time.sleep(2)
            adb('pull /sdcard/simu3d.mp4 "%s"' % os.path.join(OUT, 'simu-3d-reelle.mp4'), 120)
        hook(nav_arreter=1)
        hook(vitesse=-1, bandes=0, profonde=0)
        time.sleep(1)
    hook(theme=1)
    hook(meteo=73, soleil=25, soleil_az=200)  # neige, cran par cran
    # crans de qualité plus bas, une saison à chaque fois
    for cran in (1, 2, 4):
        hook(mois={1: 0, 2: 9, 4: 3}[cran])
        hook(**{'3d_cran': cran, '3d': 1})
        time.sleep(1)
        hook(vitesse=40)
        shot('53-3d-cran-%d' % cran, 6)
        stats3d('cran %d' % cran)
        hook(vitesse=-1)
        time.sleep(1)
    hook(**{'3d_cran': 0, '3d': 1})
    hook(meteo=3)
    # mémoire : 12 ouvertures et fermetures
    m0 = memory('avant 12 ouvertures de la vue 3D')
    for k in range(12):
        hook(vitesse=50); time.sleep(3)
        hook(vitesse=-1); time.sleep(1.2)
    m1 = memory('après 12 ouvertures de la vue 3D')
    for k in range(24):
        hook(vitesse=50); time.sleep(2.5)
        hook(vitesse=-1); time.sleep(1)
    m2 = memory('après 36 ouvertures de la vue 3D')
    if min(m0, m1, m2) > 0:
        log('  évolution : %+d Mo après 12, puis %+d Mo après 24 de plus (stable = pas de fuite)' % (m1 - m0, m2 - m1))
    # hors de Belgique, puis fichier abîmé : jamais de plantage, retour à la carte normale
    adb('emu geo fix 2.3522 48.8566')
    time.sleep(4)
    hook(vitesse=50)
    shot('54-3d-hors-belgique', 5)
    hook(vitesse=-1)
    adb('emu geo fix 3.9517 50.4542')
    time.sleep(2)
    adb('shell "mv %s/%s %s/garde.bin; dd if=/dev/urandom of=%s/%s bs=1024 count=300 2>/dev/null"' % (d, V3D, d, d, V3D))
    hook(vitesse=50)
    shot('55-3d-fichier-abime', 6)
    e = etat('fichier 3D abîmé')
    log('  fichier abîmé :', 'retour à la carte normale' if 'vue3d=non' in e else 'TOUJOURS EN 3D')
    hook(vitesse=-1)
    adb('shell mv %s/garde.bin %s/%s' % (d, d, V3D))
    hook(**{'3d': 1})
    log('  processus après la vue 3D :', 'le même (pas de plantage)' if pid() == p3 else 'CHANGÉ (PLANTAGE)')
    # ce que fait la qualité automatique quand la puce est trop lente (l'émulateur n'en a pas)
    hook(**{'3d_fixe': 0})
    hook(simu=1)
    time.sleep(45)
    stats3d('qualité automatique sur une puce très lente')
    shot('56-3d-automatique', 1)
    hook(simu_stop=1)
    hook(vitesse=-1)
    hook(**{'3d_fixe': 1, '3d_cran': 0, '3d': 1})
    time.sleep(1)
else:
    log('\n--- Vue 3D : données absentes, test sauté ---')

# ---------- Solidité : GPS absurde, GPS coupé, erreurs, plantages volontaires, mode sans échec ----------
log('\n--- Solidité ---')
phase('solidité')
# pas de fenêtre « l'appli s'est arrêtée » qui resterait devant l'écran pendant la suite du test
adb('shell settings put global hide_error_dialogs 1')
hook(plantages_effacer=1)
time.sleep(1)

def meme(p, quoi):
    """Même processus qu'avant l'essai : l'appli n'a pas planté."""
    q = pid()
    log('  %s :' % quoi, 'l\'appli continue (même processus)' if q == p else 'PLANTAGE (processus %s → %s)' % (p, q))
    return q


# 1. trames et positions GPS absurdes (NaN, 0,0, hors de la Terre, sauts de 5 km, trames abîmées...)
p_ = pid()
hook(gps_chaos=1)
time.sleep(2)
c = re.findall(r'chaos GPS : (.*)', adb('logcat -d -s Test208:I'))
log('  GPS absurde :', c[-1] if c else '(pas de réponse)')
p_ = meme(p_, 'après le GPS absurde')

# 2. erreur dans un fil d'arrière-plan : l'appli doit continuer (même processus)
hook(plantage=2)
time.sleep(2)
e3 = etat('après une erreur en arrière-plan')
p_ = meme(p_, 'après une erreur en arrière-plan')

# 3. mémoire presque pleine (Android demande de libérer de la mémoire)
for lvl in ('RUNNING_LOW', 'RUNNING_CRITICAL'):
    adb('shell am send-trim-memory %s %s' % (PKG, lvl))
    time.sleep(1.5)
p_ = meme(p_, 'mémoire presque pleine (avertissements d\'Android)')

# 4. deux plantages volontaires « dans la carte » en moins de 5 minutes : mode sans échec (carte en pause)
# (plus d'une minute entre deux plantages, comme dans la vraie vie : Android traite à part une appli qui
# plante deux fois en moins d'une minute)
def relance():
    time.sleep(4)
    adb('shell am start -W -n ' + ACT)
    time.sleep(3)
for k in (1, 2):
    if k == 2:
        time.sleep(62)
    q = pid()
    hook(plantage=3)
    relance()
    log('  plantage volontaire %d de la carte : appli relancée' % k, '(processus %s → %s)' % (q, pid()))
e5 = etat('après 2 plantages volontaires de la carte')
log('  mode sans échec :', 'carte en pause' if 'pause=la_carte' in e5 else ('NON ACTIVÉ' if 'pause=non' in e5 else e5[:80]),
    '| plantages notés :', (re.findall(r'plantages=(\d+)', e5) or ['?'])[-1])
hook(ecran=0)
shot('32-mode-sans-echec-accueil', 2)
hook(vitesse=50)
shot('33-mode-sans-echec-conduite', 3)
hook(vitesse=-1)
hook(ecran=4)
shot('34-mode-test-solidite', 2)
hook(ecran=0)
hook(sans_echec=0)
time.sleep(1)
e6 = etat('après « Réactiver »')
log('  réactivation :', 'tout remarche' if 'pause=non' in e6 else 'TOUJOURS EN PAUSE')
hook(vitesse=50)
shot('35-apres-reactivation-conduite', 4)
hook(vitesse=-1)

# 5. un seul plantage (ailleurs que la carte) : relance sans mode sans échec
time.sleep(62)
hook(plantage=1)
relance()
e7 = etat('après 1 plantage volontaire')
log('  après un seul plantage :', 'pas de mode sans échec' if 'pause=non' in e7 else 'MODE SANS ÉCHEC À TORT')

# 6. appli arrêtée par Android en arrière-plan (manque de mémoire), puis retour à l'accueil
adb('shell am start -W -a android.settings.SETTINGS')
time.sleep(2)
adb('shell am kill ' + PKG)
time.sleep(2)
adb('shell input keyevent KEYCODE_HOME')
time.sleep(4)
log('  arrêtée en arrière-plan puis bouton Accueil :', 'relancée' if pid() else 'PAS RELANCÉE')
shot('36-apres-arret-arriere-plan', 1)

# 7. GPS coupé dans les réglages d'Android, puis rallumé (en dernier : sur l'émulateur Android 15, le GPS
# simulé peut bloquer tout le système quand on le coupe, ce qui n'a rien à voir avec l'appli)
def gps_actif(on):
    if API >= 30:
        adb('shell cmd location set-location-enabled %s' % ('true' if on else 'false'))
    else:  # Android 10 : ancien réglage
        adb('shell settings put secure location_mode %d' % (3 if on else 0))
p_ = pid()
gps_actif(False)
time.sleep(3)
hook(vitesse=50)
shot('31-gps-coupe-conduite', 3)
e1 = etat('GPS coupé')
gps_actif(True)
time.sleep(3)
adb('emu geo fix 3.9517 50.4542')
time.sleep(3)
e2 = etat('GPS rallumé')
hook(vitesse=-1)
log('  GPS coupé vu par l\'appli :', 'oui' if 'gps_coupe=oui' in e1 else 'non', '| rallumé :', 'oui' if 'gps_coupe=non' in e2 else 'non')
p_ = meme(p_, 'après GPS coupé puis rallumé')
hook(plantages_effacer=1)
time.sleep(1)
# si le système de l'émulateur a redémarré, le launcher doit redevenir l'écran d'accueil
adb('shell cmd package set-home-activity ' + ACT)
adb('shell am start -W -n ' + ACT)
time.sleep(2)
p0 = pid()  # plantages volontaires : on compare désormais avec ce processus-ci

# ---------- Stress : touchers au hasard ----------
log('\n--- Stress : 2 x 2500 touchers au hasard (monkey) ---')
phase('stress')
r = ''
for graine in (208, 2026):
    r += adb('shell monkey -p %s -s %d --throttle 50 --pct-syskeys 0 --pct-appswitch 0 --pct-anyevent 0 -v 2500' % (PKG, graine), 900)
    adb('shell am start -n ' + ACT)
    time.sleep(2)
with open(os.path.join(OUT, 'monkey.txt'), 'w', encoding='utf-8') as f:
    f.write(r)
log('  ', 'terminé sans plantage (2 x 2500)' if r.count('Monkey finished') == 2 else 'INTERROMPU : voir monkey.txt')
hook(etat=1)
time.sleep(1.5)
st = re.findall(r'etat (.*)', adb('logcat -d -s Test208:I'))
if st:
    m_ = re.search(r'plantages=(\d+) evitees=(\d+) pause=(\S+)', st[-1])
    if m_:
        log('  après le stress : plantages notés par l\'appli %s, erreurs rattrapées %s, mode sans échec %s' % m_.groups())
time.sleep(2)
adb('shell am start -n ' + ACT)
shot('23-apres-stress', 2)
phase('fin')

# ---------- Bilan du journal ----------
log('\n--- Journal Android ---')
lc = adb('logcat -d -v threadtime -b main -b system -b crash', 300)
with open(os.path.join(OUT, 'journal.txt'), 'w', encoding='utf-8') as f:
    f.write(lc)
lines = lc.splitlines()
p1 = pid()
log('  processus au début :', p0, '| à la fin :', p1, '(identiques = jamais redémarré)' if p0 == p1 else '(DIFFÉRENTS : redémarré, voir le journal)')
fatal = [i for i, l in enumerate(lines) if 'FATAL EXCEPTION' in l]
ours = [i for i in fatal if any(PKG in lines[j] for j in range(i, min(i + 3, len(lines))))]
# plantages volontaires du test de solidité, et erreurs d'arrière-plan rattrapées (l'appli continue)
volontaires = [i for i in ours if any('volontaire' in lines[j] for j in range(i, min(i + 6, len(lines))))]
fond = [i for i in ours if i not in volontaires and 'FATAL EXCEPTION: main' not in lines[i]]
systeme = [i for i in ours if i not in volontaires and i not in fond
           and any('DeadSystemException' in lines[j] for j in range(i, min(i + 4, len(lines))))]
vrais = [i for i in ours if i not in volontaires and i not in fond and i not in systeme]
mort = [l for l in lines if 'WATCHDOG KILLING SYSTEM PROCESS' in l]
if systeme or mort:
    log('  système Android de l\'émulateur bloqué puis redémarré : %d fois (pas l\'appli : %s)'
        % (max(len(mort), 1), mort[0].split('Watchdog: ', 1)[-1][:120] if mort else 'DeadSystemException'))
log('  plantages de l\'appli :', len(vrais), '(plus %d volontaires du test de solidité)' % len(volontaires))
for i in vrais[:5]:
    log('\n'.join('    ' + lines[j] for j in range(i, min(i + 25, len(lines)))))
log('  erreurs en arrière-plan rattrapées (l\'appli a continué) :', len(fond))
for i in fond[:5]:
    log('\n'.join('    ' + lines[j] for j in range(i, min(i + 12, len(lines)))))
ev = [l for l in lines if 'erreur évitée' in l]
log('  erreurs évitées notées par l\'appli :', len(ev))
for l in ev[:8]:
    log('    ' + l[-160:])
anr = [l for l in lines if 'ANR in ' + PKG in l]
log('  blocages (ANR) :', len(anr))
for l in anr[:5]:
    log('    ' + l)
started = set(re.findall(r'Start proc (\d+):%s' % re.escape(PKG), lc)) | set(filter(None, [p0, p1]))
cur_phase = 'installation'
errs, skipped, seen = [], [], set()
for l in lines:
    if 'Test208' in l and 'PHASE ' in l:
        cur_phase = l.split('PHASE ', 1)[1].strip()
        continue
    m = re.match(r'^\S+\s+\S+\s+(\d+)\s+\d+\s+([VDIWEF])\s+(.*)$', l)
    if not m or m.group(1) not in started:
        continue
    if m.group(2) in 'EF':
        errs.append((cur_phase, m.group(3)))
    if 'Choreographer' in l and 'Skipped' in l:
        skipped.append((cur_phase, m.group(3)))
log('  lignes d\'erreur venant de l\'appli :', len(errs))
for ph, msg in errs:
    key = msg[:150]
    if key not in seen:
        seen.add(key)
        if len(seen) <= 30:
            log('    [%s] %s' % (ph, key))
log('  alertes « images sautées » (fil principal bloqué) :', len(skipped))
for ph, msg in skipped[:10]:
    log('    [%s] %s' % (ph, msg))
memory('fin du test')
log('\n=== FIN DU TEST ===')
