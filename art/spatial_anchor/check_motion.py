"""Motion envelope audit for the Spatial Anchor. Python + NumPy + Shapely 2.
Coordinates and bounds in Blockbench units. Checks the full continuous movement, not only keyframes.
"""
import json
from pathlib import Path
from itertools import combinations
import numpy as np
from shapely.geometry import MultiPoint, Point, Polygon

ROOT = Path(__file__).resolve().parent
DATA = json.loads((ROOT/'portal_connector.bbmodel').read_text(encoding='utf8'))
C = DATA['elements']
GROUP = {key: g for g in DATA['outliner'] for key in g['children']}
EDGES = [(a, a | b) for a in range(8) for b in (1, 2, 4) if not a & b]
SIGNS = np.array([[1 if k & b else -1 for b in (1, 2, 4)] for k in range(8)])
CENTER = np.array([8, 11, 1.78])
HOVER = .19
MIN_ANGLE, MAX_ANGLE, STEP = -2, 4.5, .125
EPS = 1e-7


def rotate(points, center, axis, degrees):
    u, v = (axis+1) % 3, (axis+2) % 3
    mat = np.eye(3)
    theta = np.deg2rad(degrees)
    mat[u, u] = mat[v, v] = np.cos(theta)
    mat[v, u], mat[u, v] = np.sin(theta), -np.sin(theta)
    return (points-center) @ mat.T + center


def corners(c):
    lo, hi = np.array(c['from']), np.array(c['to'])
    p = (lo+hi)/2 + SIGNS * (hi-lo)/2
    for axis, angle in enumerate(c['rotation']):
        if angle:
            p = rotate(p, np.array(c['origin']), axis, angle)
    return p


def separation(a, b):
    # Largest separating-axis gap between two oriented boxes, negative for penetration.
    ad = a[[1, 2, 4]]-a[0]
    bd = b[[1, 2, 4]]-b[0]
    axes = np.vstack((ad, bd, np.cross(ad[:, None], bd).reshape(-1, 3)))
    norm = np.linalg.norm(axes, axis=1)
    axes = (axes[norm > EPS]/norm[norm > EPS, None]).T
    p, q = a @ axes, b @ axes
    return max((p.min(0)-q.max(0)).max(), (q.min(0)-p.max(0)).max())


def cylinder_gap(box, low, high, radius, margin):
    # Clip to the tier's entire swept height, then find closest point in the XZ projection.
    low, high = low-margin, high+margin
    if box[:, 1].max() < low or box[:, 1].min() > high:
        return np.inf
    pts = [p for p in box if low <= p[1] <= high]
    for i, j in EDGES:
        a, b = box[i], box[j]
        for y in (low, high):
            if (y-a[1])*(y-b[1]) < 0:
                pts.append(a+(b-a)*(y-a[1])/(b[1]-a[1]))
    hull = MultiPoint(np.array(pts)[:, [0, 2]]).convex_hull
    return hull.distance(Point(CENTER[0], CENTER[2]))-radius-margin


def group(i):
    return GROUP[C[i]['uuid']]['name'].split()[0]


def label(i):
    return f"{group(i)}:{C[i]['name']}[{i}]"


def moving(i):
    if group(i).startswith('06.') and C[i]['name'] not in ('Axle', 'Pivot', 'Journal'):
        return int(group(i)[-1])
    return -1


def check_planes(a, b, i, j):
    for ia, da in enumerate(('west', 'east', 'down', 'up', 'north', 'south')):
        if C[i]['faces'][da]['texture'] is None:
            continue
        axis = ia//2
        r = (ia & 1) << axis
        s, t = 1 << ((axis+1) % 3), 1 << ((axis+2) % 3)
        f = a[[r, r+s, r+s+t, r+t]]
        n = (a[1 << axis]-a[0])*(1 if r else -1)
        n /= np.linalg.norm(n)
        for ib, db in enumerate(('west', 'east', 'down', 'up', 'north', 'south')):
            if C[j]['faces'][db]['texture'] is None:
                continue
            k = ib//2
            u = (ib & 1) << k
            v, w = 1 << ((k+1) % 3), 1 << ((k+2) % 3)
            h = b[[u, u+v, u+v+w, u+w]]
            if (b[1 << k]-b[0]) @ n * (1 if u else -1) <= 0:
                continue
            if np.max(np.abs((h-f[0]) @ n)) > EPS:
                continue
            dim = np.abs(n).argmax()
            area = Polygon(np.delete(f, dim, axis=1)).intersection(Polygon(np.delete(h, dim, axis=1))).area
            assert area < EPS, (label(i), label(j), da, db, area)

