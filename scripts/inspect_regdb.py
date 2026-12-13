#!/usr/bin/env python3
"""
inspect_regdb.py — Pure-stdlib parser for Qualcomm QCA6390 regdb.bin & BDF 5 GHz CTL check.

Usage:
  python3 scripts/inspect_regdb.py /path/to/regdb.bin [--countries 00,02,JP,CN,US,NZ,HK,GB]
  python3 scripts/inspect_regdb.py /path/to/regdb.bin --diff-ko /path/to/qca_cld3_qca6390.ko
  python3 scripts/inspect_regdb.py /path/to/regdb.bin --bdf /path/to/bdwlan.e17
"""

import argparse
import struct
import sys

FLAG_BITS = [
    (0x0002, "NO_IR/PASSIVE"),
    (0x0008, "DFS"),
    (0x0040, "NO_OFDM"),
    (0x0200, "NO_OUTDOOR"),
]


def fmt_flags(fl: int) -> str:
    names = [name for bit, name in FLAG_BITS if fl & bit]
    return "|".join(names) if names else "NONE"


def parse_regdb(data: bytes):
    if len(data) < 0x3E00:
        raise ValueError(f"Unexpected regdb.bin size: {len(data)} bytes")

    hdr = struct.unpack_from("<H", data, 0)[0]
    words = struct.unpack(f"<{len(data) // 2}H", data)
    xor_all = 0
    for w in words:
        xor_all ^= w

    countries = {}
    off = 2
    while off + 14 <= 0x241A:
        cc, pair = struct.unpack_from("<HH", data, off)
        a1 = data[off + 4 : off + 7]
        if a1[0] == 0:
            break
        bw2, bw5, fl = struct.unpack_from("<BBH", data, off + 10)
        countries[a1[:2].decode("ascii")] = (off, cc, pair, bw2, bw5, fl)
        off += 14

    pairs = {}
    off = 0x241A
    while off + 4 <= 0x2B22:
        eid, d5, d2 = struct.unpack_from("<HBB", data, off)
        if eid == 0 and d5 == 0 and d2 == 0 and off > 0x241A:
            break
        pairs[eid] = (d5, d2)
        off += 4

    rules2 = []
    for i in range(20):
        sf, ef, bw, pwr, fl = struct.unpack_from("<HHHHH", data, 0x2B22 + i * 10)
        if sf == 0 and ef == 0:
            break
        rules2.append((sf, ef, bw, pwr, fl))

    rules5 = []
    for i in range(100):
        sf, ef, bw, pwr, fl = struct.unpack_from("<HHHHH", data, 0x2CE4 + i * 10)
        if sf == 0 and ef == 0:
            break
        rules5.append((sf, ef, bw, pwr, fl))

    dmns2 = []
    for i in range(16):
        rec = data[0x3770 + i * 16 : 0x3770 + (i + 1) * 16]
        dmns2.append((rec[0], rec[1], rec[2], rec[3], rec[4], list(rec[6 : 6 + rec[4]])))

    dmns5 = []
    for i in range(60):
        rec = data[0x3A40 + i * 16 : 0x3A40 + (i + 1) * 16]
        dmns5.append((rec[0], rec[1], rec[2], rec[3], rec[4], list(rec[6 : 6 + rec[4]])))

    return {
        "len": len(data),
        "hdr": hdr,
        "xor_all": xor_all,
        "countries": countries,
        "pairs": pairs,
        "rules2": rules2,
        "rules5": rules5,
        "dmns2": dmns2,
        "dmns5": dmns5,
    }


