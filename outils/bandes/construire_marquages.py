#!/usr/bin/env python3
"""
Fabrique marquages.bin : passages pour piétons et lignes d'arrêt de Belgique (OpenStreetMap), dessinés au sol dans la
vue 3D. Seuls les passages vraiment peints sont gardés. Le fichier est petit, il est livré avec l'appli.

Utilisation : construire_marquages.py belgium.osm.pbf marquages.bin
Données © contributeurs OpenStreetMap, licence ODbL.

Format (petit-boutiste) : « M208 », nombre de cases, puis (clé, position, longueur) ; chaque case est comprimée
(deflate) : nombre de points, puis pour chacun : sorte (1 passage, 2 feu, 3 stop, 4 cédez le passage), sens de la marche
(0 inconnu, sinon 1 + cap * 254 / 360), latitude et longitude (écart avec le point précédent, en millionièmes de degré).
"""
import collections
import math
import struct
import sys
import zlib

import osmium

ROADS = {'motorway', 'motorway_link', 'trunk', 'trunk_link', 'primary', 'primary_link', 'secondary', 'secondary_link', 'tertiary',
         'tertiary_link', 'unclassified', 'residential', 'road', 'living_street'}
CLAT, CLON = 20000, 30000
PAINTED = {'zebra', 'marked', 'uncontrolled', 'traffic_signals', 'pelican', 'toucan'}


def kind(t):
    h = t.get('highway')
    if h == 'crossing' or t.get('crossing') in PAINTED:
        c, m = t.get('crossing'), t.get('crossing:markings')
        if m in ('no', 'dots') or c in ('unmarked', 'no', 'informal') or t.get('crossing_ref') in ('toucan',) and m is None and c is None:
            return 0
        return 1 if (m or c in PAINTED or t.get('crossing_ref') == 'zebra') else 0
    return {'traffic_signals': 2, 'stop': 3, 'give_way': 4}.get(h, 0)


def zz(b, v):
    v = (v << 1) if v >= 0 else ((-v << 1) - 1)
    while v > 127:
        b.append((v & 127) | 128)
        v >>= 7
    b.append(v)


def main():
    src, out = sys.argv[1], sys.argv[2]
    pts, deg = {}, collections.Counter()
    for o in osmium.FileProcessor(src).with_filter(osmium.filter.KeyFilter('highway', 'crossing')):
        if o.is_node():
            k = kind(o.tags)
            if k:
                t = o.tags
                pts[o.id] = (k, t.get('traffic_signals:direction') or t.get('direction') or '')
        elif o.is_way() and o.tags.get('highway') in ROADS and o.tags.get('area') != 'yes':
            r = [n.ref for n in o.nodes]
            for x in r[1:-1]:
                deg[x] += 2
            deg[r[0]] += 1
            deg[r[-1]] += 1
    cells = collections.defaultdict(dict)
    n = collections.Counter()
    for o in osmium.FileProcessor(src).with_locations().with_filter(osmium.filter.KeyFilter('highway')):
        if not o.is_way() or o.tags.get('highway') not in ROADS or o.tags.get('area') == 'yes':
            continue
        t = o.tags
        ow = t.get('oneway') in ('yes', '1', 'true') or t.get('junction') in ('roundabout', 'circular') or t.get('highway') == 'motorway'
        rev = t.get('oneway') in ('-1', 'reverse')
        r = [x.ref for x in o.nodes]
        if not any(x in pts for x in r):
            continue
        try:
            co = [(x.lat, x.lon) for x in o.nodes]
        except Exception:
            continue
        kx = 111320 * math.cos(math.radians(co[0][0]))
        cum = [0.0]
        for (a, b), (c, d) in zip(co, co[1:]):
            cum.append(cum[-1] + math.hypot((d - b) * kx, (c - a) * 110540))
        for i, x in enumerate(r):
            if x not in pts:
                continue
            k, d = pts[x]
            la, lo = int(round(co[i][0] * 1e6)), int(round(co[i][1] * 1e6))
            h = 0
            if k > 1:
                if deg[x] >= 3:             # au milieu du carrefour : on ne sait pas où est la ligne
                    continue
                if ow:
                    s = 1
                elif rev or d in ('backward',):
                    s = -1
                elif d == 'forward':
                    s = 1
                else:                       # vers le carrefour le plus proche
                    fw = min([cum[j] - cum[i] for j in range(i + 1, len(r)) if deg[r[j]] >= 3] or [1e9])
                    bw = min([cum[i] - cum[j] for j in range(i) if deg[r[j]] >= 3] or [1e9])
                    if min(fw, bw) > 45:
                        continue
                    s = 1 if fw <= bw else -1
                a, b = (max(0, i - 1), i) if i else (0, 1)
                g = math.degrees(math.atan2((co[b][1] - co[a][1]) * kx, (co[b][0] - co[a][0]) * 110540))
                h = 1 + int(round(((g if s > 0 else g + 180) % 360) * 254 / 360)) % 254
            cells[(la // CLAT, lo // CLON)][(la, lo, k)] = h
            n[k] += 1
    keys, blocks = sorted(cells), []
    for i, j in keys:
        b = bytearray()
        l = sorted(cells[(i, j)].items())
        zz(b, len(l))
        pa, po = i * CLAT, j * CLON
        for (la, lo, k), h in l:
            b.append(k)
            b.append(h)
            zz(b, la - pa)
            zz(b, lo - po)
            pa, po = la, lo
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        blocks.append(c.compress(bytes(b)) + c.flush())
    pos = 8 + 12 * len(keys)
    with open(out, 'wb') as w:
        w.write(b'M208' + struct.pack('<i', len(keys)))
        for (i, j), bl in zip(keys, blocks):
            w.write(struct.pack('<iII', i << 16 | j, pos, len(bl)))
            pos += len(bl)
        for bl in blocks:
            w.write(bl)
    print('passages %d, feux %d, stops %d, cédez le passage %d ; %d cases, %.2f Mo' % (n[1], n[2], n[3], n[4], len(keys), pos / 1e6))


main()
