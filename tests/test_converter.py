from __future__ import annotations

import io
import json
import subprocess
import zipfile
from pathlib import Path
from unittest.mock import MagicMock, patch

import numpy as np
import piexif
from fastapi.testclient import TestClient
from PIL import Image

from app.converter import ConvertOptions, _compute_target_size
from app.main import app

client = TestClient(app)


def _create_sample_tiff_with_nikon_exif(path: Path) -> None:
    """Create a TIFF file carrying real Nikon EXIF + GPS tags for end-to-end EXIF verification."""
    arr = np.zeros((400, 600, 3), dtype=np.uint8)
    arr[:, :, 0] = np.linspace(20, 230, 600, dtype=np.uint8)
    arr[:, :, 1] = np.linspace(40, 200, 400, dtype=np.uint8)[:, None]
    arr[:, :, 2] = 120
    img = Image.fromarray(arr, mode="RGB")

    exif_dict = {
        "0th": {
            piexif.ImageIFD.Make: b"NIKON CORPORATION",
            piexif.ImageIFD.Model: b"NIKON Z 8",
            piexif.ImageIFD.Orientation: 6,
        },
        "Exif": {
            piexif.ExifIFD.DateTimeOriginal: b"2026:10:12 18:30:00",
            piexif.ExifIFD.ExposureTime: (1, 250),
            piexif.ExifIFD.FNumber: (18, 10),
            piexif.ExifIFD.ISOSpeedRatings: 100,
            piexif.ExifIFD.FocalLength: (50, 1),
            piexif.ExifIFD.LensModel: b"NIKKOR Z 50mm f/1.8 S",
        },
        "GPS": {
            piexif.GPSIFD.GPSLatitudeRef: b"N",
            piexif.GPSIFD.GPSLatitude: ((35, 1), (41, 1), (22, 1)),
            piexif.GPSIFD.GPSLongitudeRef: b"E",
            piexif.GPSIFD.GPSLongitude: ((139, 1), (41, 1), (30, 1)),
        },
        "1st": {},
    }
    exif_bytes = piexif.dump(exif_dict)
    img.save(str(path), format="TIFF", exif=exif_bytes)


def _mock_rawpy_imread(fake_rgb: np.ndarray):
    mock_raw = MagicMock()
    mock_raw.postprocess.return_value = fake_rgb
    cm = MagicMock()
    cm.__enter__.return_value = mock_raw
    cm.__exit__.return_value = None
    return cm


def test_health_endpoint():
    res = client.get("/api/health")
    assert res.status_code == 200
    data = res.json()
    assert data["status"] == "ok"
    assert ".nef" in data["supported_extensions"]
    assert ".nrw" in data["supported_extensions"]


def test_compute_target_size():
    assert _compute_target_size(6000, 4000, ConvertOptions(resize_mode="original")) == (6000, 4000)
    assert _compute_target_size(6000, 4000, ConvertOptions(resize_mode="long_edge", max_long_edge=3000)) == (3000, 2000)
    assert _compute_target_size(1200, 800, ConvertOptions(resize_mode="long_edge", max_long_edge=3000)) == (1200, 800)
    assert _compute_target_size(6000, 4000, ConvertOptions(resize_mode="percent", scale_percent=50)) == (3000, 2000)
    assert _compute_target_size(6000, 4000, ConvertOptions(resize_mode="custom", width=1500)) == (1500, 1000)
    assert _compute_target_size(6000, 4000, ConvertOptions(resize_mode="custom", height=1000)) == (1500, 1000)


def test_reject_unsupported_format():
    res = client.post(
        "/api/convert",
        files={"file": ("test.png", b"not-a-raw", "image/png")},
    )
    assert res.status_code == 400


