"""Exercise the actual AVC JNI plane copy with synthetic padded planes on a desktop JVM."""
from pathlib import Path
import json
import subprocess
import tempfile


def main():
    root = Path(__file__).resolve().parents[1]
    native = root / "native/architecture-g/src"
    adapter = root / "app/src/main/java/app/grandvisor/tiled/NativeAvcSequence.java"
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        (work / "Cargo.toml").write_text("""[package]
name = "pitwall_g0"
version = "0.0.0"
edition = "2021"
[lib]
crate-type = ["cdylib"]
path = "lib.rs"
[dependencies]
jni = { version = "=0.21.1", default-features = false }
""")
        modules = ("avc_jni", "avc_plane", "avc_sequence", "avc_wire", "avc_interleave", "avc_fragment", "avc_phase", "jni_buffers")
        (work / "lib.rs").write_text("#![allow(dead_code)]\n" + "".join(
            f"#[path={json.dumps(str(native / (name+'.rs')), ensure_ascii=False)}] mod {name};\n"
            for name in modules))
        # Only the Android shrinker annotation is absent on the host.
        (work / adapter.name).write_text(adapter.read_text().replace(
            "import androidx.annotation.Keep;", "").replace("@Keep", ""))
        subprocess.run(["cargo", "build", "--release", "--offline", "--target-dir", "target"],
                       cwd=work, check=True)
        subprocess.run(["javac", "-d", ".", adapter.name, str(root / "scripts/AvcPlaneBench.java")],
                       cwd=work, check=True)
        subprocess.run(["java", "-Djava.library.path=target/release",
                        "app.grandvisor.tiled.AvcPlaneBench"], cwd=work, check=True)


if __name__ == "__main__":
    main()
