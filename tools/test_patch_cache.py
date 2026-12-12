"""Compile and run the dependency-free PatchCache tests on JDK 17+."""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory

root = Path(__file__).resolve().parents[1]
cache = root / "app/src/main/java/com/atuy/chromemobilecompat/PatchCache.java"
checks = root / "tools/PatchCacheChecks.java"
with TemporaryDirectory() as directory:
    subprocess.run([os.environ.get("JAVAC", "javac"), "--release", "17", "-d",
                    directory, str(cache), str(checks)], check=True)
    subprocess.run(["java", "-cp", directory,
                    "com.atuy.chromemobilecompat.PatchCacheChecks", directory], check=True)
