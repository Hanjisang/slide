from __future__ import annotations

import io
import json
import os
import re
import stat
from pathlib import Path
from typing import Any

from fastapi import FastAPI, HTTPException
from fastapi.responses import Response

from .adapters import ADAPTERS, GO_PARSER, VENDOR_GO_PARSER, detect_format, find_adapter

app = FastAPI(title="Medical Slide Worker", version="0.2.0")

cache_dir = Path(os.getenv("SLIDE_CACHE_DIR", "/data/slides")).absolute()
cache_dir.mkdir(parents=True, exist_ok=True)
if cache_dir.is_symlink():
    raise RuntimeError("SLIDE_CACHE_DIR_MUST_NOT_BE_SYMLINK")

SOURCE_NAME = re.compile(r"^source\.([a-z0-9]{1,20})$")


class LocalFileError(RuntimeError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def _require_standard_source(slide_dir: Path) -> Path:
    try:
        candidates = [entry for entry in slide_dir.iterdir() if SOURCE_NAME.fullmatch(entry.name)]
    except OSError as exc:
        raise LocalFileError("LOCAL_FILE_PREPARE_FAILED", f"cannot list slide cache directory: {exc}") from exc
    if not candidates:
        raise LocalFileError("LOCAL_FILE_MISSING", "manifest.json and standard source file do not exist")
    if len(candidates) != 1:
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "manifest.json is missing and multiple standard source files exist")

    source = candidates[0]
    try:
        source_stat = source.lstat()
    except OSError as exc:
        raise LocalFileError("LOCAL_FILE_PREPARE_FAILED", f"cannot inspect {source.name}: {exc}") from exc
    if stat.S_ISLNK(source_stat.st_mode) or not stat.S_ISREG(source_stat.st_mode):
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", f"{source.name} is not a regular file")
    if source_stat.st_size <= 0:
        raise LocalFileError("LOCAL_FILE_SIZE_MISMATCH", f"{source.name} is empty")
    if source.resolve().parent != slide_dir.resolve():
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "source file escapes slide cache directory")
    return source


def require_local(slide_id: int) -> Path:
    if slide_id <= 0:
        raise LocalFileError("LOCAL_FILE_MISSING", "invalid slide id")
    slide_dir = cache_dir / str(slide_id)
    if not slide_dir.exists():
        raise LocalFileError("LOCAL_FILE_MISSING", "slide cache directory does not exist")
    if slide_dir.is_symlink() or not slide_dir.is_dir():
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "slide cache directory is not a regular directory")

    manifest_path = slide_dir / "manifest.json"
    try:
        manifest_stat = manifest_path.lstat()
    except FileNotFoundError:
        return _require_standard_source(slide_dir)
    if stat.S_ISLNK(manifest_stat.st_mode) or not stat.S_ISREG(manifest_stat.st_mode):
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "manifest.json is not a regular file")
    try:
        manifest: dict[str, Any] = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, ValueError, TypeError) as exc:
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", f"invalid manifest.json: {exc}") from exc

    source_file = manifest.get("sourceFile")
    extension = manifest.get("extension")
    if manifest.get("slideId") != slide_id or not isinstance(source_file, str) or not isinstance(extension, str):
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "manifest fields are invalid")
    match = SOURCE_NAME.fullmatch(source_file)
    if not match or match.group(1) != extension.lower() or Path(source_file).name != source_file:
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "manifest sourceFile is not a standard source file")

    source = slide_dir / source_file
    try:
        source_stat = source.lstat()
    except FileNotFoundError as exc:
        raise LocalFileError("LOCAL_FILE_MISSING", f"{source_file} does not exist") from exc
    if stat.S_ISLNK(source_stat.st_mode) or not stat.S_ISREG(source_stat.st_mode):
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", f"{source_file} is not a regular file")
    expected_size = manifest.get("size")
    if not isinstance(expected_size, int) or expected_size <= 0 or source_stat.st_size != expected_size:
        raise LocalFileError(
            "LOCAL_FILE_SIZE_MISMATCH",
            f"manifest size {expected_size}, local size {source_stat.st_size}",
        )
    if source.resolve().parent != slide_dir.resolve():
        raise LocalFileError("LOCAL_FILE_NOT_REGULAR", "source file escapes slide cache directory")
    return source


