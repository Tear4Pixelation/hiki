#!/usr/bin/env python3
"""Downloads the spelling engine and the languages of manifest.json from our fork's releases (README.md).

download.py [<directory>]   to <directory>/<version>, by default where the Gradle build looks for it.
"""
import hashlib
import json
import shutil
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

RELEASES = "https://github.com/Tear4Pixelation/nlprule/releases/download"
DEFAULT_DIRECTORY = Path.home() / "Documents/AppDev/nlprule/storage/hiki"


def expected_files(entry):
    """The files with their sums; of what is there compressed, only that."""
    if "brotli" in entry:
        return expected_files(entry["brotli"])
    if "file" in entry:
        return {entry["file"]: entry["sha256"]}
    return {name: checksum for part in entry.values() if isinstance(part, dict) for name, checksum in expected_files(part).items()}


def main():
    manifest = json.loads((Path(__file__).resolve().parent / "manifest.json").read_text())
    version = manifest["version"]
    directory = Path(sys.argv[1] if len(sys.argv) > 1 else DEFAULT_DIRECTORY).resolve()
    if (directory / version).exists():
        print(f"{directory / version} is there already")
        return
    directory.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=directory) as temporary:
        archive = Path(temporary) / "archive.tar.xz"
        with urllib.request.urlopen(f"{RELEASES}/hiki-spelling-{version}/hiki-spelling-{version}.tar.xz", timeout=60) as response, archive.open("wb") as file:
            shutil.copyfileobj(response, file)
        with tarfile.open(archive) as content:
            # Python before 3.12 may not know the filter.
            content.extractall(temporary, **({"filter": "data"} if hasattr(tarfile, "data_filter") else {}))
        unpacked = Path(temporary) / version
        files = expected_files(manifest["engine"])
        for language in manifest["languages"]:
            files.update(expected_files({part: language[part] for part in ("tokenizer", "rules")}))
        for name, checksum in files.items():
            if hashlib.sha256((unpacked / name).read_bytes()).hexdigest() != checksum:
                sys.exit(f"{name} doesn't have the SHA-256 sum in manifest.json")
        unpacked.rename(directory / version)
    print(f"{directory / version}: {len(files)} files")


if __name__ == "__main__":
    main()
