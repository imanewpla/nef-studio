from __future__ import annotations

import atexit
import io
import shutil
import sys
import tempfile
import uuid
import zipfile
from pathlib import Path
from typing import Any
from urllib.parse import quote

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse, HTMLResponse, Response, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from app.converter import (
    SUPPORTED_EXTENSIONS,
    ConvertOptions,
    convert_raw_to_jpeg,
    extract_fast_raw_preview,
    has_exiftool,
)

if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
    BASE_DIR = Path(sys._MEIPASS)
else:
    BASE_DIR = Path(__file__).resolve().parent.parent
STATIC_DIR = BASE_DIR / "static"

WORK_DIR = Path(tempfile.mkdtemp(prefix="nikon_raw_converter_"))
atexit.register(lambda: shutil.rmtree(WORK_DIR, ignore_errors=True))

# Store converted item metadata by ID
ITEMS: dict[str, dict[str, Any]] = {}
MAX_STORED_ITEMS = 80

app = FastAPI(title="NEF Studio — 全品牌相机 RAW 转 JPEG 超级美颜工作室", version="2.2.0")
app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")


def _cleanup_old_items() -> None:
    while len(ITEMS) > MAX_STORED_ITEMS:
        oldest_id = next(iter(ITEMS))
        item = ITEMS.pop(oldest_id, None)
        if item:
            p = Path(item["jpg_path"])
            if p.exists():
                p.unlink(missing_ok=True)


@app.get("/", response_class=HTMLResponse)
async def index() -> FileResponse:
    return FileResponse(STATIC_DIR / "index.html")


@app.get("/api/health")
async def health() -> dict[str, Any]:
    return {
        "status": "ok",
        "exiftool_available": has_exiftool(),
        "supported_extensions": sorted(SUPPORTED_EXTENSIONS),
    }


@app.post("/api/convert")
async def convert_endpoint(
    file: UploadFile = File(...),
    quality: int = Form(92),
    resize_mode: str = Form("original"),
    max_long_edge: int | None = Form(None),
    scale_percent: int | None = Form(None),
    width: int | None = Form(None),
    height: int | None = Form(None),
    keep_exif: bool = Form(True),
    strip_gps: bool = Form(False),
    wb_mode: str = Form("camera"),
    beauty_level: int = Form(0),
    skin_tone: str = Form("clear"),
    eye_bright: int = Form(0),
    slim_face: int = Form(0),
    big_eyes: int = Form(0),
    chin_reshape: int = Form(0),
    slim_nose: int = Form(0),
) -> dict[str, Any]:
    orig_name = file.filename or "photo.NEF"
    ext = Path(orig_name).suffix.lower()
    if ext not in SUPPORTED_EXTENSIONS:
        raise HTTPException(
            status_code=400,
            detail=f"不支持的 RAW 格式（支持 NEF/CR2/CR3/ARW/RAF/ORF/RW2/DNG/PEF 等），当前文件为 {orig_name}",
        )

    item_id = uuid.uuid4().hex[:12]
    src_path = WORK_DIR / f"{item_id}{ext}"
    dst_path = WORK_DIR / f"{item_id}.jpg"
    out_filename = f"{Path(orig_name).stem}.jpg"

    try:
        with src_path.open("wb") as buffer:
            shutil.copyfileobj(file.file, buffer)

        opts = ConvertOptions(
            quality=quality,
            resize_mode=resize_mode,
            max_long_edge=max_long_edge,
            scale_percent=scale_percent,
            width=width,
            height=height,
            keep_exif=keep_exif,
            strip_gps=strip_gps,
            wb_mode=wb_mode,
            beauty_level=beauty_level,
            skin_tone=skin_tone,
            eye_bright=eye_bright,
            slim_face=slim_face,
            big_eyes=big_eyes,
            chin_reshape=chin_reshape,
            slim_nose=slim_nose,
        )
        result = convert_raw_to_jpeg(src_path, dst_path, opts)
    except ValueError as exc:
        dst_path.unlink(missing_ok=True)
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception as exc:
        dst_path.unlink(missing_ok=True)
        raise HTTPException(status_code=500, detail=f"转换失败：{exc}") from exc
    finally:
        src_path.unlink(missing_ok=True)
        await file.close()

    ITEMS[item_id] = {
        "id": item_id,
        "jpg_path": str(dst_path),
        "output_filename": out_filename,
        "original_filename": orig_name,
    }
    _cleanup_old_items()

    return {
        "id": item_id,
        "filename": orig_name,
        "output_filename": out_filename,
        "preview_url": f"/api/preview/{item_id}",
        "download_url": f"/api/download/{item_id}",
        **result,
    }


