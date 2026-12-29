"""Archive tests use only temporary databases, never configured service storage."""
import hashlib
import json
import secrets
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import pytest
from fastapi.testclient import TestClient
from call_log_receiver.main import build_app


def record(source_id="phone:sms:1", body="draft", state="draft"):
    content = json.dumps({"category": "sms", "timestamp": 1000, "address": None,
                         "label": None, "body": body, "state": state,
                         "direction": "unsent" if state == "draft" else "outgoing", "read": False, "delivery_status": -1},
                        separators=(",", ":"), sort_keys=True)
    return {"source_id": source_id, "revision": hashlib.sha256(content.encode()).hexdigest(),
            "content": content, "expected_revision": None}


def client_for(tmp_path, environment="sandbox"):
    token = secrets.token_urlsafe(32)
    app = build_app(token, archive_path=tmp_path / "archive.sqlite",
                    environment=environment)
    client = TestClient(app)
    client.headers.update({"Authorization": f"Bearer {token}", "X-Bridge-Environment": environment})
    return client


def test_archive_identity_cross_language_digest(tmp_path):
    client = client_for(tmp_path)
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        db.execute("INSERT INTO records VALUES (?, ?, '{}', 'sms', '', 0)", ("phone:sms:1", "a" * 64))
    identity = client.get("/archive").json()
    assert identity["records_digest"] == "3b568d577a31630fbbd9137e95541c821850933346df9aa76b6106dbd8d53826"
    assert identity["ambiguous_count"] == 0


def test_latest_for_device_skips_summary(tmp_path, monkeypatch):
    client = client_for(tmp_path)
    identity = client.get("/archive").json()
    headers = {"X-Bridge-Device": "Phone_1.x-y"}
    monkeypatch.setattr("call_log_receiver.archive.Archive.records_summary",
                        lambda self: pytest.fail("device lookup scanned the archive"))
    assert client.get("/archive", headers=headers).json() == {
        "archive_id": identity["archive_id"], "environment": "sandbox", "max_batch": 128,
        "latest": {"calls": None, "sms": None},
    }
    client.headers.pop("Authorization")
    assert client.get("/archive", headers=headers).status_code == 401


def test_latest_indexes_existing_records_by_device_and_numeric_id(tmp_path):
    path = tmp_path / "archive.sqlite"
    with closing(sqlite3.connect(path)) as db, db:
        db.execute("""CREATE TABLE records (source_id TEXT PRIMARY KEY, revision TEXT NOT NULL,
                   content TEXT NOT NULL, category TEXT NOT NULL, hint TEXT NOT NULL,
                   ambiguity INTEGER NOT NULL DEFAULT 0)""")
        for source, category, timestamp in [
            ("A_b:calls:99:999", "calls", 999), ("A_b:calls:10:1000", "calls", 1000),
            ("A_b:calls:9:1000", "calls", 1000), ("A_b:sms:100", "sms", 1234),
            ("A_b:sms:99", "sms", 1234), ("A_b:sms:200", "sms", 1233),
            ("A_b2:sms:1", "sms", 9999), ("a_b:sms:2", "sms", 9999),
            ("Axb:calls:3:9999", "calls", 9999), ("A_b:sms:4", "calls", 9999),
            ("A_b:calls:5", "calls", 9999), ("A_b:sms:6x", "sms", 9999),
        ]:
            db.execute("INSERT INTO records VALUES (?, '', ?, ?, '', 0)",
                       (source, json.dumps({"timestamp": timestamp}), category))
    client = client_for(tmp_path)
    assert client.get("/archive", headers={"X-Bridge-Device": "A_b"}).json()["latest"] == {
        "calls": {"timestamp": 1000, "id": 10}, "sms": {"timestamp": 1234, "id": 100},
    }


@pytest.mark.parametrize("device", ["", "a:b", "a b", "a%"])
def test_latest_rejects_invalid_device(tmp_path, device):
    client = client_for(tmp_path)
    assert client.get("/archive", headers={"X-Bridge-Device": device}).status_code == 422


def test_latest_tracks_updated_sms_with_indexed_seeks(tmp_path):
    from call_log_receiver.archive import _LATEST

    client = client_for(tmp_path)
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db:
        plan = db.execute("EXPLAIN QUERY PLAN " + _LATEST, ("phone", "sms")).fetchall()
        assert len(plan) == 1 and "SEARCH records" in plan[0][3] and "record_latest" in plan[0][3], plan
    item = record("phone:sms:42")
    assert send(client, [item, record("phone:sms:9")]).status_code == 200
    headers = {"X-Bridge-Device": "phone"}
    assert client.get("/archive", headers=headers).json()["latest"] == {
        "calls": None, "sms": {"timestamp": 1000, "id": 42},
    }
    item["expected_revision"] = item["revision"]
    item["content"] = json.dumps(dict(json.loads(item["content"]), timestamp=999))
    item["revision"] = hashlib.sha256(item["content"].encode()).hexdigest()
    assert send(client, [item], "edit").status_code == 200
    assert client.get("/archive", headers=headers).json()["latest"]["sms"] == {"timestamp": 1000, "id": 9}


