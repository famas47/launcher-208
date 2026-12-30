#!/usr/bin/env python3
"""
Fabrique le fichier de la vue 3D du Launcher 208 : la Belgique découpée en petites cases d'environ 400 m, avec
tout ce que l'autoradio doit dessiner, déjà calculé (pour qu'il ait le moins de travail possible en roulant) :
routes (largeur, bandes, carrefours), voies ferrées, eau, verdure, forêts, arbres, feux, bâtiments et noms de rue.

  construire3d.py belgium.osm.pbf dossier-ou-fichiers-parquet... sortie.bin

Routes, eau, verdure : © contributeurs OpenStreetMap (ODbL). Bâtiments : EUBUCCO v0.2 (ODbL), qui réunit les données
officielles de Flandre (3D GRB), de Wallonie et de Bruxelles (UrbIS), complétées par OpenStreetMap et Microsoft.

Format (petit-boutiste) :
  « L3D1 », nombre de cases, puis pour chaque case (triées) : clé (iy << 16 | ix), position, taille ; puis les cases,
  compressées (deflate brut). Coordonnées dans une case : décimètres depuis son coin sud-ouest.
"""
import collections
import gc
import glob
import math
import multiprocessing as mp
import os
import struct
import sys
import time
import zlib

import mapbox_earcut as earcut
import numpy as np
import osmium
import shapely
from shapely.geometry import LineString

DLAT, DLON = 0.0036, 0.0056
KY = 110540.0
T0 = time.time()


def log(*a):
    print('[%5.0f s]' % (time.time() - T0), *a, flush=True)


def kx_of(iy):
    return 111320.0 * math.cos(math.radians((iy + 0.5) * DLAT))


def key(ix, iy):
    return (int(iy) << 16) | int(ix)


# ---------------------------------------------------------------------------------------------------- codage
class Out:
    def __init__(self):
        self.b = bytearray()

    def u8(self, v):
        self.b.append(v & 255)

    def var(self, v):
        v = int(v)
        while v > 127:
            self.b.append((v & 127) | 128)
            v >>= 7
        self.b.append(v)

    def zz(self, v):
        v = int(v)
        self.var((v << 1) if v >= 0 else ((-v << 1) - 1))

    def text(self, s):
        e = s.encode('utf-8')[:120]
        self.var(len(e))
        self.b += e


# ---------------------------------------------------------------------------------------------------- routes
# classe, largeur habituelle (sens unique, double sens), bandes habituelles (sens unique, double sens)
CLS = {
    'motorway': (0, 11.0, 14.5, 2, 4), 'motorway_link': (1, 5.5, 8.0, 1, 2),
    'trunk': (1, 7.6, 9.0, 2, 2), 'trunk_link': (1, 5.0, 7.0, 1, 2),
    'primary': (2, 5.5, 8.0, 1, 2), 'primary_link': (2, 4.5, 7.0, 1, 2),
    'secondary': (3, 5.0, 7.2, 1, 2), 'secondary_link': (3, 4.2, 6.5, 1, 2),
    'tertiary': (4, 4.6, 6.6, 1, 2), 'tertiary_link': (4, 4.0, 6.0, 1, 2),
    'unclassified': (5, 4.2, 5.4, 1, 1), 'residential': (5, 4.2, 5.6, 1, 1), 'road': (5, 4.2, 5.4, 1, 1),
    'busway': (5, 3.5, 6.5, 1, 1), 'living_street': (5, 4.0, 5.0, 1, 1), 'service': (6, 3.2, 3.6, 1, 1),
    'track': (7, 2.6, 2.6, 0, 0), 'pedestrian': (7, 4.0, 4.0, 0, 0), 'footway': (7, 1.7, 1.7, 0, 0),
    'path': (7, 1.5, 1.5, 0, 0), 'cycleway': (7, 2.0, 2.0, 0, 0), 'steps': (7, 1.7, 1.7, 0, 0),
}
C_RAIL, C_TRAM, C_STREAM = 8, 9, 10
F_ONEWAY, F_BRIDGE, F_TUNNEL, F_J0, F_J1, F_ROUND = 1, 2, 4, 8, 16, 32


