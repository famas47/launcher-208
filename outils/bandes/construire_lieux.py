#!/usr/bin/env python3
"""
Fabrique lieux.bin : parkings (surface, nombre de places), places de stationnement une par une, stationnement le long des
rues, stations-service, bornes de recharge et hôpitaux de Belgique (OpenStreetMap), pour la vue 3D. Livré avec l'appli.

Utilisation : construire_lieux.py belgium.osm.pbf lieux.bin
Données © contributeurs OpenStreetMap, licence ODbL.

Format (petit-boutiste) : « L208 », nombre de cases, puis (clé, position, longueur) ; chaque case est comprimée
(deflate) : nombre d'objets, puis pour chacun sa sorte et :
 1 parking : drapeaux (1 privé, 2 à étages, 4 souterrain), places (0 inconnu), nombre de points, points
 2 place : angle (180° = 256), largeur et longueur (dm), centre
 3 le long d'une rue : côtés (1 gauche, 2 droite), sens (0 en long, 1 en épi, 2 en bataille), nombre de points, points
 4 lieu : sorte (1 carburant, 2 recharge, 3 hôpital, 4 parking), drapeaux, places, nom, position
Positions : écart avec la précédente, en millionièmes de degré.
"""
import collections
import math
import struct
import sys
import zlib

import osmium
import shapely
from shapely.geometry import LineString, Polygon

CLAT, CLON = 20000, 30000
ROADS = {'trunk', 'primary', 'secondary', 'tertiary', 'unclassified', 'residential', 'road', 'living_street'}


class Out:
    def __init__(self):
        self.b = bytearray()

    def u8(self, v):
        self.b.append(max(0, min(255, int(v))))

    def var(self, v):
        v = int(v)
        while v > 127:
            self.b.append((v & 127) | 128)
            v >>= 7
        self.b.append(v)

    def zz(self, v):
        self.var((v << 1) if v >= 0 else ((-v << 1) - 1))

    def text(self, s):
        e = s.encode('utf-8')[:60].decode('utf-8', 'ignore').encode('utf-8')
        self.var(len(e))
        self.b += e


def integer(v):
    try:
        return max(0, min(20000, int(float(str(v).split(';')[0]))))
    except Exception:
        return 0


def private(t):
    return t.get('access') in ('private', 'no', 'permit', 'residents') or t.get('motor_vehicle') in ('private', 'no')


def meters(pts):
    la0, lo0 = pts[0]
    kx = 111320 * math.cos(math.radians(la0))
    return [((lo - lo0) * kx, (la - la0) * 110540) for la, lo in pts], la0, lo0, kx


cells = collections.defaultdict(list)       # case -> [(ordre, fonction d'écriture)]
count = collections.Counter()


