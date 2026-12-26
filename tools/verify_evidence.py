#!/usr/bin/env python3
"""Verify a Naza Cam evidence ZIP offline; never extract archive-controlled paths."""
import argparse
import base64
import hashlib
import json
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path


GENESIS = "0" * 64


def require(condition, message):
    if not condition:
        raise ValueError(message)


def small(archive, name, limit=65536):
    info = archive.getinfo(name)
    require(info.file_size <= limit, "Oversized metadata: " + name)
    return archive.read(info)


def verify(filename, expected_fingerprint=None, expected_head=None):
    with zipfile.ZipFile(filename) as archive, tempfile.TemporaryDirectory() as tmp:
        names = archive.namelist()
        require(len(names) == len(set(names)), "Duplicate archive names")
        folder = Path(tmp)
        der = small(archive, "public-key.der", 4096)
        fingerprint = hashlib.sha256(der).hexdigest()
        if expected_fingerprint is not None:
            require(fingerprint == expected_fingerprint.lower(), "Unexpected signing key")
        (folder / "public.der").write_bytes(der)
        subprocess.run(
            ["openssl", "pkey", "-pubin", "-inform", "DER",
             "-in", str(folder / "public.der"), "-out", str(folder / "public.pem")],
            check=True, capture_output=True,
        )
        checkpoint = json.loads(small(archive, "checkpoint.json"))
        require(checkpoint["publicKeySha256"] == fingerprint, "Checkpoint key mismatch")
        entries = sorted(n for n in names if re.fullmatch(r"ledger/[0-9]{20}\.json", n))
        require(entries, "No signed ledger")
        previous = GENESIS
        sealed = {}
        deletions = set()
        for index, name in enumerate(entries, 1):
            require(name == f"ledger/{index:020d}.json", "Ledger sequence gap")
            envelope = json.loads(small(archive, name))
            payload = base64.b64decode(envelope["payload"], validate=True)
            signature = base64.b64decode(envelope["signature"], validate=True)
            digest = hashlib.sha256(payload).hexdigest()
            require(digest == envelope["sha256"], "Ledger hash mismatch")
            (folder / "payload").write_bytes(payload)
            (folder / "signature").write_bytes(signature)
            try:
                subprocess.run(
                    ["openssl", "dgst", "-sha256", "-verify", str(folder / "public.pem"),
                     "-signature", str(folder / "signature"), str(folder / "payload")],
                    check=True, capture_output=True,
                )
            except subprocess.CalledProcessError as exc:
                raise ValueError("Evidence signature invalid at entry " + str(index)) from exc
            fields = json.loads(payload)
            require(isinstance(fields, list) and len(fields) == 18 and
                    fields[:3] == ["NAZA-EVIDENCE-v1", index, previous],
                    "Ledger payload or predecessor mismatch")
            event, recording = fields[3:5]
            require(isinstance(recording, str) and re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", recording),
                    "Invalid recording identity")
            if event == "seal":
                require(recording not in sealed, "Duplicate seal")
                require(isinstance(fields[15], int) and fields[15] > 0 and
                        isinstance(fields[16], str) and re.fullmatch(r"[0-9a-f]{64}", fields[16]),
                        "Invalid video digest or size")
                sealed[recording] = fields
            elif event == "delete-authorized":
                require(recording in sealed, "Deletion without seal")
                require(fields[4:17] == sealed[recording][4:17], "Deletion metadata mismatch")
                deletions.add(recording)
            else:
                raise ValueError("Unknown evidence event")
            previous = digest
        require(checkpoint["sequence"] == len(entries) and checkpoint["sha256"] == previous,
                "Ledger/checkpoint mismatch")
        if expected_head is not None:
            require(previous == expected_head.lower(), "Unexpected ledger checkpoint")
        recording = checkpoint["recordingId"]
        require(recording in sealed, "Selected clip has no signed seal")
        video = archive.getinfo("video/" + recording + ".mp4")
        fields = sealed[recording]
        require(video.file_size == fields[15], "Video size mismatch")
        digest = hashlib.sha256()
        with archive.open(video) as stream:
            while True:
                block = stream.read(1024 * 1024)
                if not block:
                    break
                digest.update(block)
        require(digest.hexdigest() == fields[16], "Video SHA-256 mismatch")
        return {
            "recordingId": recording,
            "cameraId": fields[5],
            "cameraRole": fields[6],
            "videoSha256": fields[16],
            "publicKeySha256": fingerprint,
            "ledgerSequence": len(entries),
            "ledgerHead": previous,
            "authorizedDeletions": len(deletions),
            "identityPinned": expected_fingerprint is not None,
            "checkpointPinned": expected_head is not None,
        }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive")
    parser.add_argument("--expected-fingerprint")
    parser.add_argument("--expected-head")
    args = parser.parse_args()
    try:
        result = verify(args.archive, args.expected_fingerprint, args.expected_head)
    except Exception as exc:
        parser.exit(1, "FAILED: " + str(exc) + "\n")
    print(json.dumps(result, indent=2))
    print("PASS: MP4 digest, signed metadata and included chain agree.")
    if not result["identityPinned"] or not result["checkpointPinned"]:
        print("CAUTION: an unpinned key or checkpoint does not prove device identity or absence of rollback.")


if __name__ == "__main__":
    main()