def num(v, d=None):
    try:
        return float(v.replace(',', '.').replace('m', '').strip())
    except Exception:
        return d


def road_attrs(t):
    hw = t.get('highway')
    c, w1, w2, l1, l2 = CLS[hw]
    ow = t.get('oneway') in ('yes', '1', 'true', '-1') or t.get('junction') in ('roundabout', 'circular') or hw == 'motorway'
    lanes = num(t.get('lanes', ''), None) if 'lanes' in t else None
    w = w1 if ow else w2
    n = l1 if ow else l2
    if lanes and 1 <= lanes <= 8 and c <= 5:
        n = int(lanes)
        lw = 3.6 if c == 0 else 3.4 if c == 1 else 3.1
        side = 3.6 if c == 0 else 0.8
        w = max(3.6, n * lw + side)
    if 'width' in t:
        ww = num(t['width'])
        if ww and 1 <= ww <= 30:
            w = ww
    if c == 5 and not (lanes and lanes >= 2 and w >= 6):
        n = 1
    fl = (F_ONEWAY if ow else 0)
    if t.get('bridge') not in (None, 'no'):
        fl |= F_BRIDGE
    if t.get('tunnel') not in (None, 'no') or t.get('covered') == 'yes':
        fl |= F_TUNNEL
    if t.get('junction') in ('roundabout', 'circular'):
        fl |= F_ROUND
    lay = num(t.get('layer', '0'), 0) or 0
    return c, w, n, fl, int(max(-5, min(5, lay)))


GREEN = {('landuse', 'forest'): 3, ('natural', 'wood'): 3,
         ('landuse', 'grass'): 2, ('landuse', 'village_green'): 2, ('landuse', 'recreation_ground'): 2,
         ('landuse', 'cemetery'): 2, ('landuse', 'flowerbed'): 2, ('landuse', 'allotments'): 2,
         ('leisure', 'park'): 2, ('leisure', 'garden'): 2, ('leisure', 'pitch'): 2, ('leisure', 'golf_course'): 2,
         ('leisure', 'playground'): 2, ('natural', 'scrub'): 2, ('natural', 'heath'): 2, ('natural', 'grassland'): 2,
         ('landuse', 'meadow'): 1, ('landuse', 'farmland'): 1, ('landuse', 'orchard'): 1, ('landuse', 'vineyard'): 1,
         ('natural', 'water'): 4, ('landuse', 'basin'): 4, ('landuse', 'reservoir'): 4, ('waterway', 'riverbank'): 4,
         ('waterway', 'dock'): 4, ('natural', 'beach'): 5, ('natural', 'sand'): 5}


def area_kind(t):
    if t.get('water') in ('wastewater', 'fountain') or t.get('location') == 'underground':
        return 0
    for k in ('natural', 'landuse', 'leisure', 'waterway'):
        v = t.get(k)
        if v is not None:
            r = GREEN.get((k, v))
            if r:
                return r
    return 0


