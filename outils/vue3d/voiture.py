#!/usr/bin/env python3
"""Planche de la 208 vue de derrière pour la vue 3D : les images de l'accueil (9 angles, de 20° à gauche à 20° à droite),
   détourées du plateau, puis 3 vues intermédiaires calculées entre deux images (flux optique) : 33 angles, un tous les
   1,25°, pour que la voiture tourne sans à-coup.
   voiture.py dossier-des-images sortie.webp"""
import sys
from collections import deque
import cv2
import numpy as np
from PIL import Image, ImageFilter

A = list(range(120, 161, 5))
W, H, SUB = 336, 184, 4
frames = []
for i, a in enumerate(A):
    im = Image.open('%s/v%03d.webp' % (sys.argv[1], a)).convert('RGBA')
    p = np.asarray(im).astype(int)
    rgb, al = p[..., :3], p[..., 3]
    mx, mn = rgb.max(2), rgb.min(2)
    plate = (al > 0) & (mx - mn < 26) & (mx > 118)
    h, w = al.shape
    seen = np.zeros((h, w), bool)
    q = deque()
    for x in range(w):
        for y in (330, 345, 352):
            if plate[y, x]:
                q.append((y, x)); seen[y, x] = True
    while q:
        y, x = q.popleft()
        for yy, xx in ((y - 1, x), (y + 1, x), (y, x - 1), (y, x + 1)):
            if 0 <= yy < h and 0 <= xx < w and not seen[yy, xx] and plate[yy, xx] and abs(mx[yy, xx] - mx[y, x]) < 14:
                seen[yy, xx] = True; q.append((yy, xx))
    # tout ce qui est relié au plateau (et son ombre légère) disparaît ; bord adouci d'un pixel
    m = Image.fromarray(np.where(seen, 0, al).astype(np.uint8))
    # restes isolés (liseré du plateau) : on ne garde que le plus gros morceau
    b = np.asarray(m) > 40
    lab = np.zeros((h, w), int); n = 0; best = (0, 0)
    for sy, sx in zip(*np.nonzero(b)):
        if lab[sy, sx]: continue
        n += 1; c = 0; q = deque([(sy, sx)]); lab[sy, sx] = n
        while q:
            y, x = q.popleft(); c += 1
            for yy, xx in ((y - 1, x), (y + 1, x), (y, x - 1), (y, x + 1)):
                if 0 <= yy < h and 0 <= xx < w and b[yy, xx] and not lab[yy, xx]:
                    lab[yy, xx] = n; q.append((yy, xx))
        best = max(best, (c, n))
    k = Image.fromarray(((lab == best[1]) * 255).astype(np.uint8)).filter(ImageFilter.MinFilter(3)).filter(ImageFilter.GaussianBlur(0.8))
    c = np.dstack([rgb, np.minimum(np.asarray(k).astype(int), al)]).astype(np.uint8)
    # couleurs prémultipliées le temps de réduire : pas de liseré clair autour de la voiture
    f = c.astype(np.float32); f[..., :3] *= f[..., 3:4] / 255
    # recadrage (au double de la taille finale), couleurs prémultipliées
    frames.append(np.dstack([np.asarray(Image.fromarray(f[..., z]).crop((400 - 231, 58, 400 + 231, 58 + 253)).resize((W * 2, H * 2), Image.LANCZOS)) for z in range(4)]))

flow = cv2.DISOpticalFlow_create(cv2.DISOPTICAL_FLOW_PRESET_MEDIUM)
flow.setFinestScale(0)
gx, gy = np.meshgrid(np.arange(W * 2, dtype=np.float32), np.arange(H * 2, dtype=np.float32))


def gray(f):
    g = f[..., :3].mean(2) + (255 - f[..., 3]) * 0.45
    return np.clip(cv2.createCLAHE(3, (8, 8)).apply(np.clip(g, 0, 255).astype(np.uint8)), 0, 255)


def warp(f, d, t):
    return cv2.remap(f, gx - t * d[..., 0], gy - t * d[..., 1], cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT)


def clean(d, al):
    """Le déplacement n'a de sens que sur la voiture : on le lisse sur elle, puis on le prolonge juste autour."""
    m = (al > 128).astype(np.float32)
    d = np.dstack([cv2.medianBlur(d[..., z].astype(np.float32), 5) for z in (0, 1)])
    out, left = np.zeros_like(d), np.ones_like(m)
    for sig in (4, 10, 30, 90):
        k = cv2.GaussianBlur(m, (0, 0), sig)
        f = np.dstack([cv2.GaussianBlur(d[..., z] * m, (0, 0), sig) / np.maximum(k, 1e-6) for z in (0, 1)])
        w = left * np.clip(k / 0.35, 0, 1)
        out += f * w[..., None]
        left -= w
    return out + f * left[..., None]


def motion(a, b):
    """Déplacement de a vers b : du grossier au fin, chaque passe repart de la précédente nettoyée."""
    ga, gb = gray(a), gray(b)
    d = None
    for _ in range(4):
        d = clean(flow.calc(ga, gb, None if d is None else d.astype(np.float32)), a[..., 3])
    return d


def between(a, b, t, ab, ba):
    """Vue à la fraction t entre a et b : chaque point glisse de sa place dans a vers sa place dans b."""
    p, q = warp(a, ab, t), warp(b, ba, 1 - t)
    pa, qa = np.clip(p[..., 3], 0, 255), np.clip(q[..., 3], 0, 255)
    # là où une seule des deux vues montre la voiture (partie qui apparaît ou disparaît), c'est elle qui compte
    wp, wq = (1 - t) * (pa + 1), t * (qa + 1)
    rgb = (p[..., :3] * wp[..., None] / (pa[..., None] + 1) + q[..., :3] * wq[..., None] / (qa[..., None] + 1)) / (wp + wq)[..., None]
    al = np.clip(((1 - t) * pa + t * qa - 90) / 75, 0, 1) * 255
    n, lab, st, _ = cv2.connectedComponentsWithStats((al > 60).astype(np.uint8))
    big = 1 + int(np.argmax(st[1:, cv2.CC_STAT_AREA]))
    al *= cv2.dilate((lab == big).astype(np.uint8), np.ones((3, 3), np.uint8))
    al = cv2.GaussianBlur(al.astype(np.float32), (0, 0), 0.7)
    return np.dstack([np.clip(rgb * 255, 0, 255) * al[..., None] / 255, al])


views = []
for i in range(len(frames) - 1):
    ab, ba = motion(frames[i], frames[i + 1]), motion(frames[i + 1], frames[i])
    views += [frames[i]] + [between(frames[i], frames[i + 1], k / SUB, ab, ba) for k in range(1, SUB)]
views.append(frames[-1])
out = Image.new('RGBA', (1024, 2048), (0, 0, 0, 0))
for i, f in enumerate(views):
    f = np.dstack([np.asarray(Image.fromarray(f[..., z].astype(np.float32)).resize((W, H), Image.LANCZOS)) for z in range(4)])
    f[..., :3] /= np.maximum(f[..., 3:4], 1) / 255
    f = Image.fromarray(np.clip(f, 0, 255).round().astype(np.uint8), 'RGBA')
    out.paste(f, (i % 3 * W, i // 3 * H))
out.save(sys.argv[2], lossless=False, quality=90, alpha_quality=100, method=6, exact=True)
