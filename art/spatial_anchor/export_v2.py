"""Export the editable Java Block/Item project and its hand-rendering channels.
Run with Python 3.10+, NumPy and Pillow. The names below are part of the rig, not element indices.
"""
import base64
import json
import math
from collections import Counter
from pathlib import Path
from PIL import Image, ImageDraw
from bake_icon import bake

ART = Path(__file__).resolve().parent
ASSETS = ART.parents[1] / 'src/main/resources/assets/aeroportal'
TEX = ASSETS / 'textures/item'
MODEL = ASSETS / 'models/item/portal_connector.json'
ATLAS = 'aeroportal:item/portal_connector'
PARTS = ['body', 'crown', 'port', 'starboard', 'light_crown', 'light_port', 'light_starboard',
         'amethyst_shadow', 'amethyst_mid', 'amethyst_light', 'amethyst_flash',
         'point_1', 'point_2', 'point_3', 'scope', *['flux_%d' % i for i in range(8)]]


def channel(group, cube, direction, tile):
    name = cube['name']
    if group.startswith('06.'):
        arm = int(group[3])
        if name in ('Pivot', 'Journal', 'Axle'):
            return 0
        return arm + (4 if name in ('Trace', 'Inner diode', 'Lens') else 1)
    if group == '04':
        return 15 + int(name.split()[1])
    if group == '05':
        return {8: 7, 24: 7, 25: 8, 26: 9, 27: 10, 23: 10}[tile]
    if group == '09' and name == 'Panel' and direction == 'up':
        return 14
    if name.startswith('Point ') or name == 'Cell':
        return 11 + (tile - 20) if 20 <= tile <= 22 else 0
    return 0


def scope():
    # 16 phases × 16 banks. V3 keeps the original 13 and adds B1, B2 and A-locked.
    atlas = Image.new('RGB', (512, 256), '#090F24')
    for row, mask in enumerate([0, 1, 3, 1, 1, 3, 2, 2, 5, 7, 7, 7, 0, 1, 3, 7]):
        for phase in range(16):
            frame = Image.new('RGB', (32, 16), '#090F24')
            d = ImageDraw.Draw(frame)
            primary = ['#BD8DFF', '#E2BDFF', '#F4DFFF', '#D1A9FF', '#FFCB67',
                       '#FFDA81', '#FFC673', '#FFEAA4', '#FFF3B9', '#FFF6FF',
                       '#77F7FF', '#FF425E', '#FFB459', '#56E6FF', '#9EFBFF', '#75EDFF'][row]
            secondary = '#32ADC9' if row != 11 else '#B4284F'
            amp = [1, 2, 3.6, 2, 2, 3, 2.7, 2.7, 3.6, 4, 3, 4, 1, 2, 3.6, 2.4][row]
            for x in range(3, 31, 4):
                d.line((x, 1, x, 10), '#152942')
            d.line((1, 6, 30, 6), '#345072')
            if row in (3, 4, 5, 6, 7, 8, 13, 14, 15):
                for x in (1, 30):
                    d.line((x, 2, x, 9), secondary)
                if row in (7, 8):
                    d.line((3, 1, 28, 1), secondary)
            pts = []
            for x in range(2, 30):
                a = math.tau * (x / 16 - phase / 16)
                y = 6 + round(amp * (.74 * math.sin(a) + .26 * math.sin(2 * a + .6)))
                if row == 11:
                    y = 6 + (0, 1, 3, -4, 1, -2, 4, 0, 0, -1, 0)[(x + phase) % 11]
                pts.append((x, y))
            d.line([(x, y + 1) for x, y in pts], secondary, 2)
            d.line(pts, primary, 2)
            for i in range(3):
                x = 3 + i * 10
                d.rectangle((x, 12, x + 5, 14), primary if mask & (1 << i) else '#48365E')
            if row == 10:
                x = phase * 2
                d.rectangle((x, 0, x + 2, 15), '#31CFEB')
                d.line((x, 0, x, 15), '#F3FFFF')
            atlas.paste(frame, (phase * 32, row * 16))
    atlas.save(TEX / 'anchor_scope.png')