# ---------------------------------------------------------------------------------------------------- lecture
def read_osm(src):
    ways, rails, streams, pts = [], [], [], []
    deg = collections.Counter()
    areas = collections.defaultdict(list)   # case -> [(sorte, wkb)]
    names, name_idx = [''], {'': 0}
    wkb = osmium.geom.WKBFactory()
    n_area = 0
    keys = ('highway', 'railway', 'waterway', 'natural', 'landuse', 'leisure')
    fp = osmium.FileProcessor(src).with_areas(osmium.filter.KeyFilter('natural', 'landuse', 'leisure', 'waterway')) \
        .with_filter(osmium.filter.KeyFilter(*keys))
    for o in fp:
        t = o.tags
        if o.is_node():
            if not o.location.valid():
                continue
            if t.get('natural') == 'tree':
                pts.append((o.location.lon, o.location.lat, 0))
            elif t.get('highway') == 'traffic_signals':
                pts.append((o.location.lon, o.location.lat, 1))
            continue
        if o.is_area():
            k = area_kind(t)
            if not k:
                continue
            try:
                g = shapely.from_wkb(bytes.fromhex(wkb.create_multipolygon(o)))
            except Exception:
                continue
            tol = 0.0000045 if k in (2, 4) else 0.000009
            g = shapely.simplify(g, tol)
            if g.is_empty:
                continue
            if not g.is_valid:
                g = shapely.make_valid(g)
            n_area += 1
            cut_area(g, k, areas)
            continue
        if not o.is_way():
            continue
        hw = t.get('highway')
        rw = t.get('railway')
        ww = t.get('waterway')
        row = t.get('natural') == 'tree_row'
        if not (hw in CLS or rw in ('rail', 'tram', 'light_rail', 'subway') or ww in ('river', 'canal', 'stream') or row):
            continue
        if hw in CLS and t.get('area') == 'yes':
            continue
        try:
            co = [(n.lon, n.lat) for n in o.nodes]
            rf = [n.ref for n in o.nodes]
        except Exception:
            continue
        if len(co) < 2:
            continue
        if row:
            tree_row(co, pts)
        elif hw in CLS:
            c, w, n, fl, lay = road_attrs(t)
            nm = t.get('name') or ''
            if not nm and c <= 1:
                nm = t.get('ref') or ''
            if c >= 7:
                nm = ''
            if nm not in name_idx:
                name_idx[nm] = len(names)
                names.append(nm)
            ways.append((co, rf, c, w, n, fl, lay, name_idx[nm]))
            if c <= 6:
                deg[rf[0]] += 1
                deg[rf[-1]] += 1
                for r in rf[1:-1]:
                    deg[r] += 2
        elif rw:
            if t.get('tunnel') not in (None, 'no') or rw == 'subway' or t.get('service') in ('yard', 'spur'):
                continue
            rails.append((co, C_TRAM if rw == 'tram' else C_RAIL, F_BRIDGE if t.get('bridge') not in (None, 'no') else 0,
                          int(max(-5, min(5, num(t.get('layer', '0'), 0) or 0)))))
        elif t.get('tunnel') in (None, 'no'):
            streams.append((co, {'river': 8.0, 'canal': 12.0, 'stream': 1.6}[ww]))
    log('OpenStreetMap : %d routes et chemins, %d voies ferrées, %d cours d\'eau, %d zones, %d arbres et feux'
        % (len(ways), len(rails), len(streams), n_area, len(pts)))
    return ways, deg, rails, streams, pts, areas, names


def tree_row(co, pts):
    kx = 111320 * math.cos(math.radians(co[0][1]))
    left = 0.0
    for (a, b), (c, d) in zip(co, co[1:]):
        L = math.hypot((c - a) * kx, (d - b) * KY)
        s = left
        while s < L:
            r = s / L
            pts.append((a + (c - a) * r, b + (d - b) * r, 0))
            s += 9.0
        left = s - L


BAD = [0]


def clip(g, x0, y0, x1, y1):
    """Morceau d'une zone dans un rectangle ; une zone mal dessinée est réparée, au pire laissée de côté."""
    try:
        return shapely.clip_by_rect(g, x0, y0, x1, y1)
    except Exception:
        BAD[0] += 1
        try:
            return shapely.intersection(shapely.make_valid(g), shapely.box(x0, y0, x1, y1))
        except Exception:
            return shapely.Polygon()


def cut_area(g, k, areas):
    """Découpe une zone dans les cases (en coupant en deux à chaque fois : rapide même pour une grande forêt)."""
    x0, y0, x1, y1 = g.bounds
    st = [(g, int(x0 / DLON), int(x1 / DLON), int(y0 / DLAT), int(y1 / DLAT))]
    while st:
        g, i0, i1, j0, j1 = st.pop()
        if g.is_empty:
            continue
        if i0 == i1 and j0 == j1:
            areas[key(i0, j0)].append((k, shapely.to_wkb(g)))
            continue
        if i1 - i0 >= j1 - j0:
            m = (i0 + i1) // 2
            b = g.bounds
            c = (m + 1) * DLON
            st.append((clip(g, b[0] - 1, b[1] - 1, c, b[3] + 1), i0, m, j0, j1))
            st.append((clip(g, c, b[1] - 1, b[2] + 1, b[3] + 1), m + 1, i1, j0, j1))
        else:
            m = (j0 + j1) // 2
            b = g.bounds
            c = (m + 1) * DLAT
            st.append((clip(g, b[0] - 1, b[1] - 1, b[2] + 1, c), i0, i1, j0, m))
            st.append((clip(g, b[0] - 1, c, b[2] + 1, b[3] + 1), i0, i1, m + 1, j1))


