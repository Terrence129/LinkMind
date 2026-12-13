"""Prepare a stopped, single-account Agent WeChat 4.7.1 installation. Never log account data."""
import argparse
from contextlib import closing, contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import stat
import subprocess
from uuid import UUID, uuid4

ROOT = Path.home()/".linkmind/wechat"
DATABASE = ["-h","127.0.0.1","-p","5432","-w","-d","linkmind_demo"]


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


@contextmanager
def stopped(directory):
    fd = os.open(directory/"owner.lock",os.O_RDONLY|os.O_NOFOLLOW)
    try:
        fcntl.flock(fd,fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def inventory(root):
    result={}
    for path in root.rglob("*"):
        info=path.lstat()
        require(info.st_uid==os.getuid(), "foreign files")
        if stat.S_ISDIR(info.st_mode):
            continue
        require(stat.S_ISREG(info.st_mode) and info.st_nlink==1,"links or special files")
        with path.open("rb") as file:
            result[str(path.relative_to(root))]=hashlib.file_digest(file,"sha256").hexdigest()
    return result


def database(path):
    db=sqlite3.connect(path.as_uri()+"?mode=rw",uri=True)
    db.execute("pragma trusted_schema=off")
    require(db.execute("pragma quick_check").fetchall()==[("ok",)],"invalid database")
    return closing(db)


def verify(copy,source,target,binding):
    account,username=binding["account"],binding["username"]
    require(all(re.fullmatch(r"[A-Za-z0-9_@.-]{1,256}",x) and x not in (".","..")
                for x in (account,username)),"invalid identity")
    home=Path("accounts")/account
    profile=home/"profile"
    require(list((copy/"accounts").iterdir())==[copy/home],"extra accounts")
    require((copy/"storage-key").is_file(),"external storage key")
    require(not any((copy/name).exists() for name in ("migration.properties","legacy-root")),"already migrated")
    users=[p for p in (copy/profile/"xwechat_files").iterdir() if (p/"db_storage").is_dir()]
    require(len(users)==1 and re.fullmatch(re.escape(username)+r"_[0-9a-f]{4}",users[0].name),
            "profile identity cannot be verified")
    require(any((users[0]/"db_storage").rglob("*.db")),"empty profile")
    with database(copy/"registry.sqlite") as db:
        rows=db.execute("select id,storage_mode,profile_path,removed_at from accounts").fetchall()
        require(rows==[(account,"managed",str(source/profile),None)],"external or mismatched profile")
        require(not db.execute("select 1 from account_settings where keys_file is not null").fetchone(),"external keys")
        server=db.execute("select value from metadata where key='server_id'").fetchone()
        require(server and re.fullmatch("[a-zA-Z0-9_-]{1,128}",server[0]),"unknown server")
        db.execute("update accounts set profile_path=?",(str(target/profile),))
        db.execute("update access_tokens set revoked=1")
        db.commit()
    with database(copy/home/"agent/control.sqlite") as db:
        for table,terminal in [("outbox",("accepted","failed","cancelled")),
                               ("operations",("failed","cancelled","succeeded","expired")),
                               ("media_jobs",("accepted","available","failed","cancelled","expired","unsupported"))]:
            require(not db.execute(f"select 1 from {table} where state not in {terminal} limit 1").fetchone(),
                    f"unresolved {table}")
        start,end=db.execute("select min(sequence),max(sequence) from events").fetchone()
        cursor=binding["cursor"]
        require((start is None and cursor==0) or (start is not None and start-1<=cursor<=end),"event gap")
    (copy/"api-token").unlink(missing_ok=True)
    (copy/"legacy-root").write_text(str(source))
    data=binding|{"server":server[0]}
    (copy/"migration.properties").write_text("".join(f"{k}={v}\n" for k,v in data.items()),encoding="ascii")


def selected(owner):
    # UUID normalization happens before building this read-only query.
    sql=f"""SELECT json_build_object('owner',owner_id,'account',account_id,'username',own_username,
        'directory',id,'version',version,'cursor',cursor)
        FROM channel_route c WHERE application='wechat' AND owner_id='{UUID(owner)}'
        AND NOT EXISTS (SELECT FROM wechat_installation)
        AND NOT EXISTS (SELECT FROM channel_dispatch_origin WHERE connection_id=c.id
                        AND state IN ('QUEUED','DISPATCHED','UNKNOWN','READY','RUNNING','REVIEW','QUESTION'))
        AND NOT EXISTS (SELECT FROM channel_manual_action WHERE connection_id=c.id AND state IN ('DISPATCHED','UNKNOWN'))
        AND NOT EXISTS (SELECT FROM channel_event WHERE connection_id=c.id AND decision IS NULL)"""
    raw=subprocess.check_output(["psql","-XAt",*DATABASE,"-v","ON_ERROR_STOP=1","-c",sql])
    require(raw.strip(),"no matching binding, installation exists or pending operations")
    return json.loads(raw)


def prepare(root,source,binding,backup_db):
    target=root/str(UUID(binding["directory"]))
    require(not target.exists() and not target.is_symlink(),"destination occupied")
    require(not root.is_relative_to(source) and not source.is_relative_to(root),"overlapping directories")
    backup=root/("backup-"+str(uuid4()))
    backup.mkdir(mode=0o700)
    work=backup/"pending"
    with stopped(source):
        before=inventory(source)
        shutil.copytree(source,backup/"original",symlinks=True)
        require(inventory(backup/"original")==before,"backup mismatch")
        backup_db(backup/"linkmind.dump")
        shutil.copytree(backup/"original",work)
        require(inventory(work)==before,"copy mismatch")
        verify(work,source,target,binding)
        require(inventory(source)==before,"source changed")
        (backup/"checksums.json").write_text(json.dumps(before))
        work.rename(target)
    return backup


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("owner",type=UUID)
    parser.add_argument("source",type=Path)
    parser.add_argument("--stopped",required=True,action="store_true",help="LinkMind, old daemon and autostart are stopped")
    args=parser.parse_args()
    os.umask(0o077)
    ROOT.mkdir(parents=True,mode=0o700,exist_ok=True)
    require(not ROOT.is_symlink() and ROOT.stat().st_uid==os.getuid(),"unsafe destination")
    ROOT.chmod(0o700)
    binding=selected(str(args.owner))
    def dump(path):
        subprocess.run(["pg_dump",*DATABASE,"-Fc","--no-owner","-f",path],check=True)
        subprocess.run(["pg_restore","-l",path],check=True,stdout=subprocess.DEVNULL)
        require(selected(str(args.owner))==binding,"connection changed")
    backup=prepare(ROOT.resolve(),args.source.resolve(strict=True),binding,dump)
    print("Prepared offline copy. Keep private backup:",backup)


if __name__=="__main__":
    main()
