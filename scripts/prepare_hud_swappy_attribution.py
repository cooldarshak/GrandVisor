"""Proof build only: verify the pinned Prefab AAR and preserve its source notices."""
import base64
import hashlib
import json
import pathlib
import sys
import zlib
import zipfile

VERSION = "2.1.3"
REV = "f81f888fe11e9540dd580edf5993232172ed3cbe"
SOURCE = "https://android.googlesource.com/platform/frameworks/opt/gamesdk/+/" + REV + "/"
BLOBS = {
    "LICENSE": "77959c7d33222abca7d4956d0f11c1f443613ffa",
    "THIRD_PARTY_NOTICES": "ad35b54cd27b7edcda41a33ba8c6d37cc88d87a7",
}
# Exact notices from the pinned upstream revision, recovered from the previously
# verified APK. Keep these inline so Gradle's existing script input tracks every
# byte; preparation has no network dependency. Each decoded blob is verified.
NOTICE_DATA = {
    'LICENSE': (
        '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'
    ),
    'THIRD_PARTY_NOTICES': (
        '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'
        'iyqZTKtzah7lzjUCUHInywykXebsP2SZRPkfLy//svX8vPwzE/PftPaSmN9TZn5Pqfkv5q0HvQmxy/Bq0O2oiyZBQbW2s9d//Sup'
        'vK++enr+2ii64Fn564rSC+7KX9+RwHb7rKeug0emru+44Dl4cOr6ntudg4enru+/2jl4YOr6S/c6Bw9IXT/kUufgi6nrB9/oHNyb'
        'uv4TK2h2bA4i5tzHSP0PDFoL6lhQ2oWcSezuRhFv81sQrTRK2u719lFzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxz'
        'kWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxzkWxz'
        'kWxzkWxzkWxzkWxzkWxzkWxzkWxzkaxxQY+3/gSnmD5/o/jwN+LDtnYrfgOPL4OgrN1qwave4Gwz39aMzDbzbf/II7N365HOybvB'
        '8ONFr6vINQ60Bv8DXd2p72d79iBYZf5Kad/H3tC2j0kwg0Zg8qBPmwTb7r5+6iQYerHPv8SMeZeYkV/9nDmw+j1mZL6fPArmX2WG'
        'kB5xmxl7wI2YZrdPGQrbfZ8ZQnzcXNj9V5qRv/ng0bAv3mqG4B42Hfagi80qm33G3WZmQIz8s2ddb/Ywt2vJb6MFiN72TO+rY/jr'
        'dUjh04VIy1tv6PauS7H/zur2sOZ2+J6nHi31VIzq13+8jt7H7cpeEfbJN2k+64rlncMRj0AlMI0V9ynsL2nroNrQtq2yd9+4vIvj'
        'dl+97EbDnn7/sgLy6Cs0qxdoovrdthPaDRmja4jijtr801dgmDoT1HiknMek0M/QKhhLBaZLv9l6hFELHmLU7rBowdMsWtWcBU81'
        'Z74tC75kyx5yM2ewH0sWPG282TNjwf/+eHPwMAN2p/UKnmK9aqYreJzp+h82mY/7'
    ),
}

ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
PREFIX = "licenses/ANDROIDX_GAMES_FRAME_PACING_"

def blob_id(data):
    return hashlib.sha1(b"blob " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()

def verify_blob(name, data):
    if blob_id(data) != BLOBS[name]:
        raise ValueError("Upstream notice digest mismatch: " + name)

def verify_aar(path):
    with zipfile.ZipFile(path) as aar:
        names = set(aar.namelist())
        root = "prefab/modules/swappy_static/"
        package = json.loads(aar.read("prefab/prefab.json"))
        if package.get("name") != "games-frame-pacing":
            raise ValueError("Unexpected Prefab package: " + repr(package))
        for header in ("swappyGL.h", "swappyGL_extra.h"):
            if root + "include/swappy/" + header not in names:
                raise ValueError("Missing pinned Swappy API header: " + header)
        json.loads(aar.read(root + "module.json"))
        for abi in ABIS:
            directory = root + "libs/android." + abi + "/"
            archives = [n for n in names if n.startswith(directory) and n.endswith(".a")]
            if len(archives) != 1:
                raise ValueError("Missing or ambiguous Swappy static ABI: " + abi)
            metadata = json.loads(aar.read(directory + "abi.json"))
            if metadata.get("abi") != abi:
                raise ValueError("Prefab ABI metadata mismatch: " + abi)
            if aar.read(archives[0])[:8] != b"!<arch>\n":
                raise ValueError("Invalid static archive: " + abi)

def prepare(aar, output):
    verify_aar(aar)
    output = pathlib.Path(output)
    for name in BLOBS:
        data = zlib.decompress(base64.b64decode(NOTICE_DATA[name], validate=True))
        verify_blob(name, data)
        target = output / (PREFIX + name + ".txt")
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)

if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("usage: prepare_hud_swappy_attribution.py PINNED_AAR ASSETS_DIRECTORY")
    prepare(*sys.argv[1:])
