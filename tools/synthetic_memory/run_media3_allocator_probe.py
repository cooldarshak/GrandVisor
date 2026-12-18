#!/usr/bin/env python3
"""Compile byte-exact Media3 1.11.1 allocator sources with small host-only dependency shims.
The allocator implementation is NOT substituted. Exact Pitwall trim method is extracted.
No Android/Media3 scheduler integration or GC/PSS claim.
"""
import argparse
import hashlib
import pathlib
import subprocess
import tempfile

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parents[1]
PIN = "8c6678b657ede1e7883fc164ef73ed483c7796c3"
BASE = "libraries/exoplayer/src/main/java/androidx/media3/exoplayer/upstream/"
HASHES = {
    "DefaultAllocator": "f754896526413ee5967af4bd65cd30bde76e0912c07f5e9b8406770f6d23f87f",
    "Allocator": "ddbbdf4b63abd6fd0787ad2570eeb3137890ea3465e471c46da829c9ec5cece4",
    "Allocation": "4e98bf95b610db5a04492a602611e027285c2bcf599dad6c8301e3d52d863ea2",
}
TRIM_SHA = "9a1b5dcf457e364c2bdb289fba2013c14f856967baef7c57bc829e171c22ddfa"
# Compared to the pinned old blob: only the Kotlin package declaration changed.
POLICY_BLOB = "229efb9b181298eb7a18d02d974a952bd8e94ea4"
SHIMS = {
    "androidx/annotation/Nullable.java": "package androidx.annotation; public @interface Nullable {}",
    "androidx/media3/common/util/NullableType.java": "package androidx.media3.common.util; import java.lang.annotation.*; @Target(ElementType.TYPE_USE) public @interface NullableType {}",
    "androidx/media3/common/util/UnstableApi.java": "package androidx.media3.common.util; public @interface UnstableApi {}",
    "androidx/media3/common/util/Util.java": "package androidx.media3.common.util; public final class Util { public static int ceilDivide(int numerator, int denominator) { return (numerator + denominator - 1) / denominator; } }",
    "com/google/common/base/Preconditions.java": "package com.google.common.base; public final class Preconditions { public static void checkArgument(boolean b) { if (!b) throw new IllegalArgumentException(); } public static <T> T checkNotNull(T t) { if (t == null) throw new NullPointerException(); return t; } }",
}

def checked_sha(data, expected):
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("source changed; rebaseline explicitly")
    return data

def git_blob(data):
    return hashlib.sha1(f"blob {len(data)}\0".encode() + data).hexdigest()

def extract_trim(path):
    source = path.read_bytes()
    if b"    fun trimUnused()" in source:
        start = source.index(b"    fun trimFreeBlocks(")
        end = source.index(b"    fun trimUnused()", start)
        source = source[start:end]
    return checked_sha(source,TRIM_SHA)

def main():
    p = argparse.ArgumentParser()
    source = p.add_mutually_exclusive_group(required=True)
    source.add_argument("--media3-checkout", type=pathlib.Path,
                        help="local git checkout containing pinned 1.11.1 tag")
    source.add_argument("--upstream-source-dir", type=pathlib.Path,
                        help="three extracted .java files; exact SHA256 checked")
    p.add_argument("--trim-source",type=pathlib.Path,
                   default=REPO/"app/src/main/java/app/grandvisor/Media3MemoryOwners.kt")
    p.add_argument("--policy-source",type=pathlib.Path,
                   default=REPO/"app/src/main/java/app/grandvisor/SteadyArchiveFreeTrimPolicy.kt")
    p.add_argument("--output",type=pathlib.Path,required=True)
    args=p.parse_args()
    policy=args.policy_source.read_bytes()
    if git_blob(policy)!=POLICY_BLOB:
        raise ValueError("production trim policy changed; rebaseline explicitly")
    trim=extract_trim(args.trim_source)
    with tempfile.TemporaryDirectory() as td:
        d=pathlib.Path(td)
        for name,digest in HASHES.items():
            raw=(args.upstream_source_dir/(name+".java")).read_bytes() if args.upstream_source_dir else subprocess.check_output(
                ["git","-C",str(args.media3_checkout),"show",PIN+":"+BASE+name+".java"])
            checked_sha(raw,digest)
            (d/(name+".java")).write_bytes(raw)
        for name,body in SHIMS.items():
            path=d/name
            path.parent.mkdir(parents=True,exist_ok=True)
            path.write_text(body+"\n")
        classes=d/"classes"
        classes.mkdir()
        subprocess.run(["javac","-d",str(classes),*map(str,d.rglob("*.java"))],check=True)
        extracted=d/"ExactTrim.kt"
        extracted.write_bytes(b"package app.grandvisor\nimport androidx.media3.exoplayer.upstream.DefaultAllocator\nprivate const val ACTIVE_RESERVE_BYTES = 2 * 1024 * 1024\n"+trim)
        policy_path=d/"SteadyArchiveFreeTrimPolicy.kt"
        policy_path.write_bytes(policy)
        jar=d/"probe.jar"
        subprocess.run(["kotlinc","-classpath",str(classes),str(extracted),str(policy_path),
                        str(HERE/"Media3AllocatorProbe.kt"),"-include-runtime","-d",str(jar)],check=True)
        result=subprocess.run(["java","-Xmx768m","-cp",f"{classes}:{jar}","app.grandvisor.Media3AllocatorProbeKt"],
                              capture_output=True,text=True,check=True)
    header=f"scope=HOST_REAL_MEDIA3_ALLOCATOR pinned_commit={PIN} android_scheduler=NOT_MEASURED pss=NOT_MEASURED\n"
    args.output.write_text(header+result.stdout)
    print(header+result.stdout,end="")

if __name__=="__main__":
    main()
