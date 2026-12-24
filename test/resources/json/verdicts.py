"""Python's verdict on JSON texts, for tools.agents.simulation.json-test.

Reads one text per line and writes "text TAB verdict" for each. The verdict is
"bad", or "ok" and the value in a form that Clojure can write too. Python is
stricter here than by default: no NaN or infinities, and no number that
overflows. ~XXXX stands for the UTF-16 unit XXXX, in texts and in verdicts.
"""
import json
import re
import struct
import sys

sys.set_int_max_str_digits(0)


def show(s):
    data = s.encode('utf-16-be', 'surrogatepass')
    units = [int.from_bytes(data[i:i + 2], 'big') for i in range(0, len(data), 2)]
    return ''.join(chr(u) if 0x21 <= u <= 0x7d and u != 0x22 else '~%04x' % u for u in units)


def unshow(s):
    units = [int(h, 16) if h else ord(c) for h, c in re.findall(r'~([0-9a-f]{4})|(.)', s)]
    return b''.join(u.to_bytes(2, 'big') for u in units).decode('utf-16-be', 'surrogatepass')


def refuse(_):
    raise ValueError


def number(text):
    x = float(text)
    return refuse(x) if x in (float('inf'), float('-inf')) else x


def canon(v):
    if v is None:
        return 'null'
    if isinstance(v, bool):
        return str(v).lower()
    if isinstance(v, str):
        return '"' + show(v) + '"'
    if isinstance(v, int):
        return str(v)
    if isinstance(v, float):
        return '#' + struct.pack('>d', v).hex()
    if isinstance(v, list):
        return '[' + ','.join(map(canon, v)) + ']'
    return '{' + ','.join(sorted(canon(k) + ':' + canon(x) for k, x in v.items())) + '}'


for line in sys.stdin:
    text = line.rstrip('\n')
    try:
        verdict = 'ok ' + canon(json.loads(unshow(text), parse_constant=refuse, parse_float=number))
    except ValueError:
        verdict = 'bad'
    print(text, verdict, sep='\t', flush=True)
