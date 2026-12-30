#!/usr/bin/env python3
"""Planche de la 208 vue de derrière pour la vue 3D : les images de l'accueil (9 angles, de 20° à gauche à 20° à droite), détourées du plateau.
   voiture.py dossier-des-images sortie.webp"""
import sys
from collections import deque
import numpy as np
from PIL import Image, ImageFilter

A = list(range(120, 161, 5))
W, H = 336, 184
out = Image.new('RGBA', (1024, 1024), (0, 0, 0, 0))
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
    f = np.dstack([np.asarray(Image.fromarray(f[..., z]).crop((400 - 231, 58, 400 + 231, 58 + 253)).resize((W, H), Image.LANCZOS)) for z in range(4)])
    f[..., :3] /= np.maximum(f[..., 3:4], 1) / 255
    f = Image.fromarray(np.clip(f, 0, 255).round().astype(np.uint8), 'RGBA')
    out.paste(f, (i % 3 * W, i // 3 * H))
out.save(sys.argv[2], lossless=False, quality=92, alpha_quality=100, method=6, exact=True)
