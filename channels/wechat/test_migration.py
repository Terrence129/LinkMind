import sqlite3
import tempfile
import unittest
from pathlib import Path
from uuid import uuid4

from migrate import inventory,prepare,stopped


class Migration(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base=Path(tmp.name).resolve()
        self.source=base/"old"
        self.new=base/"new"
        self.new.mkdir()
        self.binding=dict(directory=str(uuid4()),owner=str(uuid4()),account="one",username="wxid_test",cursor=7,version=3)
        self.target=self.new/self.binding["directory"]
        home=self.source/"accounts/one"
        profile=home/"profile"
        db=profile/"xwechat_files/wxid_test_aa01/db_storage/message"
        db.mkdir(parents=True)
        (db/"message.db").write_bytes(b"example")
        (home/"agent").mkdir()
        (self.source/"storage-key").write_bytes(b"synthetic")
        (self.source/"api-token").write_bytes(b"old")
        (self.source/"owner.lock").touch()
        with sqlite3.connect(self.source/"registry.sqlite") as r:
            r.executescript("""
                create table metadata(key,value);
                insert into metadata values('server_id','original');
                create table accounts(id,storage_mode,profile_path,removed_at);
                create table account_settings(keys_file);
                create table access_tokens(revoked);
                insert into access_tokens values(0);
            """)
            r.execute("insert into accounts values('one','managed',?,null)",(str(profile),))
        self.control=home/"agent/control.sqlite"
        with sqlite3.connect(self.control) as c:
            c.executescript("""
                create table events(sequence);
                insert into events values(7),(8);
                create table outbox(state);
                create table operations(state);
                create table media_jobs(state);
            """)

    def copy(self):
        return prepare(self.new,self.source,self.binding,lambda path:path.write_bytes(b"backup"))

    def test_cutover_and_original_intact(self):
        before=inventory(self.source)
        backup=self.copy()
        self.assertEqual(before,inventory(self.source))
        self.assertEqual(before,inventory(backup/"original"))
        with sqlite3.connect(self.target/"registry.sqlite") as r:
            self.assertEqual(r.execute("select revoked from access_tokens").fetchone(),(1,))
            self.assertEqual(r.execute("select profile_path from accounts").fetchone(),
                             (str(self.target/"accounts/one/profile"),))
        self.assertFalse((self.target/"api-token").exists())
        self.assertEqual((self.target/"legacy-root").read_text(),str(self.source))
        with self.assertRaises(ValueError): self.copy()

    def test_refuse_owner_conflict_or_bad_identity(self):
        with stopped(self.source):
            with self.assertRaises(BlockingIOError): self.copy()
        self.binding["username"]="other"
        with self.assertRaisesRegex(ValueError,"identity"): self.copy()
        self.assertFalse(self.target.exists())

    def test_refuse_gap_pending_links(self):
        self.binding["cursor"]=1
        with self.assertRaisesRegex(ValueError,"event gap"): self.copy()
        with sqlite3.connect(self.control) as db:
            db.execute("insert into outbox values('unknown')")
        with self.assertRaisesRegex(ValueError,"unresolved"): self.copy()
        (self.source/"other").symlink_to(self.new)
        with self.assertRaisesRegex(ValueError,"links"): self.copy()
        self.assertFalse(self.target.exists())


if __name__=="__main__":
    unittest.main()
