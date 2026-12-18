"""Check actual DEX definitions required by the cross-variant proof runner."""
import struct,zipfile,sys,re
def classes(raw):
    u=lambda off:struct.unpack_from("<I",raw,off)[0]
    strings,types,defs=u(60),u(68),u(100)
    def string(i):
        off=u(strings+4*i)
        while raw[off]&128:off+=1
        off+=1
        return raw[off:raw.index(b"\0",off)].decode("utf-8","replace")
    return {string(u(types+4*u(defs+32*i))) for i in range(u(96))}
def verify(path):
    with zipfile.ZipFile(path) as z:
        actual=set().union(*(classes(z.read(n)) for n in z.namelist() if re.fullmatch(r"classes[0-9]*\.dex",n)))
    wanted={"Lapp/grandvisor/R4UpgradeProof;","Landroidx/tracing/Trace;","Lapp/grandvisor/scene/SingleDecoderSceneTestActivity;","Lapp/grandvisor/BuildConfig;","Lapp/grandvisor/tiled/NativeHotPath;","Lapp/grandvisor/tiled/NativeStitchingEngine;","Lapp/grandvisor/HudSwappy;"}
    if wanted-actual:raise ValueError("Minified proof DEX missing definitions: "+str(sorted(wanted-actual)))
if __name__=="__main__":verify(sys.argv[1])
