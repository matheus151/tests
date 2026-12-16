#!/usr/bin/env python3
"""
Coloca assets/keys.properties dentro do APK base e assina de novo (APK Signature
Scheme v2) com a mesma chave do build. Assim as chaves de API nunca vão para o
GitHub.

uso: inject_keys.py base.apk keys.properties release.jks senha saida.apk
"""
import struct, sys, zlib, hashlib, time
from cryptography.hazmat.primitives.serialization import pkcs12, Encoding, PublicFormat
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.hazmat.primitives import hashes

MAGIC = b"APK Sig Block 42"
V2_ID = 0x7109871A
ALG_RSA_PKCS1_SHA256 = 0x0103


def lp(b):  # length-prefixed (uint32)
    return struct.pack("<I", len(b)) + b


def split_apk(data):
    eocd = data.rfind(b"PK\x05\x06", max(0, len(data) - 65557))
    if eocd < 0:
        raise SystemExit("EOCD não encontrado")
    cd_size, cd_off = struct.unpack_from("<II", data, eocd + 12)
    entries_end = cd_off
    if data[cd_off - 16:cd_off] == MAGIC:  # tira a assinatura antiga
        blk_size = struct.unpack_from("<Q", data, cd_off - 24)[0]
        entries_end = cd_off - blk_size - 8
    return data[:entries_end], data[cd_off:cd_off + cd_size], data[eocd:]


def add_entry(entries, cd, eocd, name, content):
    nb = name.encode()
    crc = zlib.crc32(content) & 0xFFFFFFFF
    comp = zlib.compressobj(9, zlib.DEFLATED, -15)
    packed = comp.compress(content) + comp.flush()
    t = time.localtime()
    dostime = (t.tm_hour << 11) | (t.tm_min << 5) | (t.tm_sec // 2)
    dosdate = ((t.tm_year - 1980) << 9) | (t.tm_mon << 5) | t.tm_mday
    off = len(entries)
    local = struct.pack("<IHHHHHIIIHH", 0x04034B50, 20, 0x0800, 8, dostime, dosdate,
                        crc, len(packed), len(content), len(nb), 0) + nb + packed
    central = struct.pack("<IHHHHHHIIIHHHHHII", 0x02014B50, 20, 20, 0x0800, 8, dostime, dosdate,
                          crc, len(packed), len(content), len(nb), 0, 0, 0, 0, 0, off) + nb
    entries = entries + local
    cd = cd + central
    n = struct.unpack_from("<H", eocd, 10)[0] + 1
    eocd = bytearray(eocd)
    struct.pack_into("<HHII", eocd, 8, n, n, len(cd), len(entries))
    return entries, cd, bytes(eocd)


def remove_entry(entries, cd, eocd, name):
    """Remove do diretório central uma entrada já existente (o conteúdo fica órfão)."""
    nb = name.encode()
    out = b""; i = 0; removed = 0
    while i < len(cd):
        nlen, elen, clen = struct.unpack_from("<HHH", cd, i + 28)
        rec = cd[i:i + 46 + nlen + elen + clen]
        if cd[i + 46:i + 46 + nlen] == nb:
            removed += 1
        else:
            out += rec
        i += len(rec)
    if removed:
        n = struct.unpack_from("<H", eocd, 10)[0] - removed
        eocd = bytearray(eocd)
        struct.pack_into("<HHI", eocd, 8, n, n, len(out))
        eocd = bytes(eocd)
    return entries, out, eocd


def chunk_digest(sections):
    digests = []
    for s in sections:
        for i in range(0, len(s), 1 << 20):
            c = s[i:i + (1 << 20)]
            digests.append(hashlib.sha256(b"\xa5" + struct.pack("<I", len(c)) + c).digest())
    return hashlib.sha256(b"\x5a" + struct.pack("<I", len(digests)) + b"".join(digests)).digest()


def sign(entries, cd, eocd, key, cert):
    eocd_d = bytearray(eocd)
    struct.pack_into("<I", eocd_d, 16, len(entries))
    digest = chunk_digest([entries, cd, bytes(eocd_d)])
    cert_der = cert.public_bytes(Encoding.DER)
    signed_data = (lp(lp(struct.pack("<I", ALG_RSA_PKCS1_SHA256) + lp(digest)))
                   + lp(lp(cert_der)) + lp(b""))
    sig = key.sign(signed_data, padding.PKCS1v15(), hashes.SHA256())
    pub = key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    signer = lp(signed_data) + lp(lp(struct.pack("<I", ALG_RSA_PKCS1_SHA256) + lp(sig))) + lp(pub)
    value = lp(lp(signer))
    pair = struct.pack("<Q", 4 + len(value)) + struct.pack("<I", V2_ID) + value
    size = len(pair) + 8 + 16
    block = struct.pack("<Q", size) + pair + struct.pack("<Q", size) + MAGIC
    eocd_f = bytearray(eocd)
    struct.pack_into("<I", eocd_f, 16, len(entries) + len(block))
    return entries + block + cd + bytes(eocd_f)


def main():
    base, keys, jks, pw, out = sys.argv[1:6]
    data = open(base, "rb").read()
    key, cert, _ = pkcs12.load_key_and_certificates(open(jks, "rb").read(), pw.encode())
    entries, cd, eocd = split_apk(data)
    entries, cd, eocd = remove_entry(entries, cd, eocd, "assets/keys.properties")
    entries, cd, eocd = add_entry(entries, cd, eocd, "assets/keys.properties", open(keys, "rb").read())
    open(out, "wb").write(sign(entries, cd, eocd, key, cert))
    print("ok:", out)


if __name__ == "__main__":
    main()
