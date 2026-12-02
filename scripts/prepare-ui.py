"""Prepare the sibling Glasmio checkout and optional host-owned SF Pro build inputs."""
from pathlib import Path
import argparse
import hashlib
import subprocess
import urllib.request

ROOT = Path(__file__).resolve().parent.parent
FONT_TAG = "v27.0.1789118100"
FONTS = {
    "SF-Pro.ttf": "7270e1593be7b88597d8ab302e4d156a33084c85b8161e042ff6510cdaf10e10",
    "SF-Pro-Italic.ttf": "9c80b0d5ec685fc6408c40f8698f7c5f6f8115be3981a5c23e00f11726b20c5f",
}


def git(*args):
    return subprocess.check_output(["git", *map(str, args)], text=True).strip()


def sha256(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def source_directory(override, properties):
    if override:
        return (ROOT / override).resolve()
    for line in reversed(properties.splitlines()):
        key, separator, value = line.partition("=")
        if separator and key.strip() == "glasmio.sourceDir":
            path = value.strip().replace(r"\:", ":").replace("\\\\", "\\")
            return (ROOT / path).resolve()
    return ROOT.parent / "Glasmio"


def prepare(library, with_fonts, properties, text):
    if not library.exists() and library == ROOT.parent / "Glasmio":
        git("clone", "--depth", "1", "https://github.com/NEORUAA/Glasmio.git", library)
    if not (library / "settings.gradle.kts").is_file():
        raise SystemExit(f"Glasmio source is missing at {library}. Select an existing checkout with --source-dir.")
    revision = git("-C", library, "rev-parse", "HEAD") if (library / ".git").exists() else "source tree"
    print(f"Glasmio {revision} ({library})")
    sdk = next((line for line in text.splitlines() if line.startswith("sdk.dir=")), None)
    library_properties = library / "local.properties"
    if sdk and not library_properties.exists():
        library_properties.write_text(sdk + "\n", encoding="utf-8")
    if with_fonts:
        destination = ROOT / ".tooling/fonts"
        destination.mkdir(parents=True, exist_ok=True)
        for name, expected in FONTS.items():
            output = destination / name
            if not output.exists():
                temporary = destination / (name + ".download")
                url = f"https://raw.githubusercontent.com/bradleyhodges/SFWindows/{FONT_TAG}/SF%20Pro/{name}"
                urllib.request.urlretrieve(url, temporary)
                if sha256(temporary) != expected:
                    raise SystemExit("Font checksum mismatch: " + name)
                temporary.replace(output)
            if sha256(output) != expected:
                raise SystemExit("Existing font differs from the pinned SFWindows version: " + name)
            print("Verified " + name)
        original = text
        for key, name in [("glasmio.symbolFont", "SF-Pro.ttf"), ("glasmio.italicFont", "SF-Pro-Italic.ttf")]:
            if not any(line.startswith(key + "=") for line in text.splitlines()):
                text = text.rstrip() + "\n" + key + "=" + (destination / name).as_posix() + "\n"
        if text != original:
            properties.write_text(text, encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fonts", action="store_true", help="Download and verify the user-selected SFWindows fonts as local APK inputs.")
    parser.add_argument("--source-dir", help="Use this existing checkout instead of the configured Glasmio source.")
    parser.add_argument("--print-source-dir", action="store_true", help="Print the selected directory without preparing it.")
    args = parser.parse_args()
    properties = ROOT / "local.properties"
    text = properties.read_text(encoding="utf-8") if properties.exists() else ""
    library = source_directory(args.source_dir, text)
    if args.print_source_dir:
        print(library)
    else:
        prepare(library, args.fonts, properties, text)