def parse_ko_regdb(ko: bytes):
    """Extract compiled-in Qualcomm regdb tables from ELF64 qca_cld3_qca6390.ko."""
    e_shoff = struct.unpack_from("<Q", ko, 40)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", ko, 58)
    shstr_off = struct.unpack_from("<Q", ko, e_shoff + e_shstrndx * e_shentsize + 24)[0]

    secs = {}
    symtab = strtab = None
    for i in range(e_shnum):
        o = e_shoff + i * e_shentsize
        sh_name, sh_type, _, _, sh_offset, sh_size, sh_link = struct.unpack_from("<IIQQQQI", ko, o)
        end = ko.find(b"\x00", shstr_off + sh_name)
        name = ko[shstr_off + sh_name : end].decode("ascii", "replace")
        secs[name] = (sh_offset, sh_size, sh_link)
        if sh_type == 2:  # SHT_SYMTAB
            symtab = (sh_offset, sh_size, sh_link)

    if not symtab or ".rodata" not in secs:
        raise ValueError("Missing .symtab or .rodata in kernel module")

    strtab_off = struct.unpack_from("<Q", ko, e_shoff + symtab[2] * e_shentsize + 24)[0]
    ro_off = secs[".rodata"][0]

    syms = {}
    for o in range(symtab[0], symtab[0] + symtab[1], 24):
        st_name, st_info, _, _, st_value, st_size = struct.unpack_from("<IBBHQQ", ko, o)
        bind = st_info >> 4
        if bind != 1:  # STB_GLOBAL (distinguish global g_all_countries from static copy)
            continue
        end = ko.find(b"\x00", strtab_off + st_name)
        name = ko[strtab_off + st_name : end].decode("ascii", "replace")
        if name in ("g_all_countries", "g_reg_dmn_pairs", "reg_rules_5g", "regdomains_5g"):
            syms[name] = (ro_off + st_value, st_size)

    for req in ("g_all_countries", "g_reg_dmn_pairs", "reg_rules_5g", "regdomains_5g"):
        if req not in syms:
            raise ValueError(f"Global symbol {req} not found in module")

    c_off, c_sz = syms["g_all_countries"]
    p_off, p_sz = syms["g_reg_dmn_pairs"]
    r_off, r_sz = syms["reg_rules_5g"]
    d_off, d_sz = syms["regdomains_5g"]

    countries = {}
    for i in range(c_sz // 14):
        o = c_off + i * 14
        cc, pair = struct.unpack_from("<HH", ko, o)
        alpha = ko[o + 4 : o + 6].decode("ascii")
        countries[alpha] = (cc, pair)

    pairs = {}
    for i in range(p_sz // 4):
        eid, d5, d2 = struct.unpack_from("<HBB", ko, p_off + i * 4)
        pairs[eid] = (d5, d2)

    rules5 = [struct.unpack_from("<HHHHH", ko, r_off + i * 10) for i in range(r_sz // 10)]

    dmns5 = []
    for i in range(d_sz // 24):
        o = d_off + i * 24
        ctl, dfs, min_bw, ant, nr = struct.unpack_from("<IIHBB", ko, o)
        dmns5.append((ctl, dfs, min_bw, ant, nr, list(ko[o + 12 : o + 12 + nr])))

    return countries, pairs, rules5, dmns5


def inspect_bdf(path: str):
    b = open(path, "rb").read()
    if b[:4] != b"\x7fELF":
        raise ValueError("BDF file is not an ELF wrapper")
    p_off, _, _, p_filesz = struct.unpack_from("<IIII", b, 0x34 + 4)
    p = b[p_off : p_off + p_filesz]
    edges_raw = list(p[0x4E10:0x4E1B])
    edges_mhz = [4800 + x * 5 for x in edges_raw]
    edges_ch = [(f - 5000) // 5 for f in edges_mhz]
    pwr_row = list(p[0x4E58 : 0x4E58 + 11])
    print(f"\n=== BDF Check: {path} ===")
    print(f"  Size: {len(b)} B (PT_LOAD offset=0x{p_off:x}, size=0x{p_filesz:x})")
    print(f"  5 GHz CTL edges (MHz): {edges_mhz}")
    print(f"  5 GHz CTL channels   : {edges_ch}")
    print(f"  5 GHz CTL power (dBm): {[round(x / 2, 1) for x in pwr_row]}")


def main():
    ap = argparse.ArgumentParser(description="Decode QCA6390 regdb.bin and optionally diff against driver ko / check BDF.")
    ap.add_argument("regdb", help="Path to qca6390/regdb.bin")
    ap.add_argument("--countries", default="00,01,02,JP,CN,US,NZ,HK,SG,TW,KR,GB", help="Comma-separated country codes to print")
    ap.add_argument("--diff-ko", help="Path to qca_cld3_qca6390.ko to compare 5 GHz bands")
    ap.add_argument("--bdf", help="Path to bdwlan.e17 / bdwlan.elf to inspect 5 GHz CTL edges")
    args = ap.parse_args()

    reg = parse_regdb(open(args.regdb, "rb").read())
    print(
        f"regdb.bin: {reg['len']} bytes | word[0]=0x{reg['hdr']:04x} | "
        f"XOR(all u16)=0x{reg['xor_all']:04x} ({'OK' if reg['xor_all'] == 0xFFFF else 'MISMATCH'})"
    )
    print(
        f"Tables: {len(reg['countries'])} countries, {len(reg['pairs'])} pairs, "
        f"{len(reg['rules2'])} 2G rules, {len(reg['rules5'])} 5G rules\n"
    )

    for code in [c.strip().upper() for c in args.countries.split(",") if c.strip()]:
        if code not in reg["countries"]:
            print(f"[{code}] not present")
            continue
        off, cc, pair, bw2, bw5, _ = reg["countries"][code]
        d5, d2 = reg["pairs"][pair]
        ctl2, _, _, _, _, r2_idx = reg["dmns2"][d2]
        ctl5, dfs5, _, _, _, r5_idx = reg["dmns5"][d5]
        print(f"[{code}] off=0x{off:04x} cc={cc} pair=0x{pair:04x} dmn2={d2} dmn5={d5} ctl5=0x{ctl5:02x} dfs={dfs5}")
        for i in r2_idx:
            sf, ef, bw, pwr, rfl = reg["rules2"][i]
            print(f"  2.4G: {sf}-{ef} MHz @{bw:3d}MHz pwr={pwr:2d} dBm flags=0x{rfl:04x} ({fmt_flags(rfl)})")
        for i in r5_idx:
            sf, ef, bw, pwr, rfl = reg["rules5"][i]
            print(f"  5G  : {sf}-{ef} MHz @{bw:3d}MHz pwr={pwr:2d} dBm flags=0x{rfl:04x} ({fmt_flags(rfl)})")

    if args.diff_ko:
        ko_c, ko_p, ko_r5, ko_d5 = parse_ko_regdb(open(args.diff_ko, "rb").read())
        print("\n=== 5 GHz Band Diffs (stock qca_cld3_qca6390.ko vs regdb.bin) ===")
        diffs = 0
        for code in sorted(set(reg["countries"]) & set(ko_c)):
            fp = reg["countries"][code][2]
            kp = ko_c[code][1]
            f_rng = [(reg["rules5"][i][0], reg["rules5"][i][1]) for i in reg["dmns5"][reg["pairs"][fp][0]][5]]
            k_rng = [(ko_r5[i][0], ko_r5[i][1]) for i in ko_d5[ko_p[kp][0]][5]]
            if f_rng != k_rng:
                diffs += 1
                print(f"  {code}: stock={k_rng}  ->  fw={f_rng}")
        print(f"Total countries with different 5 GHz ranges: {diffs}")

    if args.bdf:
        inspect_bdf(args.bdf)


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"Error: {exc}", file=sys.stderr)
        sys.exit(1)