def main():
    base = np.array([corners(c) for c in C])
    core = [i for i in range(len(C)) if group(i) == '05']
    fixed = [i for i in range(len(C)) if i not in core and moving(i) == -1]
    arms = [[i for i in range(len(C)) if moving(i) == n] for n in range(3)]
    np.testing.assert_allclose((base[core].min((0, 1))+base[core].max((0, 1)))/2, CENTER)
    cylinders = [(v[:, 1].min()-HOVER, v[:, 1].max()+HOVER,
                  np.linalg.norm((v-CENTER)[:, [0, 2]], axis=1).max()) for v in base[core]]
    adj = [{i} for i in range(len(C))]
    for i, j in combinations(range(len(C)), 2):
        u, v = base[i], base[j]
        if (u.min(0) > v.max(0)+EPS).any() or (v.min(0) > u.max(0)+EPS).any():
            continue
        if separation(u, v) <= EPS:
            check_planes(u, v, i, j)
            links = adj[i] | adj[j]
            for k in links:
                adj[k] = links
    assert len(adj[0]) + len(core) == len(C) and adj[core[0]] == set(core)
    def radial(i, box, padding):
        return min(cylinder_gap(box, *tier, padding) for tier in cylinders), label(i)
    closest = min(radial(i, base[i], 0) for i in fixed)
    # Each rigid claw checks against the stationary housing. For claw vs claw, even
    # independent movement cannot meet if their complete swept AABBs are disjoint.
    sweep = []
    engagement = np.inf
    for arm, indices in enumerate(arms):
        pivot = np.array(GROUP[C[indices[0]]['uuid']]['origin'])
        socket = next(i for i in indices if C[i]['name'] == 'Socket')
        hub = next(i for i in fixed if group(i) == group(socket) and C[i]['name'] == 'Pivot')
        axis = 0 if arm == 0 else 1
        r = np.linalg.norm(base[indices]-pivot, axis=2).max()
        padding = r*np.deg2rad(STEP/2)+EPS
        total = []
        for angle in np.arange(MIN_ANGLE, MAX_ANGLE + STEP/2, STEP):
            boxes = rotate(base[indices], pivot, axis, angle if arm != 2 else -angle)
            total.append(boxes)
            for i, box in zip(indices, boxes):
                closest = min(closest, radial(i, box, padding))
                candidates = np.all((base[fixed].max(1) >= box.min(0)-padding) &
                                    (base[fixed].min(1) <= box.max(0)+padding), axis=1)
                for j in np.array(fixed)[candidates]:
                    gap = separation(box, base[j])
                    if (i, j) == (socket, hub):
                        engagement = min(engagement, -gap-padding)
                        check_planes(box, base[j], i, j)
                    else:
                        assert gap > padding, (label(i), label(j), angle, gap)
        sweep.append((np.min(total, axis=(0, 1, 2))-padding, np.max(total, axis=(0, 1, 2))+padding))
    for (alo, ahi), (blo, bhi) in combinations(sweep, 2):
        assert np.any(alo > bhi) or np.any(blo > ahi)
    assert closest[0] > 0 and engagement > 0
    print('Static assemblies:', len(adj[0]), '+', len(core), 'crystal cubes')
    print('Full spin + bob: positive radial clearance after margins', round(float(closest[0]), 6), closest[1])
    print('Claw interval:', MIN_ANGLE, MAX_ANGLE, 'min socket engagement:', round(engagement, 6))
    print('Swept claw bounds disjoint; no additional housing contact. PASS')
    for hand in ('left', 'right'):
        # In the arm's own coordinates, before walk/bob, skin cubes run from y=-2 to y=10.
        # ItemInHandLayer turns the model -90 X, 180 Y then offsets by (±1, 2, -10).
        display = DATA['display']['thirdperson_' + hand + 'hand']
        angle, yaw, roll = display['rotation']
        tx, ty, tz = display['translation']
        assert yaw == roll == tx == 0
        side = -1 if hand == 'right' else 1
        placed = rotate((base-8)*display['scale'], np.zeros(3), 0, angle-90)
        placed = placed*[-1, -1, 1]+[side, 10-tz, -2-ty]
        sleeve = [side, 4, 0] + SIGNS*[2.25, 6.25, 2.25]
        shell = min(separation(sleeve, placed[i]) for i in range(len(C)) if group(i) != '10')
        hand_box = [side, 8, 0] + SIGNS*[1.5, 2, 2]
        grip = min(separation(hand_box, placed[i]) for i in fixed if C[i]['name'] == 'Rubber')
        assert shell > 0 and grip < 0
        print(hand, 'sleeve clearance', round(shell, 5), 'grip insertion', round(-grip, 5))


if __name__ == '__main__':
    main()
