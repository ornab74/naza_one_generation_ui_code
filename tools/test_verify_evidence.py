import base64
import hashlib
import json
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

from verify_evidence import verify, GENESIS


class EvidenceVerificationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.video = b"synthetic test video bytes"
        subprocess.run(["openssl", "ecparam", "-name", "prime256v1",
                        "-genkey", "-noout", "-out", str(self.root / "key")],
                       check=True, capture_output=True)
        self.public = subprocess.check_output(
            ["openssl", "pkey", "-in", str(self.root / "key"), "-pubout", "-outform", "DER"])
        self.fields = ["NAZA-EVIDENCE-v1", 1, GENESIS, "seal", "test", "0",
                       "rear", "session", "2026-12-25T00:00:00Z",
                       "2026-12-25T00:01:00Z", 1280, 720, 25, "video/hevc",
                       0, len(self.video), hashlib.sha256(self.video).hexdigest(), ""]
        payload = json.dumps(self.fields, separators=(",", ":")).encode()
        (self.root / "payload").write_bytes(payload)
        signature = subprocess.check_output(
            ["openssl", "dgst", "-sha256", "-sign", str(self.root / "key"),
             str(self.root / "payload")])
        self.head = hashlib.sha256(payload).hexdigest()
        self.envelope = json.dumps({"payload": base64.b64encode(payload).decode(),
                                    "sha256": self.head,
                                    "signature": base64.b64encode(signature).decode()})

    def archive(self, video=None, entry=True, envelope=None):
        target = self.root / "evidence.zip"
        with zipfile.ZipFile(target, "w") as z:
            z.writestr("public-key.der", self.public)
            z.writestr("checkpoint.json", json.dumps({
                "sequence": 1, "sha256": self.head, "recordingId": "test",
                "publicKeySha256": hashlib.sha256(self.public).hexdigest(),
            }))
            if entry:
                z.writestr("ledger/00000000000000000001.json",
                           self.envelope if envelope is None else envelope)
            z.writestr("video/test.mp4", self.video if video is None else video)
        return target

    def test_valid_signature_and_digest(self):
        self.assertEqual(verify(self.archive())["recordingId"], "test")

    def test_changed_video(self):
        with self.assertRaises(ValueError):
            verify(self.archive(video=b"x" * len(self.video)))

    def test_missing_chain(self):
        with self.assertRaises(ValueError):
            verify(self.archive(entry=False))

    def test_bad_signature(self):
        bad = json.loads(self.envelope)
        bad["signature"] = base64.b64encode(b"forged").decode()
        with self.assertRaises(ValueError):
            verify(self.archive(envelope=json.dumps(bad)))

    def test_wrong_external_checkpoint(self):
        with self.assertRaises(ValueError):
            verify(self.archive(), expected_head="f" * 64)


if __name__ == "__main__":
    unittest.main()
