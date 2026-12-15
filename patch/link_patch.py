#!/usr/bin/env python3
"""Link patch.o into the FW 4.00 image and redirect the stock calls. Every stock byte that is replaced is checked first.

usage: link_patch.py STOCK.bin patch.o OUT.bin TABLE.json
"""
import hashlib, json, re, struct, sys

BASE = 0x08004000
IMAGE_LEN = 931392
IMAGE_SHA256 = "8f840cfcfc1bb9acab65429ced211481eeb80079725ec46cf225afce071afeeb"
CODE_AT, CODE_END = 0x080963D8, 0x0809696E          # unused uC/OS-II message queue functions

REDIRECT = {                                        # new function: (stock function, call sites)
    "digi_send_allowed": (0x0808521A, [0x0804D15C, 0x0805455C, 0x08054C92, 0x08054D20, 0x08054EBA, 0x08057010, 0x08057098,
                                       0x08058030, 0x080580BC, 0x08058840, 0x080588C8, 0x080589C4, 0x08058B7E, 0x08058C06,
                                       0x08058D06, 0x08058D8E, 0x08059614, 0x0805969C, 0x0805E580]),   # menus; last one: hot key
    "hotkey_ready": (0x080828B4, [0x0805E5E8]),
    "tx_start": (0x0808944A, [0x0808C8D2, 0x0808A982]),   # command dequeue, delayed SMS ack
    "retry_due": (0x08084D30, [0x08029D30]),
    "msg_is_digi": (0x080828B4, [0x080675A6, 0x080681F8]),
    "burst_is_digi": (0x080828B4, [0x08084788]),
    "rx_route": (0x0808F02A, [0x080908A6]),
    "ptt_first": (0x08062958, [0x0802AAFA]),
    "ptt_voice": (0x080828B4, [0x0802A366, 0x0802A564]),
    "ana_carrier": (0x080828B4, [0x080848E0]),
    "rx_live": (0x0808B0D4, None),                  # both calls inside FUN_0808b290
}
RX_HANDLER = (0x0808B290, 0x0808B980)


def bl(at, to, link=True):
    """Thumb-2 BL (link) or B.W encoding."""
    off = to - (at + 4)
    assert -(1 << 24) <= off < (1 << 24) and off % 2 == 0, hex(at)
    s = (off >> 24) & 1
    i1, i2 = (off >> 23) & 1, (off >> 22) & 1
    j1, j2 = (~(i1 ^ s)) & 1, (~(i2 ^ s)) & 1
    return struct.pack("<HH", 0xF000 | s << 10 | (off >> 12) & 0x3FF,
                       (0xD000 if link else 0x9000) | j1 << 13 | j2 << 11 | (off >> 1) & 0x7FF)


def bl_target(at, b):
    h1, h2 = struct.unpack("<HH", b)
    if h1 & 0xF800 != 0xF000 or h2 & 0xD000 != 0xD000:
        return None
    s = h1 >> 10 & 1
    i1, i2 = (~((h2 >> 13 & 1) ^ s)) & 1, (~((h2 >> 11 & 1) ^ s)) & 1
    off = s << 24 | i1 << 23 | i2 << 22 | (h1 & 0x3FF) << 12 | (h2 & 0x7FF) << 1
    return at + 4 + (off - (1 << 25) if s else off)


def read_elf(path):
    d = open(path, "rb").read()
    assert d[:4] == b"\x7fELF" and d[4] == 1
    shoff, = struct.unpack_from("<I", d, 0x20)
    shentsize, shnum, shstr = struct.unpack_from("<HHH", d, 0x2E)
    sh = [struct.unpack_from("<10I", d, shoff + i * shentsize) for i in range(shnum)]
    def cstr(tab, o):
        s = sh[tab][4] + o
        return d[s:d.index(b"\0", s)].decode()
    sec = {cstr(shstr, s[0]): (i, s) for i, s in enumerate(sh)}
    body = lambda n: d[sec[n][1][4]:sec[n][1][4] + sec[n][1][5]]
    strtab = sec[".symtab"][1][6]
    syms = []
    for o in range(0, len(body(".symtab")), 16):
        n, v, _, info, _, shndx = struct.unpack_from("<IIIBBH", body(".symtab"), o)
        syms.append((cstr(strtab, n), v, info, shndx))
    rel = [struct.unpack_from("<II", body(".rel.text"), o) for o in range(0, len(body(".rel.text")), 8)]
    return bytearray(body(".text")), syms, rel, sec[".text"][0]


def main(stock, obj, out, table):
    img = bytearray(open(stock, "rb").read())
    if len(img) != IMAGE_LEN or hashlib.sha256(img).hexdigest() != IMAGE_SHA256:
        sys.exit("not the stock FW 4.00 image: refusing to patch")
    text, syms, rel, textsec = read_elf(obj)
    for off, info in rel:
        name, kind = syms[info >> 8][0], info & 0xFF
        m = re.fullmatch(r"FUN_([0-9a-f]{8})", name)
        assert m and kind in (10, 30), (name, kind)
        text[off:off + 4] = bl(CODE_AT + off, int(m[1], 16), kind == 10)
    assert CODE_AT + len(text) <= CODE_END, "code does not fit"
    here = {n: CODE_AT + (v & ~1) for n, v, _, sx in syms if sx == textsec and n in REDIRECT}

    rows = []
    def put(at, new, what):
        o = at - BASE
        old = bytes(img[o:o + len(new)])
        row = {"at": f"0x{at:08X}", "what": what, "new": bytes(new).hex()}
        row |= {"old": old.hex()} if len(old) == 4 else {"length": len(old), "old_sha256": hashlib.sha256(old).hexdigest()}
        rows.append(row)
        img[o:o + len(new)] = new

    put(CODE_AT, text, "patch code")
    for fn, (stock_fn, sites) in REDIRECT.items():
        if sites is None:
            lo, hi = RX_HANDLER
            sites = [a for a in range(lo, hi, 2) if bl_target(a, img[a - BASE:a - BASE + 4]) == stock_fn]
            assert len(sites) == 2, [hex(s) for s in sites]
        for at in sites:
            got = bl_target(at, img[at - BASE:at - BASE + 4])
            assert got == stock_fn, f"{at:#x} calls {got and hex(got)}, expected {stock_fn:#x}"
            put(at, bl(at, here[fn]), f"{fn} (was FUN_{stock_fn:08x})")
    assert len(img) == IMAGE_LEN
    open(out, "wb").write(img)
    json.dump({"stock_sha256": IMAGE_SHA256, "patched_sha256": hashlib.sha256(img).hexdigest(), "length": IMAGE_LEN, "base": f"0x{BASE:08X}",
               "functions": {n: f"0x{a:08X}" for n, a in sorted(here.items(), key=lambda x: x[1])}, "changes": rows}, open(table, "w"), indent=1)
    print(f"{len(rows)} changes, code {len(text)} bytes, sha256 {hashlib.sha256(img).hexdigest()}")


if __name__ == "__main__":
    main(*sys.argv[1:])
