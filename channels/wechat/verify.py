"""Verify the packaged backend, including the actual embedded executable bytes."""
import hashlib
import sys
import zipfile
from pathlib import Path

here=Path(__file__).resolve().parent
jar=Path(sys.argv[1]) if len(sys.argv)>1 else here.parents[1]/"backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
prefix="BOOT-INF/classes/wechat/"
with zipfile.ZipFile(jar) as archive:
    if archive.testzip() or len(archive.namelist())!=len(set(archive.namelist())):
        raise SystemExit("Corrupt or ambiguous JAR")
    manifest=dict(line.split("=",1) for line in archive.read(prefix+"manifest.properties").decode().splitlines())
    if manifest["commit"]!="95a1232ed4e0a531cbe1a45596921816dfe2ba66":
        raise SystemExit("Wrong upstream revision")
    for key,path in {"lock":"Cargo.lock","patch":"linkmind.patch"}.items():
        if hashlib.sha256((here/path).read_bytes()).hexdigest()!=manifest[key]:
            raise SystemExit("Bundle out of date: "+path)
    for name in ["wx","ffmpeg","ffprobe"]:
        with archive.open(prefix+name) as stream:
            if hashlib.file_digest(stream,"sha256").hexdigest()!=manifest[name]:
                raise SystemExit("Digest mismatch: "+name)
    for name in ["dependencies.txt","LICENSE","THIRD_PARTY_NOTICES.txt","media-sources.json","ffmpeg-darwin-arm64.LICENSE"]:
        if not archive.read(prefix+name):
            raise SystemExit("Missing "+name)
with jar.open("rb") as stream:
    print("Verified WeChat JAR SHA-256",hashlib.file_digest(stream,"sha256").hexdigest())
