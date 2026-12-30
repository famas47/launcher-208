#!/usr/bin/env python3
"""Regarde ce que contiennent les fichiers de bâtiments (colonnes, sources, hauteurs) et garde l'extrait de Mons."""
import glob, sys
import numpy as np
import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.parquet as pq
import shapely
from pyproj import Transformer

tr = Transformer.from_crs(4326, 3035, always_xy=True)
zones = {'mons': (3.86, 50.42, 4.03, 50.50), 'bruxelles': (4.33, 50.83, 4.38, 50.86), 'gand': (3.70, 51.03, 3.75, 51.07)}
boxes = {}
for k, (a, b, c, d) in zones.items():
    xs, ys = tr.transform([a, c, a, c], [b, b, d, d])
    boxes[k] = (min(xs), min(ys), max(xs), max(ys))
keep = {k: [] for k in zones}
for f in sorted(glob.glob(sys.argv[1] + '/*.parquet')):
    pf = pq.ParquetFile(f)
    print('==', f, pf.metadata.num_rows, 'bâtiments')
    if f.endswith('BE10.parquet'):
        print(pf.schema_arrow)
    cols = [c for c in ('height', 'height_source', 'geometry_source') if c in pf.schema_arrow.names]
    t = pq.read_table(f, columns=cols)
    for c in cols:
        if c == 'height':
            h = t[c].to_numpy(zero_copy_only=False).astype(float)
            print('  hauteur : absente %.1f %%, centiles 1/10/50/90/99 : %s, max %.0f' % (np.isnan(h).mean() * 100,
                  np.round(np.nanpercentile(h, [1, 10, 50, 90, 99]), 1), np.nanmax(h)))
        else:
            v = pc.value_counts(pc.cast(t[c], pa.string())).to_pylist()
            print('  ', c, sorted(((x['values'], x['counts']) for x in v), key=lambda z: -z[1])[:8])
    del t
    for rg in range(pf.num_row_groups):
        tb = pf.read_row_group(rg)
        g = shapely.from_wkb(tb['geometry'].to_numpy(zero_copy_only=False))
        b = shapely.bounds(g)
        for k, (x0, y0, x1, y1) in boxes.items():
            m = (b[:, 2] > x0) & (b[:, 0] < x1) & (b[:, 3] > y0) & (b[:, 1] < y1)
            if m.any():
                keep[k].append(tb.filter(pa.array(m)))
for k, l in keep.items():
    if l:
        t = pa.concat_tables(l)
        pq.write_table(t, 'extrait-%s.parquet' % k)
        print('extrait', k, t.num_rows)
