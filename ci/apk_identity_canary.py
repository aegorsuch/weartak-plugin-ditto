import sys
import zipfile


CANARY = b"WEARTAK_SYNTHETIC_IDENTITY_CANARY_364"


def verify_apk(path):
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        if "classes.dex" not in names:
            raise ValueError("APK is missing classes.dex")
        for info in apk.infolist():
            if info.is_dir():
                continue
            with apk.open(info) as entry:
                previous = b""
                while True:
                    chunk = entry.read(65536)
                    if not chunk:
                        break
                    combined = previous + chunk
                    if CANARY in combined:
                        raise ValueError(f"Synthetic identity found in APK entry: {info.filename}")
                    previous = combined[-(len(CANARY) - 1):]


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python3 ci/apk_identity_canary.py APK")
    verify_apk(sys.argv[1])
    print("Synthetic identity absent from APK entries")