def test_durable_ack_replays_without_duplicate(tmp_path):
    client = client_for(tmp_path)
    identity = client.get("/archive").json()
    assert set(identity) == {"archive_id", "environment", "max_batch", "records_digest", "ambiguous_count"}
    assert identity["records_digest"] == hashlib.sha256(b"").hexdigest()
    assert identity["ambiguous_count"] == 0
    assert identity["max_batch"] == 128
    assert identity["environment"] == "sandbox"
    payload = {"archive_id": identity["archive_id"], "batch_id": "attempt-1:batch-1", "records": [record()]}
    first = client.post("/batches", json=payload)
    assert first.status_code == 200
    assert first.json()["accepted"][0]["revision"] == record()["revision"]
    assert client.post("/batches", json=payload).json() == first.json()
    manifest = client.post("/reconcile", json={"archive_id": identity["archive_id"],
        "records": [{"source_id": record()["source_id"], "revision": record()["revision"]}]}).json()
    assert manifest["records"][0]["present"] is True


@pytest.mark.parametrize("method,path", [
    ("GET", "/v1/health"), ("POST", "/v1/phone-data"), ("POST", "/v1/call-summaries"),
    ("GET", "/v2/archive"), ("POST", "/v2/reconcile"), ("POST", "/v2/batches"),
])
def test_removed_routes_are_not_registered(tmp_path, method, path):
    client = client_for(tmp_path)
    assert client.request(method, path).status_code == 404
    client.headers.clear()
    assert client.request(method, path).status_code == 404

def test_ambiguous_changed_ids_are_preserved_and_flagged(tmp_path):
    client = client_for(tmp_path)
    archive_id = client.get("/archive").json()["archive_id"]
    first = record("phone:sms:1")
    second = record("phone:sms:9", state="sent")
    for i, item in enumerate([second, first]):
        response = client.post("/batches", json={"archive_id": archive_id, "batch_id": str(i), "records": [item]})
        assert response.status_code == 200
    manifest = client.post("/reconcile", json={"archive_id": archive_id,
        "records": [{"source_id": r["source_id"], "revision": r["revision"]} for r in [first, second]]}).json()
    identity = client.get("/archive").json()
    expected = f"phone:sms:1\t{first['revision']}\nphone:sms:9\t{second['revision']}\n"
    assert identity["records_digest"] == hashlib.sha256(expected.encode()).hexdigest()
    assert identity["ambiguous_count"] == 2
    assert len(manifest["records"]) == 2
    assert all(r["present"] and r["ambiguous"] for r in manifest["records"])

def test_batch_reports_ambiguity_for_every_affected_record(tmp_path):
    client = client_for(tmp_path)
    response = send(client, [record("one"), record("two")]).json()
    assert all(r["ambiguous"] for r in response["accepted"])


def test_changed_id_draft_with_changed_time_is_uncertain_not_merged(tmp_path):
    client = client_for(tmp_path)
    draft = record("phone:sms:1", body="same message")
    sent = record("phone:sms:91", body="same message", state="sent")
    content = json.loads(sent["content"])
    content["timestamp"] = 9000
    sent["content"] = json.dumps(content)
    sent["revision"] = hashlib.sha256(sent["content"].encode()).hexdigest()
    assert send(client, [draft], "draft").status_code == 200
    response = send(client, [sent], "sent")
    assert response.status_code == 200
    assert response.json()["accepted"][0]["ambiguous"] is True
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        assert db.execute("SELECT COUNT(*) FROM records").fetchone()[0] == 2
        assert all(row[0] for row in db.execute("SELECT ambiguity FROM records"))


def test_supported_reinstall_preserves_multiplicity_and_deleted_phone_archive(tmp_path):
    client = client_for(tmp_path)
    observations = [record(f"stable-phone:sms:{i}", body="identical") for i in range(3)]
    assert send(client, observations, "initial").status_code == 200
    restarted = client_for(tmp_path)  # New credential and process, same logical archive.
    archive_id = restarted.get("/archive").json()["archive_id"]
    manifest = {"archive_id": archive_id, "records": [
        {key: item[key] for key in ("source_id", "revision")} for item in observations]}
    assert all(item["present"] for item in restarted.post("/reconcile", json=manifest).json()["records"])
    assert send(restarted, observations, "reinstalled").status_code == 200
    assert send(restarted, [], "phone-deleted-all").status_code == 200
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        assert db.execute("SELECT COUNT(*) FROM records").fetchone()[0] == 3
    assert all(item["present"] for item in restarted.post("/reconcile", json=manifest).json()["records"])