def export():
    project = json.loads((ART / 'portal_connector.bbmodel').read_text(encoding='utf8'))
    assert project['meta']['model_format'] == 'java_block' and project['java_block_version'] == '1.9.0'
    assert len(project['textures']) == 1
    raw = base64.b64decode(project['textures'][0]['source'].split(',')[1])
    (ART / 'portal_connector.png').write_bytes(raw)
    (TEX / 'portal_connector.png').write_bytes(raw)
    # A monochrome copy of the energy swatches lets the renderer change hue, even to cyan.
    base = Image.open(ART / 'portal_connector.png').convert('RGB')
    assert base.size == (128, 128)
    energy = Image.new('L', base.size, 0)
    for y in range(128):
        for x in range(128):
            tile = x // 32 + y // 16 * 4
            if tile not in (8, 9, 20, 21, 22, 23, 24, 25, 26, 27):
                continue
            r, g, b = base.getpixel((x, y))
            if tile in (20, 21, 22, 27):
                v = 255 if g > 150 else 137
            elif tile == 23:
                v = min(255, 60 + g)
            else:
                mid = {8: 58, 9: 119, 24: 66, 25: 106, 26: 171}[tile]
                v = max(135, min(255, 225 + (g - mid) * 2))
            energy.putpixel((x, y), v)
    energy.convert('RGB').save(TEX / 'anchor_energy.png')
    scope()

    groups = {g['uuid']: g for g in project.get('groups', [])}
    by_id = {}
    for node in project['outliner']:
        group = groups.get(node['uuid'], node)
        assert not any(group.get('rotation', [0, 0, 0]))
        for child in node['children']:
            assert child not in by_id
            by_id[child] = group['name'].split()[0]

    ids = Counter()
    elements = []
    groups_to_parts = {name: set() for name in PARTS}
    for c in project['elements']:
        assert c['type'] == 'cube' and c.get('export', True) and not c.get('inflate')
        entry = {k: c[k] for k in ('from', 'to')}
        assert all(-16 <= x < y <= 32 for x, y in zip(c['from'], c['to']))
        rotation = c.get('rotation', [0, 0, 0])
        if any(rotation):
            values = [(axis, v) for axis, v in zip('xyz', rotation) if v]
            assert len(values) == 1 and abs(values[0][1]) in (22.5, 45)
            entry['rotation'] = dict(axis=values[0][0], angle=values[0][1], origin=c['origin'])
        faces = {}
        for direction, f in c['faces'].items():
            if f.get('texture') is None:
                continue
            assert f['texture'] == 0 and all(0 <= v <= 128 for v in f['uv'])
            u, v, u1, v1 = f['uv']
            tile = int((u+u1)/64) + 4 * int((v+v1)/32)
            part = channel(by_id[c['uuid']], c, direction, tile)
            groups_to_parts[PARTS[part]].add(by_id[c['uuid']] + ' / ' + c['name'])
            faces[direction] = face = dict(uv=[v / 8 for v in f['uv']], texture='#0')
            if part:
                face['tintindex'] = part
            if f.get('rotation'):
                face['rotation'] = f['rotation']
            ids[part] += 1
        entry['faces'] = faces
        elements.append(entry)
    assert ids[14] == 1 and set(ids) == set(range(len(PARTS)))
    data = dict(textures={'0': ATLAS, 'particle': '#0'}, elements=elements, display=project['display'])
    bake(data, base, TEX / 'anchor_icon.png')
    MODEL.write_text(json.dumps(data, indent=2) + '\n', encoding='utf8')
    manifest = [dict(channel=i, name=name, faces=ids[i], sources=sorted(groups_to_parts[name]))
                for i, name in enumerate(PARTS)]
    (ART / 'parts.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf8')
    print(len(elements), 'cubes;', sum(ids.values()), 'faces')
    print({name: ids[i] for i, name in enumerate(PARTS)})


if __name__ == '__main__':
    export()