def add(la, lo, head, pts):
    """head : octets de l'objet ; pts : points (degrés) écrits après, à partir du coin de la case."""
    k = (int(la * 1e6) // CLAT, int(lo * 1e6) // CLON)
    e = Out()
    e.b += head
    pa, po = k[0] * CLAT, k[1] * CLON
    for a, b in pts:
        a, b = int(round(a * 1e6)), int(round(b * 1e6))
        e.zz(a - pa)
        e.zz(b - po)
        pa, po = a, b
    cells[k].append(bytes(e.b))


def poi(kind, fl, cap, name, la, lo):
    e = Out()
    e.u8(4)
    e.u8(kind)
    e.u8(fl)
    e.var(cap)
    e.text(name)
    add(la, lo, e.b, [(la, lo)])
    count['lieu %d' % kind] += 1


def flags(t):
    p = t.get('parking')
    return (1 if private(t) else 0) | (2 if p == 'multi-storey' else 0) | (4 if p == 'underground' else 0)


def area(t, ring):
    """Une surface : parking, place, station-service..."""
    a = t.get('amenity')
    m, la0, lo0, kx = meters(ring)
    try:
        g = Polygon(m)
        if not g.is_valid:
            g = g.buffer(0)
        if g.geom_type != 'Polygon' or g.is_empty:
            return
    except Exception:
        return
    c = g.representative_point()
    la, lo = la0 + c.y / 110540, lo0 + c.x / kx
    if a == 'parking_space':
        r = g.minimum_rotated_rectangle
        if r.geom_type != 'Polygon':
            return
        q = list(r.exterior.coords)
        e0, e1 = math.dist(q[0], q[1]), math.dist(q[1], q[2])
        l, w = max(e0, e1), min(e0, e1)
        if not (1.6 <= w <= 25 and 3 <= l <= 60) or g.area < 0.7 * l * w:
            return
        i = 0 if e0 >= e1 else 1
        an = math.degrees(math.atan2(q[i + 1][0] - q[i][0], q[i + 1][1] - q[i][1])) % 180    # direction de la longueur
        cx, cy = r.centroid.x, r.centroid.y
        ux, uy = math.sin(math.radians(an)), math.cos(math.radians(an))
        cap = integer(t.get('capacity'))
        # plusieurs places dessinées d'un seul bloc : on les sépare
        n, along = 1, True
        if w > 3.9 and w >= 4.2 and l > 6.5:
            n = max(1, round(l / 2.5))              # places perpendiculaires à la longueur du bloc
        elif w <= 3.4 and l > 9:
            n, along = max(1, round(l / 5.6)), False  # places l'une derrière l'autre
        if cap > 1 and n > 1:
            n = cap
        if n > 40 or (n == 1 and not (w <= 5.5 and l <= 14)):
            return
        for j in range(n):
            s = (j + 0.5) / n * l - l / 2
            e = Out()
            e.u8(2)
            if n > 1 and along:
                e.u8(int(round(((an + 90) % 180) * 256 / 180)) % 256)
                e.u8(l / n * 10)
                e.u8(w * 10)
            else:
                e.u8(int(round(an * 256 / 180)) % 256)
                e.u8(w * 10)
                e.u8(l / n * 10)
            y, x = la0 + (cy + uy * s) / 110540, lo0 + (cx + ux * s) / kx
            add(y, x, e.b, [(y, x)])
            count['place'] += 1
        return
    if a == 'parking':
        fl, cap = flags(t), integer(t.get('capacity'))
        big = g.area > 700 or cap >= 25
        if not fl & 6 and g.area > 25:
            s = g.simplify(0.35)
            if s.geom_type == 'Polygon':
                p = list(s.exterior.coords)[:-1]
                if 3 <= len(p) <= 120:
                    e = Out()
                    e.u8(1)
                    e.u8(fl)
                    e.var(cap)
                    e.var(len(p))
                    add(la, lo, e.b, [(la0 + y / 110540, lo0 + x / kx) for x, y in p])
                    count['parking'] += 1
        if (big or fl & 6) and not fl & 1 and t.get('parking') not in ('street_side', 'lane'):
            poi(4, fl, cap, t.get('name') or '', la, lo)
    elif a in ('fuel', 'charging_station', 'hospital'):
        place(t, la, lo)


def place(t, la, lo):
    a = t.get('amenity')
    if a == 'fuel':
        poi(1, 0, 0, t.get('brand') or t.get('name') or t.get('operator') or '', la, lo)
    elif a == 'charging_station' and not private(t):
        poi(2, 0, integer(t.get('capacity')), t.get('operator') or t.get('network') or '', la, lo)
    elif a == 'hospital':
        poi(3, 0, 0, t.get('name') or '', la, lo)


def street(t):
    """(côtés, sens) du stationnement le long d'une rue, ou None."""
    sides, ori = 0, 0
    for bit, side in ((1, 'left'), (2, 'right')):
        v = t.get('parking:' + side) or t.get('parking:both')
        if v in ('lane', 'street_side', 'on_kerb', 'half_on_kerb', 'yes'):
            sides |= bit
            o = t.get('parking:%s:orientation' % side) or t.get('parking:both:orientation')
            ori = max(ori, {'diagonal': 1, 'perpendicular': 2}.get(o, 0))
        elif v is None:
            v = t.get('parking:lane:' + side) or t.get('parking:lane:both')
            if v in ('parallel', 'diagonal', 'perpendicular'):
                sides |= bit
                ori = max(ori, {'diagonal': 1, 'perpendicular': 2}.get(v, 0))
    return (sides, ori) if sides else None


def main():
    src, out = sys.argv[1], sys.argv[2]
    want = ('parking', 'parking_space', 'fuel', 'charging_station', 'hospital', 'parking_entrance')
    fp = osmium.FileProcessor(src).with_areas(osmium.filter.TagFilter(*[('amenity', w) for w in want]))
    for o in fp.with_filter(osmium.filter.KeyFilter('amenity', 'highway')):
        t = o.tags
        a = t.get('amenity')
        if o.is_node():
            if not o.location.valid():
                continue
            la, lo = o.location.lat, o.location.lon
            if a == 'parking' and not private(t) and (integer(t.get('capacity')) >= 25 or flags(t) & 6):
                poi(4, flags(t), integer(t.get('capacity')), t.get('name') or '', la, lo)
            elif a in ('fuel', 'charging_station', 'hospital'):
                place(t, la, lo)
        elif o.is_area():
            if a not in want:
                continue
            for r in o.outer_rings():
                p = [(n.lat, n.lon) for n in r if n.location.valid()]
                if len(p) >= 4:
                    area(t, p)
        elif o.is_way() and t.get('highway') in ROADS and t.get('area') != 'yes':
            s = street(t)
            if not s:
                continue
            try:
                p = [(n.lat, n.lon) for n in o.nodes]
            except Exception:
                continue
            m, la0, lo0, kx = meters(p)
            q = [(la0 + y / 110540, lo0 + x / kx) for x, y in LineString(m).simplify(0.3).coords] if len(p) > 2 else p
            # une copie dans chaque case traversée
            ks = {}
            for (a0, b0), (a1, b1) in zip(q, q[1:]):
                n = int(max(abs(a1 - a0) * 1e6 / CLAT, abs(b1 - b0) * 1e6 / CLON) * 4) + 1
                for i in range(n + 1):
                    y, x = a0 + (a1 - a0) * i / n, b0 + (b1 - b0) * i / n
                    ks.setdefault((int(y * 1e6) // CLAT, int(x * 1e6) // CLON), (y, x))
            for y, x in ks.values():
                e = Out()
                e.u8(3)
                e.u8(s[0])
                e.u8(s[1])
                e.var(len(q))
                add(y, x, e.b, q)
            count['rue'] += 1
    keys, blocks = sorted(cells), []
    for k in keys:
        e = Out()
        e.var(len(cells[k]))
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        blocks.append(c.compress(bytes(e.b) + b''.join(sorted(cells[k], key=lambda b: b[0]))) + c.flush())
    pos = 8 + 12 * len(keys)
    with open(out, 'wb') as w:
        w.write(b'L208' + struct.pack('<i', len(keys)))
        for (i, j), bl in zip(keys, blocks):
            w.write(struct.pack('<iII', i << 16 | j, pos, len(bl)))
            pos += len(bl)
        for bl in blocks:
            w.write(bl)
    print(dict(count), '; %d cases, %.2f Mo' % (len(keys), pos / 1e6))


main()
