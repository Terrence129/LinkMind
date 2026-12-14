"""Build the LinkMind macOS arm64 bundle from one pinned source tree."""
import argparse
import hashlib
import json
import os
import platform
import shutil
import subprocess
import tarfile
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
COMMIT = "95a1232ed4e0a531cbe1a45596921816dfe2ba66"
MEDIA = {"ffmpeg": "c133c4f9aab18833addafaf59417116b1ecca6dd55792ad782b6defec0209bf5",
         "ffprobe": "71a1d6fff8dfe14eef13761b10e4b657aea6b01fc39fb044949d3cdcd731614b"}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def sources(repo, work):
    archive = work / "upstream.tar"
    subprocess.run(["git", "-C", repo, "archive", "-o", archive, COMMIT,
                    "packages/native-client-rust", "LICENSE", "packages/cli/THIRD_PARTY_NOTICES.txt"], check=True)
    with tarfile.open(archive) as tar:
        tar.extractall(work, filter="data")
    rust = work / "packages/native-client-rust"
    subprocess.run(["patch", "-f", "-p1", "-i", HERE / "linkmind.patch"], cwd=rust, check=True)
    shutil.copyfile(HERE / "Cargo.lock", rust / "Cargo.lock")
    return rust


def build(args, work):
    rust = sources(args.repo, work)
    if args.check:
        return
    if (platform.system(), platform.machine()) != ("Darwin","arm64"):
        raise SystemExit("Only the macOS arm64 bundle is supported")
    if not subprocess.check_output(["rustc","--version"],text=True).startswith("rustc 1.93.1 "):
        raise SystemExit("Use Rust 1.93.1")
    app = args.media.resolve()
    subprocess.run(["codesign", "--verify", "--deep", "--strict", "-R=anchor apple generic and certificate leaf[subject.OU] = \"248S352SRV\"", app], check=True)
    dist = HERE / "dist/wechat"
    output = work / "wechat"
    output.mkdir()
    for name, expected in MEDIA.items():
        shutil.copyfile(app / "Contents/MacOS" / name, output / name)
        if digest(output / name) != expected:
            raise SystemExit("Unexpected media binary: " + name)
    resources = app / "Contents/Resources/resources"
    for doc in [work / "LICENSE", work / "packages/cli/THIRD_PARTY_NOTICES.txt",
                resources / "media-sources.json", resources / "ffmpeg-darwin-arm64.LICENSE",
                resources / "ffmpeg-darwin-arm64.README"]:
        shutil.copyfile(doc, output / doc.name)
    target = Path(os.environ.get("CARGO_TARGET_DIR", HERE / "target")).resolve()
    env = os.environ | dict(CARGO_PROFILE_RELEASE_OPT_LEVEL="1", CARGO_TARGET_DIR=str(target))
    subprocess.run(["cargo","build","--locked","--release","-p","wx-native","--bin","wx"],cwd=rust,env=env,check=True)
    shutil.copyfile(target / "release/wx", output / "wx")
    tree = subprocess.check_output(["cargo","tree","--locked","--offline","-p","wx-native","-e","normal,build",
                                    "--prefix","none","--format","{p} {l}"],cwd=rust,env=env,text=True)
    deps = sorted({line.replace(" (*)","").replace(str(rust),".") for line in tree.splitlines()})
    (output/"dependencies.txt").write_text("\n".join(deps)+"\n")
    manifest = {"commit":COMMIT, "lock":digest(HERE/"Cargo.lock"), "patch":digest(HERE/"linkmind.patch")}
    for name in ["wx",*MEDIA]:
        manifest[name]=digest(output/name)
    (output/"manifest.properties").write_text("".join(f"{k}={v}\n" for k,v in manifest.items()))
    dist.mkdir(parents=True,exist_ok=True)
    for path in sorted(output.iterdir(),key=lambda p:p.name=="manifest.properties"):
        path.replace(dist/path.name)
    print(json.dumps(manifest,indent=2))


if __name__ == "__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--repo",type=Path,default=HERE.parents[2]/"reference/channels/agent-wechat")
    parser.add_argument("--media",type=Path,default=Path("/Applications/AgentWechat.app"))
    parser.add_argument("--check",action="store_true",help="only verify source and apply patches")
    (HERE/"target").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=HERE/"target") as temp:
        build(parser.parse_args(), Path(temp))
