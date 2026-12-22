"""Bake a small, opaque-edged GUI sprite from the same cubes and Java GUI transform.
Offline only. No renderer, world, or GPU readback is needed to re-export the item.
"""
from itertools import product
from math import sin, cos, radians
import numpy as np
from PIL import Image, ImageFilter


def rotation(axis, degrees):
    matrix = np.eye(3)
    i = 'xyz'.index(axis)
    j, k = (i + 1) % 3, (i + 2) % 3
    angle = radians(degrees)
    matrix[j, j] = matrix[k, k] = cos(angle)
    matrix[j, k] = -sin(angle)
    matrix[k, j] = sin(angle)
    return matrix


def bake(model, atlas, output):
    size = 256
    view = model['display']['gui']
    projection = np.eye(3)
    for axis, deg in zip('xyz', view['rotation']):
        projection = projection @ rotation(axis, deg)
    projection = projection @ np.diag(view['scale'])
    depth = np.full((size, size), -np.inf)
    rgb = np.zeros((size, size, 3))
    albedo = np.asarray(atlas, dtype=float)
    directions = {'east': (1, -3, -2), 'west': (-1, 3, -2), 'up': (2, 1, 3),
                  'down': (-2, 1, -3), 'north': (-3, -1, -2), 'south': (3, 1, -2)}
    for elem in model['elements']:
        lo, hi = np.array(elem['from']), np.array(elem['to'])
        rot = elem.get('rotation', {})
        local = rotation(rot.get('axis', 'y'), rot.get('angle', 0))
        pivot = np.array(rot.get('origin', [0, 0, 0]))
        center = (lo + hi) / 2
        axis = projection @ local
        origin = projection @ (local @ (center - pivot) + pivot - 8) + view['translation']
        for direction, face in elem['faces'].items():
            n, u, v = directions[direction]
            normal, du, dv = [axis[:, abs(k)-1] * np.sign(k) for k in (n, u, v)]
            if normal[2] < 1e-6:
                continue
            o = origin + normal * (hi-lo)[abs(n)-1] / 2
            du = du * (hi-lo)[abs(u)-1]
            dv = dv * (hi-lo)[abs(v)-1]
            points = np.array([o + a*du + b*dv for a, b in product((-.5, .5), repeat=2)])
            left, bottom = np.maximum(np.floor((points.min(0)[:2] + 8)*size/16).astype(int), 0)
            right, top = np.minimum(np.ceil((points.max(0)[:2] + 8)*size/16).astype(int), size)
            if left >= right or bottom >= top:
                continue
            y, x = np.mgrid[bottom:top, left:right]
            x, y = x.ravel(), y.ravel()
            uv = np.linalg.solve(np.stack([du[:2], dv[:2]], axis=1),
                                 (np.stack([x, y])+.5)*16/size-8-o[:2, None])
            z = o[2]+du[2]*uv[0]+dv[2]*uv[1]
            visible = np.all(abs(uv) <= .500001, axis=0) & (z > depth[y, x])
            if not visible.any():
                continue
            x, y = x[visible], y[visible]
            depth[y, x] = z[visible]
            a, b = uv[:, visible]+.5
            for _ in range(face.get('rotation', 0)//90):
                a, b = 1-b, a
            x1, y1, x2, y2 = np.array(face['uv'])*8
            tx = np.clip((x1+a*(x2-x1)).astype(int), 0, 127)
            ty = np.clip((y1+b*(y2-y1)).astype(int), 0, 127)
            light = .81 + .38 * np.dot(normal/np.linalg.norm(normal), [-.46, .78, .42])
            part = face.get('tintindex', 0)
            pigment = albedo[ty, tx] * light + [4, 4, 6]
            if 7 <= part <= 10:
                pigment = albedo[ty, tx] * [1.13, .94, 1.24]
            elif part >= 4:
                pigment = albedo[ty, tx] * 1.22
            rgb[y, x] = pigment

    # Dark contour and a narrow contact shadow at depth steps keep the silhouette legible at 16 px.
    occupied = np.isfinite(depth)
    for axis, delta in [(1, 3), (0, -3)]:
        occluded = occupied & (np.roll(depth, delta, axis) > depth + .6)
        rgb[occluded] *= .76
    frame = np.dstack((np.clip(rgb, 0, 255), 255 * occupied)).astype('uint8')
    image = Image.fromarray(frame[::-1]).resize((64, 64), Image.Resampling.BOX)
    alpha = image.getchannel('A').point(lambda p: 255 if p >= 96 else 0)
    outline = Image.new('RGBA', image.size, (32, 21, 51, 255))
    outline.putalpha(alpha.filter(ImageFilter.MaxFilter(3)))
    outline.paste(image, mask=alpha)
    outline.putalpha(alpha.filter(ImageFilter.MaxFilter(3)))
    outline.save(output)
