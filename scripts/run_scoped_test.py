#!/usr/bin/env python3
"""Collect orphaned children of one finite Linux test command in a cloud workspace.

Run in the foreground. Do not use for tools that intentionally start persistent
servers. Standard input and both output streams belong to the child. The final
stderr receipt describes collection only. The exit code is the command's.
"""
import ctypes
import json
import os
import subprocess
import sys


def run(command):
    if not sys.platform.startswith("linux"):
        raise SystemExit("Linux child collection requires prctl")
    libc=ctypes.CDLL(None,use_errno=True)
    pr_set_child_subreaper=36
    if libc.prctl(pr_set_child_subreaper,1,0,0,0)!=0:
        raise OSError(ctypes.get_errno(),"PR_SET_CHILD_SUBREAPER")
    try:
        child=subprocess.Popen(command)
    except OSError as exc:
        print(f"Cannot start test command ({exc.strerror})",file=sys.stderr)
        return 127 if isinstance(exc,FileNotFoundError) else 126
    # Collect while the test is running, even if the direct child lives for
    # hours. Waiting on the direct child first can still exhaust a PID quota.
    adopted=0
    while True:
        try:
            pid,status=os.waitpid(-1,0)
        except ChildProcessError:
            break
        if pid==child.pid:
            child.returncode=os.waitstatus_to_exitcode(status)
        else:
            adopted+=1
    code=child.returncode
    if code is None:
        raise RuntimeError("Lost direct command status")
    print(json.dumps(dict(adoptedChildrenCollected=adopted,directExit=code)),file=sys.stderr)
    return code if code>=0 else 128-code


if __name__=="__main__":
    if len(sys.argv)<2:
        raise SystemExit("usage: run_scoped_test.py COMMAND [ARG ...]")
    sys.exit(run(sys.argv[1:]))
