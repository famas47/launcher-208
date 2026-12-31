#!/usr/bin/env python3
"""
Fabrique bandes.bin : les bandes de circulation des routes de Belgique (OpenStreetMap), pour placer la voiture dans
la bonne bande : nombre de bandes dans chaque sens, bandes de bus, flèches peintes au sol, position de la ligne de la
carte par rapport à la chaussée. Seules les routes qui ne sont pas « ordinaires » sont écrites (une bande par sens, ou
une seule bande à sens unique : l'appli le sait déjà) : le fichier est petit, il est livré avec l'appli.

Utilisation : construire_bandes.py belgium.osm.pbf bandes.bin
Données © contributeurs OpenStreetMap, licence ODbL.

Format (petit-boutiste) : « B208 », nombre de cases, puis (clé, position, longueur) ; chaque case est comprimée
(deflate) : nombre de routes, puis pour chacune : drapeaux, bandes (4 bits dans le sens de la ligne, 4 bits en face),
bande centrale, largeur d'une bande (dm), décalage de la ligne (dm, + = la chaussée est à droite de la ligne),
flèches (un octet par bande, de gauche à droite dans le sens de la marche), points (millionièmes de degré).
"""
import collections
import struct
import sys
import zlib

import osmium

RANK = {'motorway': 0, 'motorway_link': 1, 'trunk': 1, 'trunk_link': 1, 'primary': 2, 'primary_link': 2, 'secondary': 3,
        'secondary_link': 3, 'tertiary': 4, 'tertiary_link': 4, 'unclassified': 5, 'residential': 5, 'road': 5,
        'living_street': 5, 'service': 6}
CLAT, CLON = 20000, 30000        # taille d'une case (millionièmes de degré)
F_ONEWAY, F_TURN, F_REV = 1, 2, 4
LEFT, THROUGH, RIGHT, MERGE, BUS = 1, 2, 4, 8, 128


def integer(v):
    try:
        return int(float(str(v).split(';')[0]))
    except Exception:
        return None


def turns(v, n):
    """« left|through|through;right » -> un octet par bande."""
    out = []
    for lane in v.split('|'):
        m = 0
        for x in lane.split(';'):
            x = x.strip()
            if x.startswith('merge'):
                m |= MERGE
            elif 'left' in x or x == 'reverse':
                m |= LEFT
            elif 'right' in x:
                m |= RIGHT
            elif x == 'through':
                m |= THROUGH
        out.append(m)
    return out if n is None or len(out) == n else None


def bus(t, d, n):
    """Bandes réservées aux bus dans un sens (« |designated », « no|designated »...)."""
    out = [0] * n
    for k in ('bus:lanes', 'psv:lanes'):
        v = t.get(k + d)
        if v and len(v.split('|')) == n:
            out = [BUS if x == 'designated' else 0 for x in v.split('|')]
    # une bande où les autres véhicules sont interdits
    for k in ('access:lanes', 'vehicle:lanes', 'motor_vehicle:lanes'):
        v = t.get(k + d)
        if v and len(v.split('|')) == n:
            out = [a | (BUS if x in ('no', 'private') else 0) for a, x in zip(out, v.split('|'))]
    return out


def lanes(t, hw):
    """(sens unique, bandes devant, en face, centrale, flèches devant, flèches en face, décalage en bandes) ou None."""
    r = RANK[hw]
    rev = t.get('oneway') in ('-1', 'reverse')
    ow = rev or t.get('oneway') in ('yes', '1', 'true') or t.get('junction') in ('roundabout', 'circular') or hw == 'motorway'
    n = integer(t.get('lanes')) if 'lanes' in t else None
    if n is not None and not 1 <= n <= 9:
        n = None
    if ow:
        tl = t.get('turn:lanes') or t.get('turn:lanes:forward') or (t.get('turn:lanes:backward') if rev else None)
        f = n or (len(tl.split('|')) if tl else None) or (2 if r <= 1 and not hw.endswith('_link') else 1)
        tf = turns(tl, f) if tl else None
        bf = bus(t, '', f)
        if any(bf):
            tf = [a | b for a, b in zip(tf or [0] * f, bf)]
        off = 0.0
        p = t.get('placement') or t.get('placement:forward')
        if p and ':' in p and p != 'transition':
            k, i = p.split(':')[0], integer(p.split(':')[1])
            if i and 1 <= i <= f:
                pos = {'left_of': i - 1, 'right_of': i, 'middle_of': i - 0.5}.get(k)
                if pos is not None:
                    off = f / 2 - pos       # milieu de la chaussée, à droite de la ligne de la carte
        return ow, rev, f, 0, 0, tf, None, off
    f, b = integer(t.get('lanes:forward')), integer(t.get('lanes:backward'))
    m = integer(t.get('lanes:both_ways')) or 0
    tlf, tlb = t.get('turn:lanes:forward'), t.get('turn:lanes:backward')
    if f is None and tlf:
        f = len(tlf.split('|'))
    if b is None and tlb:
        b = len(tlb.split('|'))
    if n is None and f is None and b is None:
        return None
    if n is None:
        n = (f or 1) + (b or 1) + m
    if f is None and b is None:
        if n == 1:
            f = b = 0                       # une seule bande pour les deux sens : on roule au milieu
        elif (n - m) % 2 == 0:
            f = b = (n - m) // 2
        else:
            f = b = (n - 1) // 2
            m = 1
    elif f is None:
        f = max(1, n - b - m)
    elif b is None:
        b = max(1, n - f - m)
    f, b, m = min(f, 8), min(b, 8), min(m, 1)
    tf = turns(tlf, f) if tlf else None
    tb = turns(tlb, b) if tlb else None
    for d in (':forward', ':backward'):
        k = f if d == ':forward' else b
        bb = bus(t, d, k)
        if any(bb):
            if d == ':forward':
                tf = [x | y for x, y in zip(tf or [0] * k, bb)]
            else:
                tb = [x | y for x, y in zip(tb or [0] * k, bb)]
    return False, False, f, b, m, tf, tb, 0.0


