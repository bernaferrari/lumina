"""Prune older linked test and example variants in a Cargo debug profile."""
import fcntl
from collections import defaultdict
from pathlib import Path
import re
import stat
import sys
import time


def prune(profile):
    # Cargo hashes identify build variants, not age. Only target fingerprints
    # identify an executable as a test or example rather than a shipping binary.
    fingerprints = {
        p.name.rsplit("-", 1)[-1]: p for p in (profile / ".fingerprint").iterdir()
    }
    families = defaultdict(list)
    for directory in ("deps", "examples"):
        for path in (profile / directory).glob("*"):
            match = re.fullmatch(r"(.+)-([0-9a-f]{16})", path.name)
            if not match or not (fingerprint := fingerprints.get(match[2])):
                continue
            info = path.lstat()
            if not stat.S_ISREG(info.st_mode) or not info.st_mode & 0o111:
                continue
            for meta in fingerprint.glob("*.json"):
                if meta.name.startswith(("test-", "example-")):
                    package = fingerprint.name.rsplit("-", 1)[0]
                    families[package, meta.name, directory].append((info.st_mtime, path, info))
                    break

    count = size = 0
    cutoff = time.time() - 48 * 3600
    for variants in families.values():
        for modified, path, info in sorted(variants, reverse=True)[1:]:
            if modified < cutoff and info.st_nlink == 1:
                path.unlink()
                count += 1
                size += info.st_blocks * 512
    print(f"Removed {count} older test and example executables ({size / 2**30:.2f} GiB).")


if __name__ == "__main__":
    profile = Path(sys.argv[1])
    if (profile / ".fingerprint").is_dir():
        with (profile / ".cargo-lock").open("a+b") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                sys.exit("Cargo is using the debug profile. Try again when the build finishes.")
            prune(profile)