def split_line(co, tiles, item):
    """Coupe une ligne au bord des cases. item(morceau, longueur déjà parcourue, vrai début, vraie fin) -> objet."""
    kx = 111320 * math.cos(math.radians(co[0][1]))
    # simplification légère (30 cm) : moins de points à dessiner, même dessin
    if len(co) > 2:
        a = np.asarray(co, dtype=float)
        ls = shapely.simplify(LineString(a * [kx, KY]), 0.3, preserve_topology=False)
        co = [(p[0] / kx, p[1] / KY) for p in ls.coords]
    cur, cur_key, s, s_cur, first = [co[0]], None, 0.0, 0.0, True
    done = []
    for (ax, ay), (bx, by) in zip(co, co[1:]):
        cuts = [0.0, 1.0]
        for a, b, D in ((ax, bx, DLON), (ay, by, DLAT)):
            lo, hi = sorted((a / D, b / D))
            for q in range(math.floor(lo) + 1, math.ceil(hi)):
                cuts.append((q * D - a) / (b - a))
        cuts = sorted(set(c for c in cuts if 0 <= c <= 1))
        L = math.hypot((bx - ax) * kx, (by - ay) * KY)
        for c0, c1 in zip(cuts, cuts[1:]):
            m = (c0 + c1) / 2
            k = key((ax + (bx - ax) * m) / DLON, (ay + (by - ay) * m) / DLAT)
            p0 = (ax + (bx - ax) * c0, ay + (by - ay) * c0)
            p1 = (ax + (bx - ax) * c1, ay + (by - ay) * c1)
            if cur_key is not None and k != cur_key:
                done.append((cur_key, cur, s_cur))
                cur = [p0]
                s_cur = s + L * c0
            cur_key = k
            cur.append(p1)
        s += L
    if cur_key is not None and len(cur) > 1:
        done.append((cur_key, cur, s_cur))
    for i, (k, c, s0) in enumerate(done):
        tiles[k].append(item(c, s0, i == 0, i == len(done) - 1))