def local_failure(exc: LocalFileError) -> dict[str, Any]:
    return {"status": "FAILED", "errorCode": exc.code, "error": str(exc)}


@app.get("/health")
def health():
    return {
        "status": "UP",
        "adapterCount": len(ADAPTERS),
        "goParser": GO_PARSER.health(),
        "vendorGoParser": VENDOR_GO_PARSER.health(),
    }


@app.get("/api/adapters")
def adapters():
    return [adapter.capability() for adapter in ADAPTERS]


@app.post("/api/slides/{slide_id}/analyze")
def analyze(slide_id: int):
    try:
        path = require_local(slide_id)
    except LocalFileError as exc:
        return local_failure(exc)
    adapter = find_adapter(str(path))
    if adapter is None:
        return {
            "status": "FAILED",
            "errorCode": "PARSER_UNSUPPORTED_FORMAT",
            "format": detect_format(str(path)),
            "sdkStatus": "SDK_REQUIRED",
            "error": "unsupported slide format",
        }
    if not adapter.is_operational():
        return {
            "status": "FAILED",
            "errorCode": "PARSER_INIT_FAILED",
            "format": detect_format(str(path)),
            "adapterType": adapter.name,
            "sdkStatus": adapter.sdk_status,
            "error": "parser or vendor SDK is unavailable",
        }
    try:
        metadata = adapter.get_metadata(str(path))
        if metadata.get("status") != "READY":
            metadata.setdefault("status", "FAILED")
            metadata.setdefault("errorCode", "PARSER_METADATA_FAILED")
            metadata.setdefault("error", "parser did not return READY")
            return metadata
        return {"status": "READY", "format": detect_format(str(path)), **metadata}
    except Exception as exc:
        message = str(exc)
        error_code = next((code for code in ("PARSER_INIT_FAILED", "PARSER_METADATA_FAILED")
                           if message.startswith(code + ":")), "PARSER_METADATA_FAILED")
        return {
            "status": "FAILED",
            "errorCode": error_code,
            "format": detect_format(str(path)),
            "adapterType": adapter.name,
            "sdkStatus": adapter.sdk_status,
            "error": message,
        }


def local_http_error(exc: LocalFileError) -> HTTPException:
    return HTTPException(status_code=404 if exc.code == "LOCAL_FILE_MISSING" else 422,
                         detail={"errorCode": exc.code, "error": str(exc)})


@app.get("/api/slides/{slide_id}/tiles/{level}/{x}/{y}")
def tile(slide_id: int, level: int, x: int, y: int, tile_size: int = 256):
    try:
        path = require_local(slide_id)
    except LocalFileError as exc:
        raise local_http_error(exc) from exc
    adapter = find_adapter(str(path))
    if adapter is None:
        raise HTTPException(status_code=415, detail={"errorCode": "PARSER_UNSUPPORTED_FORMAT"})
    if not adapter.is_operational():
        raise HTTPException(status_code=422, detail={"errorCode": "PARSER_INIT_FAILED"})
    try:
        image = adapter.get_tile(str(path), level, x, y, tile_size)
        output = io.BytesIO()
        image.save(output, format="JPEG", quality=88)
        return Response(output.getvalue(), media_type="image/jpeg", headers={"Cache-Control": "public, max-age=86400"})
    except ValueError as exc:
        raise HTTPException(status_code=400, detail={"errorCode": "PARSER_FAILED", "error": str(exc)}) from exc


@app.get("/api/slides/{slide_id}/thumbnail")
def thumbnail(slide_id: int):
    try:
        path = require_local(slide_id)
    except LocalFileError as exc:
        raise local_http_error(exc) from exc
    adapter = find_adapter(str(path))
    if adapter is None:
        raise HTTPException(status_code=415, detail={"errorCode": "PARSER_UNSUPPORTED_FORMAT"})
    if not adapter.is_operational():
        raise HTTPException(status_code=422, detail={"errorCode": "PARSER_INIT_FAILED"})
    image = adapter.get_thumbnail(str(path))
    output = io.BytesIO()
    image.save(output, format="JPEG", quality=88)
    return Response(output.getvalue(), media_type="image/jpeg", headers={"Cache-Control": "public, max-age=86400"})