def ordinary(r, link, ow, f, b, m, tf, tb, off):
    if tf or tb or off or m:
        return False
    if ow:
        return f == (2 if r <= 1 and not link else 1)
    return f == 1 and b == 1


class Enc:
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
        v = int(v)
        self.var((v << 1) if v >= 0 else ((-v << 1) - 1))


def main():
    src, out = sys.argv[1], sys.argv[2]
    cells = collections.defaultdict(list)
    kept = total = with_turn = 0
    for o in osmium.FileProcessor(src).with_locations().with_filter(osmium.filter.KeyFilter('highway')):
        if not o.is_way() or o.tags.get('highway') not in RANK or o.tags.get('area') == 'yes':
            continue
        t = {k.k: k.v for k in o.tags}
        hw = t['highway']
        total += 1
        L = lanes(t, hw)
        if L is None:
            continue
        ow, rev, f, b, m, tf, tb, off = L
        r = RANK[hw]
        if ordinary(r, hw.endswith('_link'), ow, f, b, m, tf, tb, off):
            continue
        try:
            pts = [(int(round(n.lat * 1e6)), int(round(n.lon * 1e6))) for n in o.nodes]
        except Exception:
            continue
        if len(pts) < 2:
            continue
        if rev:
            pts.reverse()
        lw = 36 if r == 0 else 34 if r == 1 else 31
        e = Enc()
        e.u8((F_ONEWAY if ow else 0) | (F_TURN if tf or tb else 0) | r << 4)
        e.u8(f | b << 4)
        e.u8(m)
        e.u8(lw)
        e.zz(round(off * lw))
        if tf or tb:
            for x in (tf or [0] * f) + (tb or [0] * b):
                e.u8(x)
            with_turn += 1
        kept += 1
        # toutes les cases traversées
        ks = set()
        for (a, c), (d, g) in zip(pts, pts[1:]):
            k = int(max(abs(d - a) / CLAT, abs(g - c) / CLON) * 4) + 1
            for i in range(k + 1):
                ks.add(((a + (d - a) * i // k) // CLAT, (c + (g - c) * i // k) // CLON))
        head = bytes(e.b)
        for (i, j) in ks:
            g = Enc()
            g.b += head
            g.var(len(pts))
            pa, po = i * CLAT, j * CLON
            for la, lo in pts:
                g.zz(la - pa)
                g.zz(lo - po)
                pa, po = la, lo
            cells[(i, j)].append(bytes(g.b))
    keys = sorted(cells)
    blocks = []
    for k in keys:
        e = Enc()
        e.var(len(cells[k]))
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        blocks.append(c.compress(bytes(e.b) + b''.join(cells[k])) + c.flush())
    pos = 8 + 12 * len(keys)
    with open(out, 'wb') as w:
        w.write(b'B208' + struct.pack('<i', len(keys)))
        for (i, j), bl in zip(keys, blocks):
            w.write(struct.pack('<iII', i << 16 | j, pos, len(bl)))
            pos += len(bl)
        for bl in blocks:
            w.write(bl)
    print('routes lues %d, gardées %d (dont %d avec flèches ou bus), %d cases, %.2f Mo' % (total, kept, with_turn, len(keys), pos / 1e6))


main()