# ---------------------------------------------------------------------------------------------------- bâtiments
def buildings(files, bbox=None):
    """Bâtiments codés, case par case : {clé: [octets]}. Traités région par région pour tenir en mémoire."""
    import pyarrow.parquet as pq
    from pyproj import Transformer
    tr = Transformer.from_crs(3035, 4326, always_xy=True)
    out = collections.defaultdict(list)
    tot = kept = walls = hid = 0
    for f in files:
        t = pq.read_table(f, columns=['height', 'geometry'])
        h = t['height'].to_numpy(zero_copy_only=False).astype(np.float32)
        g = shapely.from_wkb(t['geometry'].to_numpy(zero_copy_only=False))
        del t
        tot += len(g)
        # multipolygones : la plus grande partie d'abord, chaque partie devient un bâtiment
        g, idx = shapely.get_parts(g, return_index=True)
        h = h[idx]
        area = shapely.area(g)
        ok = (shapely.get_type_id(g) == 3) & (area >= 12) & np.isfinite(h)
        g, h, area = g[ok], h[ok], area[ok]
        # hauteurs absurdes : trop basses pour un vrai bâtiment (bord du relevé), ou plus hautes que tout en Belgique
        h = np.where((h < 2.0) & (area > 40), 3.0, np.maximum(h, 1.8))
        h = np.where((h > 60) & (area < 60), 12.0, np.minimum(h, 180))
        g = shapely.polygons(shapely.get_exterior_ring(g))
        s = shapely.simplify(g, 0.4, preserve_topology=False)
        bad = shapely.is_empty(s) | (shapely.get_type_id(s) != 3) | (shapely.get_num_coordinates(s) < 4)
        s = np.where(bad, g, s)
        s = shapely.orient_polygons(s, exterior_cw=False)
        co, bi = shapely.get_coordinates(s, return_index=True)
        # murs cachés : ceux collés à un voisin au moins aussi haut (maisons mitoyennes) ne seront pas dessinés
        same = bi[1:] == bi[:-1]
        a, b, wi = co[:-1][same], co[1:][same], bi[:-1][same]
        d = b - a
        L = np.maximum(np.hypot(d[:, 0], d[:, 1]), 1e-6)
        n_ = np.stack([d[:, 1] / L, -d[:, 0] / L], 1) * 0.35   # vers l'extérieur
        hidden = np.ones(len(a), bool)
        tree = shapely.STRtree(s)
        for r in (0.2, 0.5, 0.8):
            idxs = np.nonzero(hidden)[0]
            p = shapely.points(a[idxs] + d[idxs] * r + n_[idxs])
            q, w = tree.query(p, predicate='within')
            m = (h[w] >= h[wi[idxs[q]]] - 0.6) & (w != wi[idxs[q]])
            hh = np.zeros(len(idxs), bool)
            hh[q[m]] = True
            hidden[idxs[~hh]] = False
        walls += len(a)
        hid += int(hidden.sum())
        lon, lat = tr.transform(co[:, 0], co[:, 1])
        cx, cy = shapely.get_x(shapely.centroid(s)), shapely.get_y(shapely.centroid(s))
        clon, clat = tr.transform(cx, cy)
        ix, iy = np.floor(clon / DLON).astype(int), np.floor(clat / DLAT).astype(int)
        k = (iy << 16) | ix
        area = shapely.area(s)
        imp = -(area * np.minimum(h, 60))
        order = np.lexsort((imp, k))
        start = np.searchsorted(bi, np.arange(len(s)))
        end = np.searchsorted(bi, np.arange(len(s)), side='right')
        wstart = np.searchsorted(wi, np.arange(len(s)))
        for o in order:
            if bbox and not (bbox[0] < clon[o] < bbox[2] and bbox[1] < clat[o] < bbox[3]):
                continue
            iyo, ixo = int(iy[o]), int(ix[o])
            kx = kx_of(iyo)
            sl = slice(start[o], end[o] - 1)
            # pas de 20 cm pour les bâtiments
            X = np.rint((lon[sl] - ixo * DLON) * kx * 5).astype(int)
            Y = np.rint((lat[sl] - iyo * DLAT) * KY * 5).astype(int)
            hd = hidden[wstart[o]:wstart[o] + len(X)]
            keep = np.ones(len(X), bool)
            keep[1:] = (X[1:] != X[:-1]) | (Y[1:] != Y[:-1])
            if keep.sum() < 3:
                continue
            X, Y, hd = X[keep], Y[keep], hd[keep]
            if len(X) > 120:
                st = len(X) // 100 + 1
                X, Y, hd = X[::st], Y[::st], np.zeros(len(X[::st]), bool)
            e = Out()
            e.var(int(round(h[o] * 5)))
            e.var(len(X))
            for q in range(0, len(X), 7):
                m = 0
                for z in range(q, min(q + 7, len(X))):
                    if hd[z]:
                        m |= 1 << (z - q)
                e.u8(m)
            px = py = 0
            for x, y in zip(X.tolist(), Y.tolist()):
                e.zz(x - px)
                e.zz(y - py)
                px, py = x, y
            out[int(k[o])].append((float(imp[o]), bytes(e.b)))
            kept += 1
        log('bâtiments', os.path.basename(f), ':', len(s), 'gardés')
        del g, s, co, tree
    log('bâtiments : %d lus, %d gardés, murs cachés %.0f %%' % (tot, kept, 100.0 * hid / max(1, walls)))
    return out


# ---------------------------------------------------------------------------------------------------- une case
G = {}


