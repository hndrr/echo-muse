"""Check the actual unsigned Personal APK before it leaves the build job."""
from pathlib import Path
from zipfile import ZipFile


def verify(apk, assets):
    with ZipFile(apk) as archive:
        names = archive.namelist()
        expected = {"chat/device.html", "chat/react-license.txt"}
        if {name[len("assets/"):] for name in names if name.startswith("assets/chat/")} != expected:
            raise ValueError("Unexpected or missing Web chat assets")
        for name in expected:
            source = assets / name
            if not source.stat().st_size or archive.read("assets/" + name) != source.read_bytes():
                raise ValueError(f"Missing or stale Web chat asset: {name}")
        private_names = {"web-chat.json", "opening-topics.json", "echo-voice-ready.json"}
        if any(name.lower().endswith((".key", ".pem", ".p12", ".jks", ".keystore", ".gguf", ".local.json"))
               or Path(name).name.lower() in private_names or ".local" in Path(name).parts for name in names):
            raise ValueError("Private setup material found in APK")


if __name__ == "__main__":
    verify(Path("app/build/outputs/apk/personal/app-personal-unsigned.apk"),
           Path("web/dist/android"))
