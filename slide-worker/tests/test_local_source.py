import json
from pathlib import Path

import pytest

from app import main


def prepare(tmp_path: Path, slide_id: int = 42) -> Path:
    slide_dir = tmp_path / str(slide_id)
    slide_dir.mkdir()
    source = slide_dir / "source.kfb"
    source.write_bytes(b"complete-slide")
    (slide_dir / "source.kfb.part").write_bytes(b"partial")
    (slide_dir / "manifest.json").write_text(json.dumps({
        "slideId": slide_id,
        "sourceFile": "source.kfb",
        "extension": "kfb",
        "size": source.stat().st_size,
        "md5": "unused-by-worker",
    }), encoding="utf-8")
    return source


def test_manifest_selects_only_standard_source(monkeypatch, tmp_path):
    monkeypatch.setattr(main, "cache_dir", tmp_path)
    source = prepare(tmp_path)
    assert main.require_local(42) == source


def test_standard_source_without_manifest_is_resolved(monkeypatch, tmp_path):
    monkeypatch.setattr(main, "cache_dir", tmp_path)
    slide_dir = tmp_path / "42"
    slide_dir.mkdir()
    source = slide_dir / "source.kfb"
    source.write_bytes(b"complete-slide")

    assert main.require_local(42) == source


def test_multiple_standard_sources_without_manifest_are_rejected(monkeypatch, tmp_path):
    monkeypatch.setattr(main, "cache_dir", tmp_path)
    slide_dir = tmp_path / "42"
    slide_dir.mkdir()
    (slide_dir / "source.kfb").write_bytes(b"first")
    (slide_dir / "source.svs").write_bytes(b"second")

    with pytest.raises(main.LocalFileError) as raised:
        main.require_local(42)
    assert raised.value.code == "LOCAL_FILE_NOT_REGULAR"


def test_part_file_without_manifest_is_not_a_slide(monkeypatch, tmp_path):
    monkeypatch.setattr(main, "cache_dir", tmp_path)
    slide_dir = tmp_path / "42"
    slide_dir.mkdir()
    (slide_dir / "source.kfb.part").write_bytes(b"partial")
    with pytest.raises(main.LocalFileError) as raised:
        main.require_local(42)
    assert raised.value.code == "LOCAL_FILE_MISSING"
