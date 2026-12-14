#!/usr/bin/env python3
"""
btsnoop_hci.log diagnostic parser for Android LE Audio / CTKD troubleshooting.
Zero external dependencies (Python 3 stdlib only).

Usage:
  python parse_btsnoop.py <bugreport.zip | btsnoop_hci.log> [mac_filter]
"""
import os
import struct
import sys
import zipfile

LEA_UUIDS = {
    "184E", "184F", "1846", "1844", "1850",
    "1851", "1852", "1853", "1854", "1855", "1858", "FE2C"
}


def fmt_mac(b: bytes) -> str:
    return ":".join(f"{x:02X}" for x in reversed(b))


def decode_ad(ad: bytes) -> dict:
    i = 0
    res = {"name": "", "uuids16": [], "svc_data": [], "mfg": [], "flags": None}
    while i < len(ad):
        ln = ad[i]
        if ln == 0 or i + ln >= len(ad):
            break
        t = ad[i + 1]
        v = ad[i + 2 : i + 1 + ln]
        if t == 0x01 and len(v) >= 1:
            res["flags"] = v[0]
        elif t in (0x08, 0x09):
            res["name"] = v.decode("utf-8", "replace")
        elif t in (0x02, 0x03):
            for j in range(0, len(v) - 1, 2):
                res["uuids16"].append(f"{struct.unpack_from('<H', v, j)[0]:04X}")
        elif t == 0x16 and len(v) >= 2:
            u = struct.unpack_from("<H", v, 0)[0]
            res["svc_data"].append(f"{u:04X}={v[2:].hex().upper()}")
        elif t == 0xFF and len(v) >= 2:
            cid = struct.unpack_from("<H", v, 0)[0]
            res["mfg"].append(f"{cid:04X}={v[2:].hex().upper()}")
        i += 1 + ln
    return res


