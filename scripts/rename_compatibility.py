"""Fail closed when a reuse lane crosses an Android/JNI namespace migration."""
import re
import subprocess


def require_current_namespace(source):
    old = subprocess.check_output(["git", "show", f"{source}:app/build.gradle.kts"], text=True)
    with open("app/build.gradle.kts", encoding="utf-8") as stream:
        current = stream.read()
    def identities(text):
        return tuple(re.search(r'\b' + key + r'\s*=\s*"([^"]+)"', text).group(1)
                     for key in ("namespace", "applicationId"))
    if identities(old) != identities(current):
        raise ValueError("Historical APK/JNI namespace differs: run the full current-source build "
                         "to establish the first GrandVisor baseline; prior Rust/Swappy binaries "
                         "and historical harnesses cannot be reused across the rename")