def triangles(kind, parts, k, ox, oy, kx):
    """Une sorte de zone dans une case, en triangles."""
    tris = []
    g = shapely.union_all([x for x in parts], grid_size=1e-7) if len(parts) > 1 else parts[0]
    g = shapely.transform(g, lambda a: np.stack([(a[:, 0] - ox) * kx, (a[:, 1] - oy) * KY], 1))
    if kind == 3:
        around = []
        for dk in (-65536, 0, 65536):
            for di in (-1, 0, 1):
                for r in G['roads'].get(k + dk + di, ()):
                    if r[1] <= 6 and not r[4] & F_TUNNEL:
                        around.append(LineString([((x - ox) * kx, (y - oy) * KY) for x, y in r[0]]).buffer(r[2] / 2 + 3.5, 3))
        if around:
            g = shapely.difference(g, shapely.union_all(around))
        g = shapely.simplify(g, 0.6)
    for p in shapely.get_parts(g):
        if p.geom_type != 'Polygon' or p.area < (4 if kind == 4 else 25):
            continue
        rings = [np.asarray(p.exterior.coords)[:-1]] + [np.asarray(r.coords)[:-1] for r in p.interiors
                                                        if shapely.Polygon(r).area > 25]
        v = np.vstack(rings)
        if len(v) < 3 or len(v) > 60000:
            continue
        ends = np.cumsum([len(r) for r in rings]).astype(np.uint32)
        t = earcut.triangulate_float64(v, ends)
        if len(t) >= 3:
            tris.append((kind, v, ends, t))
    return tris


