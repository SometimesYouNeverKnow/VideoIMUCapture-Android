"""Build the phone's VideoIMUCapture signed with EpochRift Pocket's release key, and check it is.

    python tools/build_signed.py              # build it; print where the APK is
    python tools/build_signed.py --no-build   # only check the build already in app/build
    python tools/build_signed.py --install    # build, check, and adb install it

Why Pocket's key: Pocket reads the film roll through RollProvider, and the roll's READ_ROLL and
DELETE_ROLL permissions are signature-level. Android grants them only to an app signed with the
same key as the one that declares them, so this app and Pocket must share a signer.

The key is a file outside every repo (``%USERPROFILE%\\.pocket-release\\pocket-release.p12``, or
``POCKET_RELEASE_STORE``) and its password is in Windows Credential Manager as ``PocketReleaseKey``
(or ``POCKET_RELEASE_PASSWORD``). Gradle is handed both in the environment for the one build; the
password is never printed or put on a command line. A build signed with anything else is refused.

Install order matters once: Android grants a signature permission when the app asking for it is
installed or updated, so install this app first and Pocket (any update of it) after.
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import re
import subprocess
import sys
from ctypes import wintypes
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]  # android_app/
APK = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
APP_ID = "quest.epochrift.capture"
CREDENTIAL = "PocketReleaseKey"
DEFAULT_STORE = Path(os.environ.get("USERPROFILE") or Path.home()) / ".pocket-release" / "pocket-release.p12"


def expected_sha256() -> str:
    found = re.search(r"^pocket\.release\.sha256=([0-9A-Fa-f:]+)\s*$", (ROOT / "gradle.properties").read_text(), re.M)
    if not found:
        sys.exit("pocket.release.sha256 isn't in android_app/gradle.properties")
    return found.group(1).replace(":", "").lower()


class _CREDENTIAL(ctypes.Structure):
    _fields_ = [
        ("Flags", wintypes.DWORD), ("Type", wintypes.DWORD), ("TargetName", wintypes.LPWSTR),
        ("Comment", wintypes.LPWSTR), ("LastWritten", wintypes.FILETIME),
        ("CredentialBlobSize", wintypes.DWORD), ("CredentialBlob", ctypes.POINTER(ctypes.c_ubyte)),
        ("Persist", wintypes.DWORD), ("AttributeCount", wintypes.DWORD), ("Attributes", ctypes.c_void_p),
        ("TargetAlias", wintypes.LPWSTR), ("UserName", wintypes.LPWSTR),
    ]


def read_password() -> str | None:
    if os.environ.get("POCKET_RELEASE_PASSWORD"):
        return os.environ["POCKET_RELEASE_PASSWORD"]
    if os.name != "nt":
        return None
    advapi = ctypes.WinDLL("advapi32", use_last_error=True)
    ptr = ctypes.POINTER(_CREDENTIAL)()
    if not advapi.CredReadW(CREDENTIAL, 1, 0, ctypes.byref(ptr)):
        return None
    try:
        cred = ptr.contents
        return bytes(cred.CredentialBlob[: cred.CredentialBlobSize]).decode("utf-16-le") or None
    finally:
        advapi.CredFree(ptr)


def signing_env() -> dict[str, str]:
    store = Path(os.environ.get("POCKET_RELEASE_STORE") or DEFAULT_STORE)
    if not store.is_file():
        sys.exit(f"Pocket's release key isn't on this machine ({store}). Build on crushinator.")
    password = read_password()
    if not password:
        sys.exit(f"The release key's password isn't in Credential Manager here ({CREDENTIAL}).")
    return dict(os.environ, POCKET_RELEASE_STORE=str(store), POCKET_RELEASE_PASSWORD=password)


def build() -> None:
    gradlew = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if subprocess.run([str(gradlew), ":app:assembleDebug", "--console=plain", "-q"], cwd=ROOT,
                      env=signing_env()).returncode:
        sys.exit("The build failed.")


def _apksigner() -> Path:
    sdks = [os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT")]
    if os.environ.get("LOCALAPPDATA"):
        sdks.append(str(Path(os.environ["LOCALAPPDATA"]) / "Android" / "Sdk"))
    name = "apksigner.bat" if os.name == "nt" else "apksigner"
    for sdk in filter(None, sdks):
        tools = sorted((Path(sdk) / "build-tools").glob(f"*/{name}"), reverse=True)
        if tools:
            return tools[0]
    sys.exit("Can't find apksigner (the Android SDK's build-tools) to check the build's signature.")


def signer_sha256(apk: Path) -> str | None:
    out = subprocess.run([str(_apksigner()), "verify", "--print-certs", str(apk)], capture_output=True, text=True)
    found = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-f]{64})", out.stdout)
    return found.group(1) if out.returncode == 0 and found else None


def built(apk: Path) -> tuple[str | None, str | None]:
    """The id and version name Gradle wrote beside the build."""
    try:
        meta = json.loads(apk.with_name("output-metadata.json").read_text())
        return str(meta["applicationId"]), str(meta["elements"][0]["versionName"])
    except (OSError, ValueError, KeyError, IndexError, TypeError):
        return None, None


def check(apk: Path) -> str:
    if not apk.is_file():
        sys.exit(f"No build at {apk}")
    app_id, version = built(apk)
    if app_id != APP_ID:
        sys.exit(f"The build is {app_id}, not {APP_ID}.")
    if signer_sha256(apk) != expected_sha256():
        sys.exit("The build isn't signed with Pocket's release key: Pocket couldn't read its roll.")
    return version or "?"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--no-build", action="store_true", help="only check the build already made")
    parser.add_argument("--install", action="store_true", help="adb install it once checked")
    args = parser.parse_args()
    if not args.no_build:
        build()
    version = check(APK)
    print(f"{APP_ID} {version}, signed with Pocket's release key: {APK}")
    if args.install:
        if subprocess.run(["adb", "install", "-r", str(APK)]).returncode:
            sys.exit("adb install failed.")


if __name__ == "__main__":
    main()