def load_snoop(path: str) -> bytes:
    if path.lower().endswith(".zip"):
        with zipfile.ZipFile(path) as z:
            cands = [n for n in z.namelist() if "btsnoop" in n.lower()]
            if not cands:
                raise SystemExit("No btsnoop_hci log found inside zip.")
            target = sorted(cands, key=lambda n: (n.endswith(".last"), -z.getinfo(n).file_size))[0]
            print(f"Loaded from zip: {target} ({z.getinfo(target).file_size} bytes)")
            return z.read(target)
    with open(path, "rb") as f:
        return f.read()


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)

    data = load_snoop(sys.argv[1])
    mac_filter = sys.argv[2].upper() if len(sys.argv) > 2 else ""

    if data[:8] != b"btsnoop\x00":
        raise SystemExit(f"Invalid btsnoop magic: {data[:8]!r}")
    ver, datalink = struct.unpack_from(">II", data, 8)
    print(f"btsnoop v{ver}, datalink={datalink}")

    pos = 16
    pkt_idx = 0
    seen_adv = set()
    eir_hits, adv_hits, conn_events, smp_pkts = [], [], [], []
    handle_to_mac = {}

    def mac_ok(m: str) -> bool:
        return (not mac_filter) or (mac_filter in m.upper())

    while pos + 24 <= len(data):
        orig_len, incl_len, flags, drops, ts_us = struct.unpack_from(">IIIIQ", data, pos)
        pos += 24
        pkt = data[pos : pos + incl_len]
        pos += incl_len
        pkt_idx += 1
        if not pkt:
            continue

        direction = "RX" if (flags & 1) else "TX"
        ptype = pkt[0] if datalink == 1002 else 0
        body = pkt[1:] if datalink == 1002 else pkt

        if ptype == 0x01 and len(body) >= 3:
            opcode = struct.unpack_from("<H", body, 0)[0]
            p = body[3:]
            if opcode == 0x0405 and len(p) >= 6:
                m = fmt_mac(p[:6])
                if mac_ok(m):
                    conn_events.append(f"#{pkt_idx} TX HCI_Create_Connection(BR/EDR) mac={m}")
            elif opcode in (0x200D, 0x2043):
                conn_events.append(f"#{pkt_idx} TX LE_Create_Conn(0x{opcode:04X}) raw={p[:16].hex().upper()}")

        elif ptype == 0x04 and len(body) >= 2:
            evt, p = body[0], body[2:]
            if evt == 0x03 and len(p) >= 11:
                handle = struct.unpack_from("<H", p, 1)[0]
                m = fmt_mac(p[3:9])
                handle_to_mac[handle] = m
                if mac_ok(m):
                    conn_events.append(f"#{pkt_idx} RX Conn_Complete status=0x{p[0]:02X} handle=0x{handle:04X} mac={m}")
            elif evt == 0x23 and len(p) >= 13:
                handle = struct.unpack_from("<H", p, 1)[0]
                page, max_page = p[3], p[4]
                feats = p[5:13]
                m = handle_to_mac.get(handle, f"h0x{handle:04X}")
                if mac_ok(m):
                    note = ""
                    if page == 1:
                        note = f" [Page1: SSP_Host={feats[0]&1}, LE_Host={(feats[0]>>1)&1}, SC_Host={(feats[0]>>3)&1}]"
                    elif page == 2:
                        note = f" [Page2: SC_Controller={feats[1]&1}]"
                    conn_events.append(f"#{pkt_idx} RX Remote_Ext_Features mac={m} page={page}/{max_page} feats={feats.hex().upper()}{note}")
            elif evt == 0x18 and len(p) >= 23:
                m = fmt_mac(p[:6])
                ktype = p[22]
                knames = {4: "UNAUTH_COMB(P192)", 5: "AUTH_COMB(P192)", 7: "UNAUTH_COMB_P256(SC)", 8: "AUTH_COMB_P256(SC)"}
                if mac_ok(m):
                    conn_events.append(f"#{pkt_idx} RX Link_Key_Notification mac={m} keyType={ktype}({knames.get(ktype, '?')})")
            elif evt == 0x2F and len(p) >= 15:
                m = fmt_mac(p[1:7])
                cod = p[9] | (p[10] << 8) | (p[11] << 16)
                eir = decode_ad(p[15:])
                if mac_ok(m) and (eir["name"] or (cod & 0x4000)):
                    key = ("EIR", m, cod, eir["name"])
                    if key not in seen_adv:
                        seen_adv.add(key)
                        eir_hits.append(f"#{pkt_idx} EIR mac={m} cod=0x{cod:06X}(lea={bool(cod&0x4000)}) name='{eir['name']}' uuids16={eir['uuids16']}")
            elif evt == 0x3E and len(p) >= 1:
                sub, sp = p[0], p[1:]
                if sub == 0x0D and len(sp) >= 1:
                    num, off = sp[0], 1
                    for _ in range(num):
                        if off + 24 > len(sp):
                            break
                        eprop = struct.unpack_from("<H", sp, off)[0]
                        atype = sp[off + 2]
                        m = fmt_mac(sp[off + 3 : off + 9])
                        dlen = sp[off + 23]
                        ad = sp[off + 24 : off + 24 + dlen]
                        off += 24 + dlen
                        dec = decode_ad(ad)
                        has_lea = any(u in LEA_UUIDS for u in dec["uuids16"]) or any(
                            sd.split("=")[0] in LEA_UUIDS for sd in dec["svc_data"]
                        )
                        if has_lea and mac_ok(m):
                            key = ("EXT", m, atype, eprop, ad.hex())
                            if key not in seen_adv:
                                seen_adv.add(key)
                                adv_hits.append(
                                    f"#{pkt_idx} EXT_ADV mac={m}(t={atype}) prop=0x{eprop:04X} name='{dec['name']}' "
                                    f"flags={dec['flags']} uuids={dec['uuids16']} svcData={dec['svc_data']}"
                                )
        elif ptype == 0x02 and len(body) >= 8:
            hf = struct.unpack_from("<H", body, 0)[0]
            handle, pb = hf & 0x0FFF, (hf >> 12) & 0x3
            if pb in (0, 2):
                l2len, cid = struct.unpack_from("<HH", body, 4)
                if cid in (0x0006, 0x0007):
                    m = handle_to_mac.get(handle, f"h0x{handle:04X}")
                    if mac_ok(m):
                        smp_pkts.append(f"#{pkt_idx} {direction} SMP(cid=0x{cid:04X}) mac={m} data={body[8:8+min(l2len,24)].hex().upper()}")

    print(f"\nTotal HCI packets: {pkt_idx}")
    print(f"\n=== BR/EDR EIR ({len(eir_hits)}) ===")
    for x in eir_hits[:40]:
        print(" ", x)
    print(f"\n=== BLE Extended ADV with LE Audio Service Data ({len(adv_hits)}) ===")
    for x in adv_hits[:60]:
        print(" ", x)
    print(f"\n=== Conn / LMP Extended Features / Link Key ({len(conn_events)}) ===")
    for x in conn_events[:80]:
        print(" ", x)
    print(f"\n=== SMP / CTKD ({len(smp_pkts)}) ===")
    for x in smp_pkts[:40]:
        print(" ", x)


if __name__ == "__main__":
    main()