@app.post("/api/preview-raw")
async def preview_raw_endpoint(
    file: UploadFile = File(...),
    max_edge: int = Form(480),
) -> Response:
    orig_name = file.filename or "photo.NEF"
    ext = Path(orig_name).suffix.lower()
    if ext not in SUPPORTED_EXTENSIONS:
        raise HTTPException(status_code=400, detail=f"不支持的 RAW 预览格式，当前为 {orig_name}")

    tmp_path = WORK_DIR / f"thumb_{uuid.uuid4().hex[:12]}{ext}"
    try:
        with tmp_path.open("wb") as buffer:
            shutil.copyfileobj(file.file, buffer)
        jpeg_bytes = extract_fast_raw_preview(tmp_path, max_edge=max_edge)
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"快速预览失败：{exc}") from exc
    finally:
        tmp_path.unlink(missing_ok=True)
        await file.close()

    return Response(content=jpeg_bytes, media_type="image/jpeg")


@app.get("/api/preview/{item_id}")
async def preview_item(item_id: str) -> FileResponse:
    item = ITEMS.get(item_id)
    if not item or not Path(item["jpg_path"]).exists():
        raise HTTPException(status_code=404, detail="图片不存在或已过期")
    return FileResponse(item["jpg_path"], media_type="image/jpeg")


@app.get("/api/download/{item_id}")
async def download_item(item_id: str) -> FileResponse:
    item = ITEMS.get(item_id)
    if not item or not Path(item["jpg_path"]).exists():
        raise HTTPException(status_code=404, detail="图片不存在或已过期")
    encoded = quote(item["output_filename"])
    return FileResponse(
        item["jpg_path"],
        media_type="image/jpeg",
        headers={
            "Content-Disposition": f"attachment; filename=\"photo.jpg\"; filename*=UTF-8''{encoded}"
        },
    )


class ZipRequest(BaseModel):
    ids: list[str]


@app.post("/api/download-zip")
async def download_zip(req: ZipRequest) -> StreamingResponse:
    valid_items = [
        ITEMS[i]
        for i in req.ids
        if i in ITEMS and Path(ITEMS[i]["jpg_path"]).exists()
    ]
    if not valid_items:
        raise HTTPException(status_code=404, detail="没有可打包下载的已转换图片")

    buf = io.BytesIO()
    used_names: dict[str, int] = {}
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_STORED) as zf:
        for item in valid_items:
            name = item["output_filename"]
            if name in used_names:
                used_names[name] += 1
                stem = Path(name).stem
                arcname = f"{stem}_{used_names[name]}.jpg"
            else:
                used_names[name] = 0
                arcname = name
            zf.write(item["jpg_path"], arcname=arcname)
    buf.seek(0)

    return StreamingResponse(
        buf,
        media_type="application/zip",
        headers={
            "Content-Disposition": 'attachment; filename="nikon_converted_jpegs.zip"'
        },
    )


@app.delete("/api/item/{item_id}")
async def delete_item(item_id: str) -> dict[str, str]:
    item = ITEMS.pop(item_id, None)
    if item:
        Path(item["jpg_path"]).unlink(missing_ok=True)
    return {"status": "deleted"}