def test_archive_connections_close_after_transaction(tmp_path):
    from call_log_receiver.archive import Archive
    archive = Archive(tmp_path / "archive.sqlite", "sandbox")
    with archive.connect() as db:
        db.execute("SELECT 1")
    with pytest.raises(sqlite3.ProgrammingError):
        db.execute("SELECT 1")


def test_call_records_and_missing_compare_and_swap(tmp_path):
    client = client_for(tmp_path)
    item = record("phone:calls:1")
    def content(value):
        item["content"] = json.dumps(value)
        item["revision"] = hashlib.sha256(item["content"].encode()).hexdigest()
    call = {"category": "calls", "timestamp": 1, "address": None, "label": None,
            "direction": "missed", "duration": 0}
    content(call)
    assert send(client, [item], "call").status_code == 200
    content(dict(call, body="not a call"))
    assert send(client, [item], "invalid-call").status_code == 422
    item = record("missing")
    item["expected_revision"] = "0" * 64
    assert send(client, [item], "missing").status_code == 409


def send(client, records, batch_id="batch"):
    return client.post("/batches", json={"archive_id": client.get("/archive").json()["archive_id"],
                                          "batch_id": batch_id, "records": records})


def test_reconcile_repairs_old_modifications_and_backup_rollback(tmp_path):
    client = client_for(tmp_path)
    old = record()
    assert send(client, [old]).status_code == 200
    changed = record(body="edited")
    changed["expected_revision"] = old["revision"]
    assert send(client, [changed], "edit").status_code == 200
    # A stale, separately identified request must not undo a newer committed edit.
    assert send(client, [old], "stale").status_code == 409
    # Phone-side empty category preserves archive data.
    assert send(client, [], "empty").status_code == 200
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        assert db.execute("SELECT COUNT(*) FROM records").fetchone()[0] == 1
        db.execute("UPDATE records SET revision=?, content=?", (old["revision"], old["content"]))
    archive_id = client.get("/archive").json()["archive_id"]
    def reconcile():
        return client.post("/reconcile", json={"archive_id": archive_id,
            "records": [{"source_id": changed["source_id"], "revision": changed["revision"]}]}).json()["records"][0]
    assert reconcile()["present"] is False
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        db.execute("DELETE FROM records")
    assert reconcile()["revision"] is None


def test_receipt_survives_restart_and_token_rotation(tmp_path):
    client = client_for(tmp_path)
    first = send(client, [record()]).json()
    restarted = client_for(tmp_path)
    assert send(restarted, [record()]).json() == first
    assert send(restarted, [record(body="changed")]).status_code == 409


def test_concurrent_replays_are_one_transaction(tmp_path):
    client = client_for(tmp_path)
    with ThreadPoolExecutor(max_workers=4) as pool:
        responses = list(pool.map(lambda _: send(client, [record()]).json(), range(12)))
    assert all(r == responses[0] for r in responses)
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        assert db.execute("SELECT COUNT(*) FROM receipts").fetchone()[0] == 1
        assert db.execute("SELECT COUNT(*) FROM records").fetchone()[0] == 1


def test_failed_later_record_rolls_back_whole_batch(tmp_path):
    client = client_for(tmp_path)
    invalid = record("bad")
    invalid["revision"] = "0" * 64
    assert send(client, [record(), invalid]).status_code == 422
    with closing(sqlite3.connect(tmp_path / "archive.sqlite")) as db, db:
        assert db.execute("SELECT COUNT(*) FROM receipts").fetchone()[0] == 0
        assert db.execute("SELECT COUNT(*) FROM records").fetchone()[0] == 0


def test_environment_identity_auth_and_bounds_fail_closed(tmp_path):
    client = client_for(tmp_path)
    assert client.get("/archive", headers={"X-Bridge-Environment": "production"}).status_code == 403
    assert client.post("/batches", content="not json", headers={"Authorization": "Bearer invalid"}).status_code == 401
    assert send(client, [record(str(i)) for i in range(129)]).status_code == 422
    assert client.post("/reconcile", json={"archive_id": "wrong", "records": []}).status_code == 409
    assert client.post("/batches", json={"archive_id": "wrong", "records": [], "batch_id": "a"}).status_code == 409
    with pytest.raises(ValueError, match="environment mismatch"):
        client_for(tmp_path, "production")
    with pytest.raises(ValueError, match="invalid archive environment"):
        client_for(tmp_path, "invalid")


def test_oversized_duplicate_or_inconsistent_records_are_rejected(tmp_path):
    client = client_for(tmp_path)
    assert send(client, [record(), record()]).status_code == 422
    item = record()
    item["content"] = '{"category":"sms"}'
    item["revision"] = hashlib.sha256(item["content"].encode()).hexdigest()
    assert send(client, [item]).status_code == 422
    item = record(state="sent")
    item["content"] = item["content"].replace('"outgoing"', '"unsent"')
    item["revision"] = hashlib.sha256(item["content"].encode()).hexdigest()
    assert send(client, [item]).status_code == 422
