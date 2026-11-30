import gzip, struct, os

def s(x):
    b = x.encode('utf-8')
    return struct.pack('>H', len(b)) + b

def tag(t, name, payload):
    return bytes([t]) + s(name) + payload

def comp(name, entries):
    return tag(10, name, b''.join(entries) + b'\x00')

def comp_payload(entries):
    # ListTag 的元素只有 payload，没有 type 字节和名字
    return b''.join(entries) + b'\x00'

def int_tag(name, v):
    return tag(3, name, struct.pack('>i', v))

def string_tag(name, v):
    return tag(8, name, s(v))

def list_tag(name, elem_type, payloads):
    return tag(9, name, bytes([elem_type]) + struct.pack('>i', len(payloads)) + b''.join(payloads))

def int_list(name, vals):
    return list_tag(name, 3, [struct.pack('>i', v) for v in vals])

size = int_list('size', [5, 5, 5])
palette = list_tag('palette', 10, [comp_payload([string_tag('Name', 'minecraft:stone')])])

blocks = []
for x in range(5):
    for z in range(5):
        blocks.append(comp_payload([int_list('pos', [x, 0, z]), int_tag('state', 0)]))
blocks_tag = list_tag('blocks', 10, blocks)

root = comp('', [
    size,
    palette,
    blocks_tag,
    list_tag('entities', 10, []),
    int_tag('DataVersion', 3955),
])

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..',
                   'src', 'main', 'resources', 'data', 'aeroportal', 'structure',
                   'portalteleportgametest.portal_platform.nbt')
out = os.path.normpath(out)
with gzip.open(out, 'wb') as f:
    f.write(root)
print('written', out, os.path.getsize(out), 'bytes')
