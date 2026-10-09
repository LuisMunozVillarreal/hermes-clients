from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from call_log_receiver.main import ConfigError, build_app, main

TOKEN = "synthetic-archive-cli-token-00000000"


@pytest.mark.parametrize("use_env", [True, False])
def test_cli_enables_isolated_archive(monkeypatch, tmp_path, use_env):
    cert, key = tmp_path / "cert", tmp_path / "key"
    cert.write_text("fixture")
    key.write_text("fixture")
    key.chmod(0o600)
    archive = tmp_path / "sandbox" / "archive.db"
    monkeypatch.setenv("CALL_LOG_INGEST_TOKEN", TOKEN)
    monkeypatch.setenv("CALL_LOG_INGEST_OUTPUT", str(tmp_path / "legacy" / "latest.json"))
    monkeypatch.setenv("CALL_LOG_INGEST_BIND", "10.0.0.2")
    monkeypatch.setenv("CALL_LOG_INGEST_TLS_CERT", str(cert))
    monkeypatch.setenv("CALL_LOG_INGEST_TLS_KEY", str(key))
    apps = []
    monkeypatch.setattr("call_log_receiver.main.uvicorn.run", lambda app, **kwargs: apps.append(app))
    if use_env:
        monkeypatch.setenv("BRIDGE_ARCHIVE_PATH", str(archive))
        monkeypatch.setenv("BRIDGE_ENVIRONMENT", "sandbox")
        args = []
    else:
        args = ["--archive", str(archive), "--environment", "sandbox"]
    main(args)
    client = TestClient(apps[0])
    headers = {"Authorization": f"Bearer {TOKEN}", "X-Bridge-Environment": "sandbox"}
    assert client.get("/v2/archive", headers=headers).json()["environment"] == "sandbox"
    headers["X-Bridge-Environment"] = "production"
    assert client.get("/v2/archive", headers=headers).status_code == 403
    assert archive.is_file()


def test_archive_cannot_share_legacy_snapshot_path(tmp_path):
    path = tmp_path / "private" / "data"
    with pytest.raises(ConfigError, match="separate"):
        build_app(TOKEN, path, archive_path=path)
    assert not path.exists()
