import argparse, gzip, struct, os

def tag(t, name, payload):
    nb = name.encode()
    return bytes([t]) + struct.pack('>H', len(nb)) + nb + payload

def byte(v): return tag(1, '', struct.pack('>b', v))
def short(v): return tag(2, '', struct.pack('>h', v))
def int_(v): return tag(3, '', struct.pack('>i', v))
def str_(v): return tag(8, '', struct.pack('>H', len(v.encode())) + v.encode())
def int_array(vals): return tag(11, '', struct.pack('>i', len(vals)) + b''.join(struct.pack('>i', x) for x in vals))

def named(t, name, payload):
    return bytes([t]) + struct.pack('>H', len(name.encode())) + name.encode() + payload

def compound(name, children):
    body = b''.join(children) + b'\x00'
    return named(10, name, body)

def list_compound(name, items):
    body = bytes([10]) + struct.pack('>i', len(items)) + b''.join(items)
    return named(9, name, body)

def named_str(name, value):
    return named(8, name, struct.pack('>H', len(value.encode())) + value.encode())

def named_int(name, value):
    return named(3, name, struct.pack('>i', value))

def named_short(name, value):
    return named(2, name, struct.pack('>h', value))

def named_byte_array(name, data):
    return named(7, name, struct.pack('>i', len(data)) + data)

# --- 5x5x4 小木屋 ---
W = H = 5
Height = 4
palette_names = [
    'minecraft:air',
    'minecraft:oak_planks',
    'minecraft:oak_log',
    'minecraft:crafting_table',
    'minecraft:chest[facing=south]',
    'minecraft:torch',
]
palette = {n: i for i, n in enumerate(palette_names)}

idx = {n: i for i, n in enumerate(palette_names)}
blocks = {}
for x in range(W):
    for z in range(H):
        blocks[(x, 0, z)] = 'minecraft:oak_planks'
for y in (1, 2):
    for x in range(W):
        for z in range(H):
            border = x in (0, W - 1) or z in (0, H - 1)
            blocks[(x, y, z)] = 'minecraft:oak_log' if border else 'minecraft:air'
        # 门洞
    blocks[(2, y, 0)] = 'minecraft:air'
blocks[(1, 1, 2)] = 'minecraft:crafting_table'
blocks[(3, 1, 2)] = 'minecraft:chest[facing=south]'
blocks[(2, 1, 3)] = 'minecraft:torch'
for x in range(W):
    for z in range(H):
        blocks[(x, 3, z)] = 'minecraft:oak_planks'

data = bytearray()
for y in range(Height):
    for z in range(H):
        for x in range(W):
            name = blocks.get((x, y, z), 'minecraft:air')
            v = idx[name]
            data.append(v & 0x7F)  # 都 <128，单字节 varint

schem = compound('Schematic', [
    named_int('Version', 2),
    named_int('DataVersion', 3463),
    named_short('Width', W),
    named_short('Height', Height),
    named_short('Length', H),
    int_array([0, 0, 0]),
    named_int('PaletteMax', len(palette_names)),
    compound('Palette', [named_int(k, v) for k, v in palette.items()]),
    named_byte_array('BlockData', bytes(data)),
    list_compound('BlockEntities', []),
    list_compound('Entities', []),
])

parser = argparse.ArgumentParser(description='Generate a 5x5x4 test hut .schem')
parser.add_argument('--out-dir', default=os.getcwd(), help='output directory (default: current directory)')
args = parser.parse_args()

out_dir = args.out_dir
os.makedirs(out_dir, exist_ok=True)
out = os.path.join(out_dir, 'test_hut.schem')
with gzip.open(out, 'wb') as f:
    f.write(compound('', [schem]))
print(out, os.path.getsize(out))