def encode(k):
    ix, iy = k & 0xffff, k >> 16
    kx = kx_of(iy)
    ox, oy = ix * DLON, iy * DLAT
    e = Out()
    roads = G['roads'].get(k, ())

    def q(co):
        return [(int(round((x - ox) * kx * 10)), int(round((y - oy) * KY * 10))) for x, y in co]

    # --- zones, en triangles ; les forêts sont en relief : on y ouvre un passage autour des routes
    byk = collections.defaultdict(list)
    for kind, w in G['areas'].get(k, ()):
        byk[kind].append(shapely.from_wkb(w))
    tris = []
    for kind in sorted(byk):
        try:
            tris += triangles(kind, byk[kind], k, ox, oy, kx)
        except Exception:
            # zone mal dessinée : on essaie chaque morceau, réparé, et on laisse seulement le mauvais
            for g in byk[kind]:
                try:
                    tris += triangles(kind, [shapely.make_valid(g)], k, ox, oy, kx)
                except Exception:
                    G['bad'].value += 1
    e.var(len(tris))
    for kind, v, ends, t in tris:
        e.u8(kind)
        e.var(len(v))
        px = py = 0
        for x, y in np.rint(v * 10).astype(int).tolist():
            e.zz(x - px)
            e.zz(y - py)
            px, py = x, y
        e.var(len(ends))
        for z in ends.tolist():
            e.var(z)
        e.var(len(t) // 3)
        pi = 0
        for z in t.tolist():
            e.zz(z - pi)
            pi = z
    # --- noms de rue de la case
    loc = {}
    for r in roads:
        if r[7] and r[7] not in loc:
            loc[r[7]] = len(loc) + 1
    e.var(len(loc))
    for n in loc:
        e.text(G['names'][n])
    # --- lignes, des moins importantes aux plus importantes (ordre de dessin)
    rs = sorted(roads, key=lambda r: (r[6], -r[1]))
    e.var(len(rs))
    for co, c, w, n, fl, s0, lay, nm in rs:
        pp = q(co)
        pp = [p for i, p in enumerate(pp) if i == 0 or p != pp[i - 1]]
        if len(pp) < 2:
            pp = [pp[0], (pp[0][0] + 1, pp[0][1])]
        e.u8(c)
        e.u8(fl)
        e.zz(lay)
        e.u8(int(min(255, round(w * 5))))
        e.u8(n)
        e.u8(int(s0 % 12 * 20))
        e.var(loc.get(nm, 0))
        e.var(len(pp))
        px = py = 0
        for x, y in pp:
            e.zz(x - px)
            e.zz(y - py)
            px, py = x, y
    # --- points : arbres, feux
    ps = G['pts'].get(k, ())
    e.var(len(ps))
    for x, y, a in ps:
        (X, Y), = q([(x, y)])
        e.u8(a)
        e.var(max(0, X))
        e.var(max(0, Y))
    # --- bâtiments, du plus gros au plus petit (au loin, seuls les premiers sont dessinés)
    bs = sorted(G['bat'].get(k, ()), key=lambda z: z[0])
    e.var(len(bs))
    for _, b in bs:
        e.b += b
    c = zlib.compressobj(9, zlib.DEFLATED, -15)
    return k, c.compress(bytes(e.b)) + c.flush(), len(e.b)


def main():
    src, out = sys.argv[1], sys.argv[-1]
    files = []
    for a in sys.argv[2:-1]:
        files += sorted(glob.glob(a + '/*.parquet')) if os.path.isdir(a) else [a]
    bbox = tuple(float(x) for x in os.environ['BBOX'].split(',')) if os.environ.get('BBOX') else None
    G['bat'] = buildings(files, bbox)
    ways, deg, rails, streams, pts, areas, names = read_osm(src)
    roads = collections.defaultdict(list)
    for co, rf, c, w, n, fl, lay, nm in ways:
        cut = [0] + [i for i in range(1, len(rf) - 1) if deg[rf[i]] >= 3] + [len(rf) - 1] if c <= 6 else [0, len(rf) - 1]
        for i, j in zip(cut, cut[1:]):
            j0, j1 = c <= 6 and deg[rf[i]] >= 3, c <= 6 and deg[rf[j]] >= 3
            split_line(co[i:j + 1], roads, lambda m, s0, a, b, j0=j0, j1=j1: (
                m, c, w, n, fl | (F_J0 if a and j0 else 0) | (F_J1 if b and j1 else 0), s0, lay, nm))
    for co, c, fl, lay in rails:
        split_line(co, roads, lambda m, s0, a, b: (m, c, 2.6, 0, fl, s0, lay, 0))
    for co, w in streams:
        split_line(co, roads, lambda m, s0, a, b: (m, C_STREAM, w, 0, 0, s0, -1, 0))
    G['roads'], G['areas'], G['names'] = roads, areas, names
    del ways, deg, rails, streams
    pt = collections.defaultdict(list)
    for x, y, a in pts:
        pt[key(x / DLON, y / DLAT)].append((x, y, a))
    G['pts'] = pt
    G['bad'] = mp.get_context('fork').Value('i', 0)
    keys = sorted(set(roads) | set(areas) | set(pt) | set(G['bat']))
    if bbox:
        keys = [k for k in keys if bbox[0] <= ((k & 0xffff) + .5) * DLON <= bbox[2] and bbox[1] <= ((k >> 16) + .5) * DLAT <= bbox[3]]
    log('codage de %d cases' % len(keys))
    gc.collect()
    gc.freeze()  # la mémoire reste partagée entre les fils de travail
    idx, raw, big = [], 0, 0
    pos = 8 + 12 * len(keys)
    with open(out, 'wb') as f:
        f.write(b'\0' * pos)
        with mp.get_context('fork').Pool(os.cpu_count(), maxtasksperchild=6) as pool:  # processus renouvelés souvent : la mémoire reste stable
            for k, b, n in pool.imap(encode, keys, chunksize=100):
                f.write(b)
                idx.append((k, pos, len(b)))
                pos += len(b)
                raw += n
                big = max(big, n)
                if len(idx) % 20000 == 0:
                    log('  %d cases, %.0f Mo' % (len(idx), pos / 1e6))
        f.seek(0)
        f.write(b'L3D1' + struct.pack('<I', len(idx)))
        for k, p, n in idx:
            f.write(struct.pack('<III', k, p, n))
    log('zones réparées : %d, laissées de côté : %d' % (BAD[0], G['bad'].value))
    log('%s : %d cases, %.1f Mo (décompressé %.1f Mo, plus grosse case %d Ko)' % (out, len(idx), pos / 1e6, raw / 1e6, big // 1024))


if __name__ == '__main__':
    main()