def test_convert_preserves_exif_resizes_and_zips(tmp_path: Path):
    sample_nef = tmp_path / "DSC_0001.NEF"
    _create_sample_tiff_with_nikon_exif(sample_nef)
    fake_rgb = np.full((400, 600, 3), 128, dtype=np.uint8)

    with patch("app.converter.rawpy.imread", return_value=_mock_rawpy_imread(fake_rgb)):
        with sample_nef.open("rb") as f:
            res = client.post(
                "/api/convert",
                files={"file": ("DSC_0001.NEF", f, "application/octet-stream")},
                data={
                    "quality": "90",
                    "resize_mode": "long_edge",
                    "max_long_edge": "300",
                    "keep_exif": "true",
                    "strip_gps": "true",
                    "wb_mode": "camera",
                },
            )

    assert res.status_code == 200, res.text
    payload = res.json()
    assert payload["output_filename"] == "DSC_0001.jpg"
    assert payload["original_dimensions"] == {"width": 600, "height": 400}
    assert payload["output_dimensions"] == {"width": 300, "height": 200}
    assert payload["exif_preserved"] is True
    assert payload["exif"]["model"] == "NIKON Z 8"
    assert payload["exif"]["iso"] == "100"

    # Verify preview & download endpoints return valid JPEG with EXIF preserved & GPS stripped
    dl = client.get(payload["download_url"])
    assert dl.status_code == 200
    assert dl.headers["content-type"] == "image/jpeg"

    out_jpg = tmp_path / "out.jpg"
    out_jpg.write_bytes(dl.content)
    with Image.open(out_jpg) as out_img:
        assert out_img.size == (300, 200)

    proc = subprocess.run(
        ["exiftool", "-j", str(out_jpg)],
        capture_output=True,
        text=True,
        check=True,
    )
    meta = json.loads(proc.stdout)[0]
    assert meta.get("Model") == "NIKON Z 8"
    assert meta.get("ISO") == 100
    assert meta.get("Orientation") == "Horizontal (normal)"
    assert "GPSLatitude" not in meta  # stripped because strip_gps=true

    # Verify ZIP download
    zip_res = client.post("/api/download-zip", json={"ids": [payload["id"]]})
    assert zip_res.status_code == 200
    with zipfile.ZipFile(io.BytesIO(zip_res.content)) as zf:
        assert "DSC_0001.jpg" in zf.namelist()


def test_beauty_filter_levels(tmp_path: Path):
    from app.converter import apply_beauty_filter

    # Synthetic portrait-like warm skin patch with slight noise
    rng = np.random.default_rng(42)
    skin = np.zeros((160, 200, 3), dtype=np.uint8)
    skin[:, :, 0] = np.clip(210 + rng.integers(-12, 13, size=(160, 200)), 0, 255)
    skin[:, :, 1] = np.clip(165 + rng.integers(-12, 13, size=(160, 200)), 0, 255)
    skin[:, :, 2] = np.clip(140 + rng.integers(-12, 13, size=(160, 200)), 0, 255)
    img = Image.fromarray(skin, mode="RGB")

    off_img = apply_beauty_filter(img, 0)
    assert np.array_equal(np.asarray(off_img), skin)

    mild = np.asarray(apply_beauty_filter(img, 30), dtype=np.float32)
    strong = np.asarray(apply_beauty_filter(img, 90), dtype=np.float32)
    assert mild.shape == skin.shape
    assert strong.shape == skin.shape
    # Higher beauty level should smooth skin noise more and brighten slightly
    assert strong.std() < mild.std() < skin.astype(np.float32).std()
    assert strong.mean() > skin.astype(np.float32).mean()


def test_liquify_warp_primitives():
    from app.converter import _apply_local_magnify, _apply_local_translation, apply_face_reshape

    # Verify translation warp shifts center smoothly and preserves outer boundary
    map_x, map_y = np.meshgrid(np.arange(100, dtype=np.float32), np.arange(100, dtype=np.float32))
    _apply_local_translation(map_x, map_y, 50.0, 50.0, 60.0, 50.0, 25.0)
    assert map_x[50, 50] < 50.0  # inverse map pulls from left to push image right
    assert map_x[0, 0] == 0.0    # outside radius untouched

    # Verify radial magnification pulls sample coordinates toward eye center
    mx2, my2 = np.meshgrid(np.arange(100, dtype=np.float32), np.arange(100, dtype=np.float32))
    _apply_local_magnify(mx2, my2, 50.0, 50.0, 20.0, 0.25)
    assert mx2[50, 58] < 58.0    # pulled inward -> magnifies
    assert mx2[0, 0] == 0.0

    # Non-face image should safely return unchanged with 0 faces detected
    blank = Image.fromarray(np.full((120, 160, 3), 120, dtype=np.uint8), mode="RGB")
    out, faces = apply_face_reshape(blank, slim_face=50, big_eyes=40, chin_reshape=40)
    assert faces == 0
    assert out.size == blank.size


