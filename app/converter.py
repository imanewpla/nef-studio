from __future__ import annotations

import io
import json
import math
import os
import shutil
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import cv2
import exifread
import numpy as np
import piexif
import rawpy
from PIL import Image, ImageFilter, ImageOps

try:
    import mediapipe as mp
except Exception:  # pragma: no cover
    mp = None

SUPPORTED_EXTENSIONS = {
    ".nef", ".nrw",          # Nikon 尼康
    ".cr2", ".cr3", ".crw",  # Canon 佳能
    ".arw", ".sr2", ".srf",  # Sony 索尼
    ".raf",                  # Fujifilm 富士
    ".orf",                  # Olympus / OM System 奥林巴斯
    ".rw2",                  # Panasonic / Lumix 松下
    ".dng",                  # Leica / 通用 DNG / 手机 ProRAW
    ".pef",                  # Pentax 宾得
    ".rwl",                  # Leica 徕卡
    ".srw",                  # Samsung 三星
    ".3fr", ".iiq",          # Hasselblad 哈苏 / Phase One
}

# MediaPipe FaceMesh ordered landmark subsets (478 landmarks including iris 468..477)
_MP_FACE_OVAL = [
    10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288,
    397, 365, 379, 378, 400, 377, 152, 148, 176, 149, 150, 136,
    172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109,
]
_MP_LEFT_EYE = [33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246]
_MP_RIGHT_EYE = [362, 382, 381, 380, 374, 373, 390, 249, 263, 466, 388, 387, 386, 385, 384, 398]
_MP_LEFT_BROW = [70, 63, 105, 66, 107, 55, 65, 52, 53, 46]
_MP_RIGHT_BROW = [300, 293, 334, 296, 336, 285, 295, 282, 283, 276]
_MP_LIPS = [61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291, 409, 270, 269, 267, 0, 37, 39, 40, 185]
_MP_LIPS_INNER = [78, 95, 88, 178, 87, 14, 317, 402, 318, 324, 308, 415, 310, 311, 312, 13, 82, 81, 80, 191]

_MP_LEFT_TEAR_TROUGH = [130, 226, 111, 117, 118, 119, 120, 121, 128, 245]
_MP_RIGHT_TEAR_TROUGH = [359, 446, 340, 346, 347, 348, 349, 350, 357, 465]
_MP_LEFT_NASOLABIAL = [203, 206, 216, 212, 202, 57, 43]
_MP_RIGHT_NASOLABIAL = [423, 426, 436, 432, 422, 287, 273]
_MP_PERIORAL_RING = [
    57, 186, 92, 165, 167, 164, 393, 391, 322, 410, 287,
    432, 436, 426, 423, 327, 326, 2, 97, 98, 203, 206, 216, 212,
]
_MP_MENTOLABIAL_CREASE = [57, 43, 106, 182, 83, 18, 313, 406, 335, 273, 287]
_MP_CHEEK_SAMPLES = [
    117, 118, 119, 101, 36, 205, 187, 123,
    346, 347, 348, 330, 266, 425, 411, 352,
    6, 197, 195, 151, 9,
]


@dataclass
class ConvertOptions:
    quality: int = 92
    resize_mode: str = "original"  # original | long_edge | percent | custom
    max_long_edge: int | None = None
    scale_percent: int | None = None
    width: int | None = None
    height: int | None = None
    keep_exif: bool = True
    strip_gps: bool = False
    wb_mode: str = "camera"  # camera | auto
    beauty_level: int = 0  # 0 (off) .. 100 (max)
    skin_tone: str = "clear"  # clear | natural | warm
    eye_bright: int = 0  # 0..100
    slim_face: int = 0  # 0..100
    big_eyes: int = 0  # 0..100
    chin_reshape: int = 0  # 0..100
    slim_nose: int = 0  # 0..100


def has_exiftool() -> bool:
    return shutil.which("exiftool") is not None


def _format_shutter(val: Any) -> str | None:
    if val is None:
        return None
    s = str(val).strip()
    if not s:
        return None
    if s.endswith("s"):
        return s
    return f"{s}s"


def _format_aperture(val: Any) -> str | None:
    if val is None:
        return None
    try:
        if isinstance(val, str) and "/" in val:
            num, den = val.split("/", 1)
            fnum = float(num) / float(den)
        else:
            fnum = float(val)
        if fnum <= 0:
            return None
        return f"f/{fnum:g}"
    except (ValueError, ZeroDivisionError):
        s = str(val).strip()
        return f"f/{s}" if s and not s.lower().startswith("f/") else (s or None)


def _format_focal_length(val: Any) -> str | None:
    if val is None:
        return None
    s = str(val).strip()
    if not s:
        return None
    if "mm" in s.lower():
        return s
    try:
        if "/" in s:
            num, den = s.split("/", 1)
            fl = float(num) / float(den)
        else:
            fl = float(s)
        return f"{fl:g}mm"
    except (ValueError, ZeroDivisionError):
        return s


def extract_exif_summary(raw_path: Path) -> dict[str, Any]:
    """Extract human-readable EXIF metadata from a Nikon RAW file."""
    if has_exiftool():
        try:
            proc = subprocess.run(
                ["exiftool", "-j", "-G", str(raw_path)],
                capture_output=True,
                text=True,
                timeout=15,
                check=False,
            )
            if proc.returncode == 0 and proc.stdout.strip():
                data = json.loads(proc.stdout)[0]

                def pick(*keys: str) -> Any:
                    for k in keys:
                        if k in data and data[k] not in (None, ""):
                            return data[k]
                    return None

                has_gps = any(
                    k.startswith("GPS:") or "GPSLatitude" in k
                    for k in data.keys()
                )
                return {
                    "make": pick("EXIF:Make", "IFD0:Make"),
                    "model": pick("EXIF:Model", "IFD0:Model"),
                    "lens": pick(
                        "Composite:LensID",
                        "EXIF:LensModel",
                        "MakerNotes:Lens",
                        "MakerNotes:LensSpec",
                    ),
                    "focal_length": _format_focal_length(
                        pick("EXIF:FocalLength", "Composite:FocalLength35efl")
                    ),
                    "aperture": _format_aperture(
                        pick("EXIF:FNumber", "Composite:Aperture")
                    ),
                    "shutter_speed": _format_shutter(
                        pick("EXIF:ExposureTime", "Composite:ShutterSpeed")
                    ),
                    "iso": str(pick("EXIF:ISO", "MakerNotes:ISO"))
                    if pick("EXIF:ISO", "MakerNotes:ISO") is not None
                    else None,
                    "date_taken": pick(
                        "EXIF:DateTimeOriginal", "EXIF:CreateDate", "EXIF:ModifyDate"
                    ),
                    "exposure_bias": str(pick("EXIF:ExposureCompensation"))
                    if pick("EXIF:ExposureCompensation") is not None
                    else None,
                    "metering_mode": pick("EXIF:MeteringMode"),
                    "white_balance": pick("EXIF:WhiteBalance", "MakerNotes:WhiteBalance"),
                    "color_space": pick("EXIF:ColorSpace", "MakerNotes:ColorSpace"),
                    "has_gps": has_gps,
                    "raw_tags_count": len(data),
                }
        except Exception:
            pass

    # Fallback using exifread
    summary: dict[str, Any] = {
        "make": None,
        "model": None,
        "lens": None,
        "focal_length": None,
        "aperture": None,
        "shutter_speed": None,
        "iso": None,
        "date_taken": None,
        "exposure_bias": None,
        "metering_mode": None,
        "white_balance": None,
        "color_space": None,
        "has_gps": False,
        "raw_tags_count": 0,
    }
    try:
        with raw_path.open("rb") as f:
            tags = exifread.process_file(f, details=False)
        summary["raw_tags_count"] = len(tags)

        def get_tag(*names: str) -> str | None:
            for n in names:
                if n in tags:
                    return str(tags[n]).strip()
            return None

        summary["make"] = get_tag("Image Make")
        summary["model"] = get_tag("Image Model")
        summary["lens"] = get_tag("EXIF LensModel")
        summary["focal_length"] = _format_focal_length(get_tag("EXIF FocalLength"))
        summary["aperture"] = _format_aperture(get_tag("EXIF FNumber"))
        summary["shutter_speed"] = _format_shutter(get_tag("EXIF ExposureTime"))
        summary["iso"] = get_tag("EXIF ISOSpeedRatings")
        summary["date_taken"] = get_tag("EXIF DateTimeOriginal", "Image DateTime")
        summary["exposure_bias"] = get_tag("EXIF ExposureBiasValue")
        summary["metering_mode"] = get_tag("EXIF MeteringMode")
        summary["white_balance"] = get_tag("EXIF WhiteBalance")
        summary["color_space"] = get_tag("EXIF ColorSpace")
        summary["has_gps"] = any(k.startswith("GPS ") for k in tags.keys())
    except Exception:
        pass
    return summary


def _compute_target_size(
    orig_w: int, orig_h: int, opts: ConvertOptions
) -> tuple[int, int]:
    mode = opts.resize_mode
    if mode == "original":
        return orig_w, orig_h

    if mode == "long_edge" and opts.max_long_edge and opts.max_long_edge > 0:
        long_edge = max(orig_w, orig_h)
        if long_edge <= opts.max_long_edge:
            return orig_w, orig_h
        scale = opts.max_long_edge / long_edge
        return max(1, round(orig_w * scale)), max(1, round(orig_h * scale))

    if mode == "percent" and opts.scale_percent and 1 <= opts.scale_percent <= 100:
        if opts.scale_percent == 100:
            return orig_w, orig_h
        scale = opts.scale_percent / 100.0
        return max(1, round(orig_w * scale)), max(1, round(orig_h * scale))

    if mode == "custom":
        w = opts.width if (opts.width and opts.width > 0) else None
        h = opts.height if (opts.height and opts.height > 0) else None
        if w and h:
            return w, h
        if w:
            scale = w / orig_w
            return w, max(1, round(orig_h * scale))
        if h:
            scale = h / orig_h
            return max(1, round(orig_w * scale)), h

    return orig_w, orig_h


def _copy_exif_with_exiftool(
    src_raw: Path,
    dst_jpg: Path,
    out_w: int,
    out_h: int,
    strip_gps: bool,
) -> bool:
    cmd = [
        "exiftool",
        "-overwrite_original",
        "-q",
        "-q",
        "-TagsFromFile",
        str(src_raw),
        "-all:all",
        "-ThumbnailImage=",
        "-PreviewImage=",
        "-JpgFromRaw=",
        "-OtherImage=",
        "-Orientation#=1",
        f"-ExifImageWidth={out_w}",
        f"-ExifImageHeight={out_h}",
    ]
    if strip_gps:
        cmd.append("-GPS:all=")
    cmd.append(str(dst_jpg))

    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=20, check=False)
    return proc.returncode == 0


def _ratio_to_tuple(val: Any) -> tuple[int, int] | None:
    try:
        if hasattr(val, "num") and hasattr(val, "den"):
            return int(val.num), int(val.den)
        s = str(val)
        if "/" in s:
            n, d = s.split("/", 1)
            return int(n), int(d)
        f = float(s)
        return round(f * 1000), 1000
    except Exception:
        return None


def _copy_exif_with_piexif(
    src_raw: Path, dst_jpg: Path, out_w: int, out_h: int
) -> bool:
    try:
        with src_raw.open("rb") as f:
            tags = exifread.process_file(f, details=False)
        if not tags:
            return False

        zeroth: dict[int, Any] = {piexif.ImageIFD.Orientation: 1}
        exif: dict[int, Any] = {
            piexif.ExifIFD.PixelXDimension: out_w,
            piexif.ExifIFD.PixelYDimension: out_h,
        }

        if "Image Make" in tags:
            zeroth[piexif.ImageIFD.Make] = str(tags["Image Make"]).encode("utf-8")
        if "Image Model" in tags:
            zeroth[piexif.ImageIFD.Model] = str(tags["Image Model"]).encode("utf-8")
        if "Image Software" in tags:
            zeroth[piexif.ImageIFD.Software] = str(tags["Image Software"]).encode("utf-8")
        if "EXIF DateTimeOriginal" in tags:
            exif[piexif.ExifIFD.DateTimeOriginal] = str(
                tags["EXIF DateTimeOriginal"]
            ).encode("utf-8")
        if "EXIF LensModel" in tags:
            exif[piexif.ExifIFD.LensModel] = str(tags["EXIF LensModel"]).encode("utf-8")
        if "EXIF ISOSpeedRatings" in tags:
            try:
                exif[piexif.ExifIFD.ISOSpeedRatings] = int(
                    str(tags["EXIF ISOSpeedRatings"]).split()[0]
                )
            except ValueError:
                pass
        if "EXIF ExposureTime" in tags and tags["EXIF ExposureTime"].values:
            rat = _ratio_to_tuple(tags["EXIF ExposureTime"].values[0])
            if rat:
                exif[piexif.ExifIFD.ExposureTime] = rat
        if "EXIF FNumber" in tags and tags["EXIF FNumber"].values:
            rat = _ratio_to_tuple(tags["EXIF FNumber"].values[0])
            if rat:
                exif[piexif.ExifIFD.FNumber] = rat
        if "EXIF FocalLength" in tags and tags["EXIF FocalLength"].values:
            rat = _ratio_to_tuple(tags["EXIF FocalLength"].values[0])
            if rat:
                exif[piexif.ExifIFD.FocalLength] = rat

        exif_bytes = piexif.dump({"0th": zeroth, "Exif": exif, "1st": {}, "GPS": {}})
        piexif.insert(exif_bytes, str(dst_jpg))
        return True
    except Exception:
        return False


def apply_beauty_filter(img: Image.Image, level: int) -> Image.Image:
    """High-precision studio portrait retouching:
    - True OpenCV bilateral filter (edge-preserving skin smoothing, zero eyeliner/hair halos)
    - Strict YCbCr + HSV skin gating that excludes blonde/golden hair and dark eyes/lashes
    - Micro-texture retention so skin stays natural and never plastic
    - Highlight-safe brightening and subtle healthy tone
    """
    strength = max(0, min(100, int(level))) / 100.0
    if strength <= 0.0:
        return img

    rgb_u8 = np.asarray(img, dtype=np.uint8)
    rgb = rgb_u8.astype(np.float32)
    h, w, _ = rgb.shape

    # 1. Strict skin-tone mask (YCbCr + saturation guard to exclude blonde/yellow wigs & vivid outfits)
    r, g, b = rgb[:, :, 0], rgb[:, :, 1], rgb[:, :, 2]
    y = 0.299 * r + 0.587 * g + 0.114 * b
    cb = 128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b

    # Human skin typically has Cb in [92, 126], Cr in [134, 168]; golden/yellow hair has Cb < 88
    cb_score = np.exp(-0.5 * ((cb - 110.0) / 13.0) ** 2) * np.clip((cb - 86.0) / 10.0, 0.0, 1.0)
    cr_score = np.exp(-0.5 * ((cr - 148.0) / 14.0) ** 2) * np.clip((cr - 130.0) / 8.0, 0.0, 1.0)
    # Exclude deep shadows (eyeliner/lashes/nostrils) and blown highlights
    luma_score = np.clip((y - 52.0) / 38.0, 0.0, 1.0) * np.clip((248.0 - y) / 22.0, 0.0, 1.0)
    # Exclude overly saturated yellow/orange fabrics & wigs
    max_c = np.maximum(np.maximum(r, g), b)
    min_c = np.minimum(np.minimum(r, g), b)
    sat = (max_c - min_c) / (max_c + 1e-4)
    sat_score = np.clip((0.52 - sat) / 0.18, 0.0, 1.0)

    skin_mask = np.clip(cb_score * cr_score * luma_score * sat_score * 1.65, 0.0, 1.0)
    # Feather the skin mask gently so transitions are completely invisible
    mask_k = max(3, int(round(max(w, h) / 240.0)) | 1)
    skin_mask = cv2.GaussianBlur(skin_mask, (mask_k, mask_k), 0)

    # 2. True edge-preserving bilateral filter (operates at full precision or 2400px working copy for 45MP speed)
    work_scale = min(1.0, 2400.0 / max(w, h))
    if work_scale < 0.99:
        sw = max(1, int(round(w * work_scale)))
        sh = max(1, int(round(h * work_scale)))
        small_u8 = cv2.resize(rgb_u8, (sw, sh), interpolation=cv2.INTER_AREA)
        d = int(round(7 + 8 * strength)) | 1
        sigma_color = 26.0 + 38.0 * strength
        sigma_space = 12.0 + 18.0 * strength
        bilat_small = cv2.bilateralFilter(small_u8, d, sigma_color, sigma_space)
        bilat_small = cv2.bilateralFilter(bilat_small, d, sigma_color * 0.85, sigma_space * 0.85)
        bilat = cv2.resize(bilat_small, (w, h), interpolation=cv2.INTER_CUBIC).astype(np.float32)
    else:
        d = int(round(7 + 8 * strength)) | 1
        sigma_color = 26.0 + 38.0 * strength
        sigma_space = 12.0 + 18.0 * strength
        bilat_u8 = cv2.bilateralFilter(rgb_u8, d, sigma_color, sigma_space)
        bilat_u8 = cv2.bilateralFilter(bilat_u8, d, sigma_color * 0.85, sigma_space * 0.85)
        bilat = bilat_u8.astype(np.float32)

    # 3. Frequency separation: retain subtle micro-texture (pores/fine grain) so skin looks real, not plastic
    fine_k = max(3, int(round(max(w, h) / 700.0)) | 1)
    fine_low = cv2.GaussianBlur(rgb, (fine_k, fine_k), 0)
    micro_texture = rgb - fine_low
    smooth_skin = np.clip(bilat + micro_texture * (0.28 * (1.0 - 0.55 * strength)), 0.0, 255.0)

    alpha = (0.15 + 0.65 * strength) * skin_mask
    out = rgb * (1.0 - alpha[:, :, None]) + smooth_skin * alpha[:, :, None]

    # 4. Gentle porcelain brightening (highlight-safe curve, stronger on skin)
    lift = (0.03 + 0.13 * strength) * (0.15 + 0.85 * skin_mask)[:, :, None]
    norm = np.clip(out / 255.0, 0.0, 1.0)
    brightened = norm + lift * norm * (1.0 - norm) * 1.75
    out = np.clip(brightened * 255.0, 0.0, 255.0)

    # 5. Subtle warm-rosy balance (restrained so fair/cosplay makeup stays clean)
    rosy = skin_mask * strength
    out[:, :, 0] = np.clip(out[:, :, 0] + 3.5 * rosy, 0.0, 255.0)
    out[:, :, 1] = np.clip(out[:, :, 1] + 1.0 * rosy, 0.0, 255.0)
    out[:, :, 2] = np.clip(out[:, :, 2] + 1.5 * rosy, 0.0, 255.0)

    # 6. Gentle clarity boost on non-skin regions (eyes, lashes, hair, lace)
    detail_mask = (1.0 - skin_mask)[:, :, None]
    out = np.clip(out + micro_texture * (0.16 * strength) * detail_mask, 0.0, 255.0)

    return Image.fromarray(out.astype(np.uint8), mode="RGB")


def _apply_local_translation(
    map_x: np.ndarray,
    map_y: np.ndarray,
    cx: float,
    cy: float,
    tx: float,
    ty: float,
    radius: float,
) -> None:
    """In-place inverse Liquify translation warp pushing (cx, cy) toward (tx, ty)."""
    if radius <= 1.0:
        return
    dx = map_x - cx
    dy = map_y - cy
    dist_sq = dx * dx + dy * dy
    r_sq = radius * radius
    mask = dist_sq < r_sq
    if not np.any(mask):
        return
    mx = tx - cx
    my = ty - cy
    m_sq = mx * mx + my * my
    d_sq_m = dist_sq[mask]
    ratio = (r_sq - d_sq_m) / (r_sq - d_sq_m + m_sq + 1e-6)
    weight = ratio * ratio
    map_x[mask] -= weight * mx
    map_y[mask] -= weight * my


def _apply_local_magnify(
    map_x: np.ndarray,
    map_y: np.ndarray,
    cx: float,
    cy: float,
    radius: float,
    strength: float,
) -> None:
    """In-place inverse radial magnification warp (used for natural eye enlargement)."""
    if radius <= 1.0 or strength <= 0.0:
        return
    dx = map_x - cx
    dy = map_y - cy
    dist_sq = dx * dx + dy * dy
    r_sq = radius * radius
    mask = dist_sq < r_sq
    if not np.any(mask):
        return
    norm = 1.0 - dist_sq[mask] / r_sq
    scale = 1.0 - strength * (norm * norm)
    map_x[mask] = cx + dx[mask] * scale
    map_y[mask] = cy + dy[mask] * scale


def _detect_eyes_in_face(
    gray_face: np.ndarray, fx: int, fy: int, fw: int, fh: int
) -> list[tuple[float, float, float]]:
    """Detect left and right eye centers in upper face; fallback to anatomical positions."""
    upper_h = max(1, int(fh * 0.56))
    upper = gray_face[0:upper_h, :]
    eye_xml = str(Path(cv2.data.haarcascades) / "haarcascade_eye.xml")
    eye_cascade = cv2.CascadeClassifier(eye_xml)

    candidates: list[tuple[float, float, float]] = []
    if not eye_cascade.empty():
        min_eye = max(12, int(fw * 0.12))
        detected = eye_cascade.detectMultiScale(
            upper, scaleFactor=1.1, minNeighbors=5, minSize=(min_eye, min_eye)
        )
        for ex, ey, ew, eh in detected:
            ecx = fx + ex + ew * 0.5
            ecy = fy + ey + eh * 0.5
            if 0.20 * fh <= (ecy - fy) <= 0.52 * fh:
                candidates.append((ecx, ecy, max(ew, eh) * 0.55))

    left_eyes = [c for c in candidates if c[0] < fx + fw * 0.5]
    right_eyes = [c for c in candidates if c[0] >= fx + fw * 0.5]

    eyes: list[tuple[float, float, float]] = []
    if left_eyes:
        eyes.append(max(left_eyes, key=lambda c: c[2]))
    else:
        eyes.append((fx + fw * 0.30, fy + fh * 0.38, fw * 0.12))

    if right_eyes:
        eyes.append(max(right_eyes, key=lambda c: c[2]))
    else:
        eyes.append((fx + fw * 0.70, fy + fh * 0.38, fw * 0.12))

    return eyes


def apply_face_reshape(
    img: Image.Image,
    slim_face: int = 0,
    big_eyes: int = 0,
    chin_reshape: int = 0,
) -> tuple[Image.Image, int]:
    """Detect faces and apply gentle, anatomically safe ROI-scoped Liquify reshaping."""
    slim = max(0, min(100, int(slim_face))) / 100.0
    eyes_amt = max(0, min(100, int(big_eyes))) / 100.0
    chin = max(0, min(100, int(chin_reshape))) / 100.0

    if slim <= 0.0 and eyes_amt <= 0.0 and chin <= 0.0:
        return img, 0

    rgb = np.asarray(img, dtype=np.uint8).copy()
    h, w, _ = rgb.shape

    max_det = 1024.0
    det_scale = min(1.0, max_det / max(w, h))
    small_w = max(1, int(round(w * det_scale)))
    small_h = max(1, int(round(h * det_scale)))
    gray_small = cv2.cvtColor(
        cv2.resize(rgb, (small_w, small_h), interpolation=cv2.INTER_AREA),
        cv2.COLOR_RGB2GRAY,
    )

    face_xml = str(Path(cv2.data.haarcascades) / "haarcascade_frontalface_default.xml")
    face_cascade = cv2.CascadeClassifier(face_xml)
    if face_cascade.empty():
        return img, 0

    faces_small = face_cascade.detectMultiScale(
        gray_small,
        scaleFactor=1.1,
        minNeighbors=5,
        minSize=(max(32, int(min(small_w, small_h) * 0.06)),) * 2,
    )
    if len(faces_small) == 0:
        return img, 0

    inv_scale = 1.0 / det_scale
    for sx, sy, sw, sh in faces_small:
        fx = int(round(sx * inv_scale))
        fy = int(round(sy * inv_scale))
        fw = int(round(sw * inv_scale))
        fh = int(round(sh * inv_scale))

        pad = int(round(max(fw, fh) * 0.25))
        x0 = max(0, fx - pad)
        y0 = max(0, fy - pad)
        x1 = min(w, fx + fw + pad)
        y1 = min(h, fy + fh + pad)
        roi = rgb[y0:y1, x0:x1]
        rh, rw, _ = roi.shape
        if rh < 16 or rw < 16:
            continue

        map_x, map_y = np.meshgrid(
            np.arange(rw, dtype=np.float32),
            np.arange(rh, dtype=np.float32),
        )
        lfx = float(fx - x0)
        lfy = float(fy - y0)

        # 1. Slim Face: gentle outer-cheek/jawline pull (smaller radius protects nose & mouth)
        if slim > 0.0:
            shift = fw * 0.048 * slim
            cheek_r = fw * 0.23
            _apply_local_translation(
                map_x, map_y,
                lfx + fw * 0.08, lfy + fh * 0.62,
                lfx + fw * 0.08 + shift, lfy + fh * 0.61,
                cheek_r,
            )
            _apply_local_translation(
                map_x, map_y,
                lfx + fw * 0.92, lfy + fh * 0.62,
                lfx + fw * 0.92 - shift, lfy + fh * 0.61,
                cheek_r,
            )
            _apply_local_translation(
                map_x, map_y,
                lfx + fw * 0.16, lfy + fh * 0.79,
                lfx + fw * 0.16 + shift * 0.90, lfy + fh * 0.78,
                fw * 0.21,
            )
            _apply_local_translation(
                map_x, map_y,
                lfx + fw * 0.84, lfy + fh * 0.79,
                lfx + fw * 0.84 - shift * 0.90, lfy + fh * 0.78,
                fw * 0.21,
            )

        # 2. V-Line Chin: gently taper ONLY lower-outer jaw corners inward (never pinch mouth upward)
        if chin > 0.0:
            chin_shift = fw * 0.042 * chin
            chin_r = fw * 0.19
            _apply_local_translation(
                map_x, map_y,
                lfx + fw * 0.26, lfy + fh * 0.91,
                lfx + fw * 0.26 + chin_shift, lfy + fh * 0.90,
                chin_r,
            )
            _apply_local_translation(
                map_x, map_y,
                lfx + fw * 0.74, lfy + fh * 0.91,
                lfx + fw * 0.74 - chin_shift, lfy + fh * 0.90,
                chin_r,
            )

        # 3. Big Eyes: tight, natural eye magnification (avoids warping bangs/eyeliner)
        if eyes_amt > 0.0:
            gray_face = gray_small[sy : sy + sh, sx : sx + sw]
            eyes_small = _detect_eyes_in_face(gray_face, sx, sy, sw, sh)
            for ex_s, ey_s, er_s in eyes_small:
                ex_roi = ex_s * inv_scale - x0
                ey_roi = ey_s * inv_scale - y0
                er_roi = max(fw * 0.10, min(fw * 0.15, er_s * inv_scale))
                _apply_local_magnify(
                    map_x, map_y, ex_roi, ey_roi, er_roi, 0.18 * eyes_amt
                )

        warped_roi = cv2.remap(
            roi,
            map_x,
            map_y,
            interpolation=cv2.INTER_CUBIC,
            borderMode=cv2.BORDER_REFLECT_101,
        )
        rgb[y0:y1, x0:x1] = warped_roi

    return Image.fromarray(rgb, mode="RGB"), int(len(faces_small))


def _odd_k(val: float, minimum: int = 3) -> int:
    k = max(minimum, int(round(val)))
    return k if (k % 2 == 1) else k + 1


def _norm_blur(field: np.ndarray, weight: np.ndarray, ksize: int) -> np.ndarray:
    """Normalized Gaussian convolution with pyramid acceleration for large kernels on 45MP RAW images.
    Averages ONLY valid skin pixels so hair, hats, eyeliner, and lips never bleed into adjacent skin.
    """
    ksize = _odd_k(ksize, 3)
    h_f, w_f = field.shape[:2]
    weighted = field * weight

    if ksize <= 31 or min(h_f, w_f) <= 64:
        num = cv2.GaussianBlur(weighted, (ksize, ksize), 0)
        den = cv2.GaussianBlur(weight, (ksize, ksize), 0)
        return num / (den + 1e-4)

    scale = 21.0 / float(ksize)
    sw = max(16, int(round(w_f * scale)))
    sh = max(16, int(round(h_f * scale)))
    w_small = cv2.resize(weighted, (sw, sh), interpolation=cv2.INTER_AREA)
    m_small = cv2.resize(weight, (sw, sh), interpolation=cv2.INTER_AREA)
    num_s = cv2.GaussianBlur(w_small, (21, 21), 0)
    den_s = cv2.GaussianBlur(m_small, (21, 21), 0)
    res_s = num_s / (den_s + 1e-4)
    return cv2.resize(res_s, (w_f, h_f), interpolation=cv2.INTER_LINEAR)


def _solve_tps_warp(
    src_pts: np.ndarray,
    dst_pts: np.ndarray,
    rw: int,
    rh: int,
    grid: int = 42,
    reg_scale: float = 0.00045,
) -> tuple[np.ndarray, np.ndarray]:
    """Solve regularized Thin-Plate Spline inverse warp (dst -> src) and evaluate on a fast subgrid."""
    n = len(dst_pts)
    diff = dst_pts[:, None, :] - dst_pts[None, :, :]
    r2 = np.sum(diff * diff, axis=2)
    K = r2 * np.log(r2 + 1e-6)
    reg = max(18.0, (rw * rh) * reg_scale)
    K[np.arange(n), np.arange(n)] += reg

    P = np.hstack([np.ones((n, 1), dtype=np.float64), dst_pts.astype(np.float64)])
    A = np.zeros((n + 3, n + 3), dtype=np.float64)
    A[:n, :n] = K
    A[:n, n:] = P
    A[n:, :n] = P.T

    disp = (src_pts - dst_pts).astype(np.float64)
    rhs = np.zeros((n + 3, 2), dtype=np.float64)
    rhs[:n] = disp

    try:
        weights = np.linalg.solve(A, rhs)
    except np.linalg.LinAlgError:
        weights = np.linalg.lstsq(A, rhs, rcond=None)[0]

    gx = np.linspace(0, rw - 1, grid, dtype=np.float64)
    gy = np.linspace(0, rh - 1, grid, dtype=np.float64)
    gxx, gyy = np.meshgrid(gx, gy)
    q = np.stack([gxx.ravel(), gyy.ravel()], axis=1)

    q_diff = q[:, None, :] - dst_pts[None, :, :]
    q_r2 = np.sum(q_diff * q_diff, axis=2)
    q_K = q_r2 * np.log(q_r2 + 1e-6)
    q_P = np.hstack([np.ones((len(q), 1), dtype=np.float64), q])
    q_disp = q_K @ weights[:n] + q_P @ weights[n:]

    dx = cv2.resize(
        q_disp[:, 0].reshape(grid, grid).astype(np.float32),
        (rw, rh),
        interpolation=cv2.INTER_CUBIC,
    )
    dy = cv2.resize(
        q_disp[:, 1].reshape(grid, grid).astype(np.float32),
        (rw, rh),
        interpolation=cv2.INTER_CUBIC,
    )

    base_x, base_y = np.meshgrid(np.arange(rw, dtype=np.float32), np.arange(rh, dtype=np.float32))
    return base_x + dx, base_y + dy


def apply_portrait_studio(
    img: Image.Image,
    beauty_level: int = 0,
    skin_tone: str = "clear",
    eye_bright: int = 0,
    slim_face: int = 0,
    big_eyes: int = 0,
    chin_reshape: int = 0,
    slim_nose: int = 0,
) -> tuple[Image.Image, int]:
    """Super Beauty v2.0 Commercial Portrait Engine (MediaPipe 478 Face + Iris Mesh):
    Stage A (pre-warp at 100% landmark alignment):
      1. Adaptive per-person CIE LAB skin segmentation (protects wigs, bangs, lace gloves, eyeliner)
      2. Automatic acne, spot & dark-pore blemish healing
      3. Targeted anatomical shadow & groove eraser (tear troughs, nasolabial folds, perioral mustache cast)
      4. 3-band normalized wavelet frequency separation (preserves real micro-pores, removes blotches)
      5. 3D studio Dodge & Burn sculpting + selectable skin-tone aesthetics (clear / natural / warm)
      6. 478-point iris brightening, limbal ring, catchlight pop, sclera clarifying & hydrated lip gloss
    Stage B:
      7. C2-smoothed aesthetic heart/oval envelope TPS sculpting + 3D small-face + golden 3-thirds + 3D nose + upper-arch awakened eyes
    Stage C:
      8. Anatomical neck & exposed body skin harmonization (prevents bright-face / dark-neck mismatch)
    """
    b_str = max(0, min(100, int(beauty_level))) / 100.0
    e_str = max(0, min(100, int(eye_bright))) / 100.0
    slim = max(0, min(100, int(slim_face))) / 100.0
    eyes_amt = max(0, min(100, int(big_eyes))) / 100.0
    chin = max(0, min(100, int(chin_reshape))) / 100.0
    nose_amt = max(0, min(100, int(slim_nose))) / 100.0
    tone_mode = skin_tone if skin_tone in ("clear", "natural", "warm") else "clear"

    if b_str <= 0 and e_str <= 0 and slim <= 0 and eyes_amt <= 0 and chin <= 0 and nose_amt <= 0:
        return img, 0

    if mp is None:
        faces = 0
        if slim > 0 or eyes_amt > 0 or chin > 0:
            img, faces = apply_face_reshape(img, slim_face, big_eyes, chin_reshape)
        if b_str > 0:
            img = apply_beauty_filter(img, beauty_level)
        return img, faces

    rgb = np.asarray(img, dtype=np.uint8).copy()
    h, w, _ = rgb.shape

    det_scale = min(1.0, 1600.0 / max(w, h))
    if det_scale < 0.99:
        det_rgb = cv2.resize(
            rgb,
            (max(1, int(round(w * det_scale))), max(1, int(round(h * det_scale)))),
            interpolation=cv2.INTER_AREA,
        )
    else:
        det_rgb = rgb

    try:
        with mp.solutions.face_mesh.FaceMesh(
            static_image_mode=True,
            max_num_faces=10,
            refine_landmarks=True,
            min_detection_confidence=0.3,
        ) as fm:
            res = fm.process(det_rgb)
    except Exception:
        res = None

    if not res or not res.multi_face_landmarks:
        if b_str > 0:
            return apply_beauty_filter(img, beauty_level), 0
        return img, 0

    faces_count = len(res.multi_face_landmarks)
    skin_lab_refs: list[tuple[float, float, float]] = []
    neck_zones: list[tuple[np.ndarray, float, float]] = []

    for flm in res.multi_face_landmarks:
        pts = np.array([[lm.x * w, lm.y * h] for lm in flm.landmark], dtype=np.float32)
        oval = pts[_MP_FACE_OVAL]
        min_x, min_y = oval.min(axis=0)
        max_x, max_y = oval.max(axis=0)
        fw = float(max_x - min_x)
        fh = float(max_y - min_y)

        pad = int(round(max(fw, fh) * 0.45))
        x0 = max(0, int(min_x) - pad)
        y0 = max(0, int(min_y) - pad)
        x1 = min(w, int(max_x) + pad)
        y1 = min(h, int(max_y) + pad)
        rw, rh = x1 - x0, y1 - y0
        if rw < 32 or rh < 32:
            continue

        lpts = pts - np.array([x0, y0], dtype=np.float32)
        roi = rgb[y0:y1, x0:x1].copy()

        top_pt = lpts[10]
        chin_pt = lpts[152]
        axis_v = chin_pt - top_pt
        axis_len = float(np.linalg.norm(axis_v)) + 1e-5
        v_axis = axis_v / axis_len
        u_axis = np.array([-v_axis[1], v_axis[0]], dtype=np.float32)

        neck_center = pts[152] + v_axis * (fh * 0.36)
        neck_zones.append((neck_center, fw * 0.62, fh * 0.55))

        # STAGE A: SKIN RETOUCHING, SHADOW/GROOVE ERASER, 3D CONTOUR & EYE/LIP BRILLIANCE
        if b_str > 0 or e_str > 0:
            lab = cv2.cvtColor(roi, cv2.COLOR_RGB2LAB).astype(np.float32)
            L_ch, A_ch, B_ch = lab[:, :, 0].copy(), lab[:, :, 1].copy(), lab[:, :, 2].copy()

            sample_vals = []
            sr = max(2, int(round(fw * 0.025)))
            for s_idx in _MP_CHEEK_SAMPLES:
                sx_i, sy_i = int(round(lpts[s_idx][0])), int(round(lpts[s_idx][1]))
                if sr <= sx_i < rw - sr and sr <= sy_i < rh - sr:
                    patch = lab[sy_i - sr : sy_i + sr + 1, sx_i - sr : sx_i + sr + 1].reshape(-1, 3)
                    chroma_p = np.hypot(patch[:, 1] - 128.0, patch[:, 2] - 128.0)
                    valid = (patch[:, 0] > 55) & (patch[:, 0] < 238) & (patch[:, 2] < 156) & (chroma_p > 4.5)
                    if np.any(valid):
                        sample_vals.append(np.median(patch[valid], axis=0))
            if sample_vals:
                med_lab = np.median(np.array(sample_vals), axis=0)
                L_ref, A_ref, B_ref = float(med_lab[0]), float(med_lab[1]), float(med_lab[2])
            else:
                L_ref, A_ref, B_ref = 165.0, 138.0, 140.0
            skin_lab_refs.append((L_ref, A_ref, B_ref))

            oval_poly = np.zeros((rh, rw), dtype=np.float32)
            cv2.fillPoly(oval_poly, [lpts[_MP_FACE_OVAL].astype(np.int32)], 1.0)
            oval_soft = cv2.GaussianBlur(oval_poly, (_odd_k(min(45.0, fw * 0.055), 5),) * 2, 0)

            eye_brow_protect = np.zeros((rh, rw), dtype=np.float32)
            for eye_idx in (_MP_LEFT_EYE, _MP_RIGHT_EYE):
                cv2.fillPoly(eye_brow_protect, [lpts[eye_idx].astype(np.int32)], 1.0)
            eye_dil = _odd_k(min(21.0, fw * 0.016), 3)
            eye_brow_protect = cv2.dilate(eye_brow_protect, np.ones((eye_dil, eye_dil), np.uint8))
            for brow_idx in (_MP_LEFT_BROW, _MP_RIGHT_BROW):
                cv2.fillPoly(eye_brow_protect, [lpts[brow_idx].astype(np.int32)], 1.0)
            eye_brow_protect = cv2.GaussianBlur(eye_brow_protect, (_odd_k(min(25.0, fw * 0.018), 3),) * 2, 0)

            lip_protect = np.zeros((rh, rw), dtype=np.float32)
            cv2.fillPoly(lip_protect, [lpts[_MP_LIPS].astype(np.int32)], 1.0)
            lip_protect = cv2.GaussianBlur(lip_protect, (_odd_k(min(19.0, fw * 0.012), 3),) * 2, 0)

            nostril_zone = np.zeros((rh, rw), dtype=np.float32)
            cv2.fillPoly(nostril_zone, [lpts[[48, 64, 98, 2, 327, 294, 278, 1]].astype(np.int32)], 1.0)
            nostril_dark = nostril_zone * np.clip((95.0 - L_ch) / 22.0, 0.0, 1.0)

            protect_mask = np.clip(np.maximum(eye_brow_protect, lip_protect) + nostril_dark, 0.0, 1.0)

            dA = A_ch - A_ref
            dB = B_ch - B_ref
            chroma = np.hypot(A_ch - 128.0, B_ch - 128.0)
            yellow_wig_guard = np.clip(1.0 - np.maximum(0.0, dB - 9.5) / 8.5, 0.0, 1.0)
            ref_chroma = max(6.0, float(math.hypot(A_ref - 128.0, B_ref - 128.0)))
            white_lace_guard = np.clip(
                1.0
                - np.clip((ref_chroma * 0.44 - chroma) / 3.2, 0.0, 1.0)
                * np.clip((L_ch - L_ref - 6.0) / 16.0, 0.0, 1.0),
                0.0,
                1.0,
            )
            dark_obj_guard = np.clip((L_ch - max(42.0, L_ref - 80.0)) / 24.0, 0.0, 1.0)
            color_dist = np.hypot(dA / 18.0, dB / 18.0)
            chroma_guard = np.clip(1.50 - 0.55 * color_dist, 0.0, 1.0)

            skin_guard = cv2.GaussianBlur(
                yellow_wig_guard * white_lace_guard * dark_obj_guard * chroma_guard,
                (_odd_k(min(25.0, fw * 0.018), 3),) * 2,
                0,
            )
            M_skin = np.clip(oval_soft * skin_guard * (1.0 - protect_mask), 0.0, 1.0)

            if b_str > 0:
                # 1. Automatic spot / acne / blemish healing
                k_spot = _odd_k(fw * 0.042, 5)
                L_spot = _norm_blur(L_ch, M_skin, k_spot)
                A_spot = _norm_blur(A_ch, M_skin, k_spot)
                B_spot = _norm_blur(B_ch, M_skin, k_spot)

                dark_blemish = np.clip((L_spot - L_ch - 3.2) / 9.5, 0.0, 1.0) * np.clip(
                    (26.0 - (L_spot - L_ch)) / 12.0, 0.0, 1.0
                )
                red_blemish = np.clip((A_ch - A_spot - 2.8) / 6.5, 0.0, 1.0)
                blemish_w = np.clip(
                    np.maximum(dark_blemish, red_blemish) * M_skin * min(1.0, b_str * 1.35),
                    0.0,
                    0.92,
                )

                L_ch = L_ch * (1.0 - blemish_w) + L_spot * blemish_w
                A_ch = A_ch * (1.0 - blemish_w * 0.85) + A_spot * (blemish_w * 0.85)
                B_ch = B_ch * (1.0 - blemish_w * 0.65) + B_spot * (blemish_w * 0.65)

                # 2. Targeted anatomical groove & perioral mustache-shadow eraser
                groove_mask = np.zeros((rh, rw), dtype=np.float32)
                trough_th = max(2, int(round(fw * 0.050)))
                for poly_idx in (_MP_LEFT_TEAR_TROUGH, _MP_RIGHT_TEAR_TROUGH):
                    cv2.polylines(groove_mask, [lpts[poly_idx].astype(np.int32)], False, 0.92, trough_th)
                naso_th = max(3, int(round(fw * 0.062)))
                for poly_idx in (_MP_LEFT_NASOLABIAL, _MP_RIGHT_NASOLABIAL):
                    cv2.polylines(groove_mask, [lpts[poly_idx].astype(np.int32)], False, 0.95, naso_th)
                cv2.polylines(groove_mask, [lpts[_MP_MENTOLABIAL_CREASE].astype(np.int32)], False, 0.80, trough_th)

                perioral_mask = np.zeros((rh, rw), dtype=np.float32)
                cv2.fillPoly(perioral_mask, [lpts[_MP_PERIORAL_RING].astype(np.int32)], 0.90)
                perioral_mask = _norm_blur(perioral_mask, np.ones_like(perioral_mask), _odd_k(fw * 0.055, 5)) * M_skin

                groove_blur = _norm_blur(groove_mask, np.ones_like(groove_mask), _odd_k(fw * 0.08, 7)) * M_skin
                groove_total = np.maximum(groove_blur, perioral_mask)

                k_env = _odd_k(fw * 0.21, 13)
                L_env = _norm_blur(L_ch, M_skin, k_env)
                A_env = _norm_blur(A_ch, M_skin, k_env)
                B_env = _norm_blur(B_ch, M_skin, k_env)

                target_L_groove = np.maximum(L_env, np.minimum(L_ref - 2.0, L_env + 9.0))
                shadow_dip = np.maximum(0.0, target_L_groove - L_ch)
                fill_amt = np.clip(0.85 * b_str * groove_total, 0.0, 0.86)
                L_ch = L_ch + shadow_dip * fill_amt

                target_A = np.maximum(A_env, A_ref - 1.0)
                cool_cast_dip = np.maximum(0.0, target_A - A_ch)
                A_ch = A_ch + cool_cast_dip * np.clip(0.85 * b_str * groove_total, 0.0, 0.88)
                B_ch = B_ch + (B_env - B_ch) * np.clip(0.45 * b_str * groove_total, 0.0, 0.55)

                # 3. 3-Band Normalized Wavelet Frequency Separation + Chroma Unification
                k_fine = _odd_k(fw * 0.020, 3)
                k_mid = _odd_k(fw * 0.10, 7)
                L_low1 = _norm_blur(L_ch, M_skin, k_fine)
                L_low2 = _norm_blur(L_low1, M_skin, k_mid)

                band_high = L_ch - L_low1
                band_mid = L_low1 - L_low2

                edge_guard = np.exp(-((band_mid / (11.5 + 10.0 * b_str)) ** 2))
                mid_atten = (0.22 + 0.66 * b_str) * M_skin * edge_guard
                high_atten = (0.10 + 0.22 * b_str) * M_skin

                L_ch = L_low2 + band_mid * (1.0 - mid_atten) + band_high * (1.0 - high_atten)

                A_smooth = _norm_blur(A_ch, M_skin, k_mid)
                B_smooth = _norm_blur(B_ch, M_skin, k_mid)
                even_w = (0.20 + 0.48 * b_str) * M_skin
                A_ch = A_ch * (1.0 - even_w) + A_smooth * even_w
                B_ch = B_ch * (1.0 - even_w) + B_smooth * even_w

                # 4. Studio 3D Dodge & Burn Contouring + Selectable Skin Tone Style
                hi_map = np.zeros((rh, rw), dtype=np.float32)
                nb_pts = lpts[[168, 6, 197, 195, 5]].astype(np.int32)
                cv2.polylines(hi_map, [nb_pts], False, 0.95, max(2, int(round(fw * 0.030))))
                cv2.circle(hi_map, (int(lpts[4][0]), int(lpts[4][1])), max(2, int(round(fw * 0.026))), 1.0, -1)
                cv2.fillPoly(hi_map, [lpts[[111, 121, 205, 118]].astype(np.int32)], 0.65)
                cv2.fillPoly(hi_map, [lpts[[340, 350, 425, 347]].astype(np.int32)], 0.65)
                cv2.circle(hi_map, (int(lpts[151][0]), int(lpts[151][1])), max(4, int(round(fw * 0.10))), 0.48, -1)
                chin_c = 0.5 * (lpts[18] + lpts[152])
                cv2.circle(hi_map, (int(chin_c[0]), int(chin_c[1])), max(3, int(round(fw * 0.062))), 0.45, -1)
                hi_map = _norm_blur(hi_map, np.ones_like(hi_map), _odd_k(fw * 0.125, 9)) * M_skin

                burn_map = np.zeros((rh, rw), dtype=np.float32)
                for n_side in ([193, 122, 196, 3], [417, 351, 419, 248]):
                    cv2.polylines(burn_map, [lpts[n_side].astype(np.int32)], False, 0.44, max(2, int(round(fw * 0.025))))
                cv2.polylines(burn_map, [lpts[_MP_FACE_OVAL[8:29]].astype(np.int32)], False, 0.78, max(3, int(round(fw * 0.055))))
                burn_map = _norm_blur(burn_map, np.ones_like(burn_map), _odd_k(fw * 0.135, 9)) * M_skin

                L_norm = np.clip(L_ch / 255.0, 0.0, 1.0)
                if tone_mode == "clear":
                    base_lift = 0.055 + 0.145 * b_str
                    excess_y = np.maximum(0.0, B_ch - 136.5)
                    B_ch = B_ch - excess_y * (0.30 * b_str) * M_skin
                    A_ch = A_ch + (1.2 * b_str) * M_skin
                elif tone_mode == "warm":
                    base_lift = 0.045 + 0.125 * b_str
                    blush = np.zeros((rh, rw), dtype=np.float32)
                    for ck in (118, 347):
                        cv2.circle(blush, (int(lpts[ck][0]), int(lpts[ck][1])), max(5, int(round(fw * 0.13))), 1.0, -1)
                    blush = _norm_blur(blush, np.ones_like(blush), _odd_k(fw * 0.18, 9)) * M_skin
                    A_ch = A_ch + (3.2 * b_str) * blush + (1.0 * b_str) * M_skin
                else:
                    base_lift = 0.038 + 0.110 * b_str

                total_lift = base_lift * M_skin + (0.095 * b_str) * hi_map - (0.054 * b_str) * burn_map
                L_norm = np.clip(L_norm + total_lift * L_norm * (1.0 - L_norm) * 1.85, 0.0, 1.0)
                L_ch = L_norm * 255.0

            # 5. Sparkling Eyes, Brow/Lash Clarity & Hydrated Rosy Lips
            if e_str > 0:
                yy, xx = np.mgrid[0:rh, 0:rw].astype(np.float32)
                has_iris = len(lpts) >= 478
                eye_configs = [
                    (_MP_LEFT_EYE, [468, 469, 470, 471, 472] if has_iris else None),
                    (_MP_RIGHT_EYE, [473, 474, 475, 476, 477] if has_iris else None),
                ]
                L_blur_3 = cv2.GaussianBlur(L_ch, (3, 3), 0)
                high_detail = L_ch - L_blur_3

                for eye_poly_idx, iris_idx in eye_configs:
                    eye_mask = np.zeros((rh, rw), dtype=np.float32)
                    e_poly = lpts[eye_poly_idx]
                    cv2.fillPoly(eye_mask, [e_poly.astype(np.int32)], 1.0)
                    eye_mask = cv2.GaussianBlur(eye_mask, (3, 3), 0)
                    if np.max(eye_mask) < 0.1:
                        continue

                    if iris_idx is not None:
                        ic = lpts[iris_idx[0]]
                        rim = lpts[iris_idx[1:]]
                        ir = float(np.mean(np.linalg.norm(rim - ic, axis=1)))
                    else:
                        ic = e_poly.mean(axis=0)
                        ir = float(e_poly[:, 0].max() - e_poly[:, 0].min()) * 0.28

                    ir = max(2.5, ir)
                    dist = np.hypot(xx - ic[0], yy - ic[1]) / ir

                    iris_ring = (
                        eye_mask
                        * np.clip((dist - 0.22) / 0.18, 0.0, 1.0)
                        * np.clip((0.94 - dist) / 0.16, 0.0, 1.0)
                    )
                    L_ch = L_ch + iris_ring * ((9.0 * e_str) + high_detail * (0.70 * e_str))

                    limbal = eye_mask * np.exp(-0.5 * ((dist - 0.96) / 0.08) ** 2)
                    L_ch = L_ch - limbal * (5.5 * e_str)

                    catchlight = (
                        eye_mask
                        * (dist < 0.85).astype(np.float32)
                        * np.clip((L_ch - 150.0) / 45.0, 0.0, 1.0)
                    )
                    L_ch = L_ch + catchlight * (19.0 * e_str)

                    sclera = (
                        eye_mask
                        * np.clip((dist - 1.06) / 0.18, 0.0, 1.0)
                        * np.clip((L_ch - 75.0) / 35.0, 0.0, 1.0)
                    )
                    L_ch = L_ch + sclera * (7.5 * e_str)
                    A_ch = A_ch - np.maximum(0.0, A_ch - 130.0) * sclera * (0.38 * e_str)

                L_ch = L_ch + high_detail * (0.28 * e_str) * eye_brow_protect

                lip_outer = np.zeros((rh, rw), dtype=np.float32)
                cv2.fillPoly(lip_outer, [lpts[_MP_LIPS].astype(np.int32)], 1.0)
                lip_inner = np.zeros((rh, rw), dtype=np.float32)
                cv2.fillPoly(lip_inner, [lpts[_MP_LIPS_INNER].astype(np.int32)], 1.0)
                mouth_open_gap = lip_inner * np.clip(
                    (90.0 - L_ch) / 25.0 + np.clip((134.0 - A_ch) / 6.0, 0.0, 1.0),
                    0.0,
                    1.0,
                )
                lip_mask = cv2.GaussianBlur(
                    np.clip(lip_outer - mouth_open_gap, 0.0, 1.0),
                    (_odd_k(min(21.0, fw * 0.02), 3),) * 2,
                    0,
                )

                L_lip_s = _norm_blur(L_ch, lip_mask, _odd_k(fw * 0.025, 3))
                L_ch = L_ch * (1.0 - 0.34 * e_str * lip_mask) + L_lip_s * (0.34 * e_str * lip_mask)
                pale_factor = np.clip((148.0 - A_ch) / 16.0, 0.25, 1.0)
                A_ch = A_ch + lip_mask * pale_factor * (4.5 * e_str)
                gloss = np.zeros((rh, rw), dtype=np.float32)
                low_lip_c = 0.5 * (lpts[14] + lpts[17])
                cv2.circle(gloss, (int(low_lip_c[0]), int(low_lip_c[1])), max(2, int(round(fw * 0.045))), 1.0, -1)
                gloss = _norm_blur(gloss, np.ones_like(gloss), _odd_k(fw * 0.06, 5)) * lip_mask
                L_ch = L_ch + gloss * (6.8 * e_str)

            lab_out = np.stack(
                [np.clip(L_ch, 0, 255), np.clip(A_ch, 0, 255), np.clip(B_ch, 0, 255)],
                axis=2,
            ).astype(np.uint8)
            roi = cv2.cvtColor(lab_out, cv2.COLOR_LAB2RGB)

        # STAGE B: CRANIOFACIAL AESTHETIC ENVELOPE & GOLDEN PROPORTION TPS SCULPTING
        if slim > 0 or chin > 0 or nose_amt > 0 or eyes_amt > 0:
            src_ctrl: list[list[float]] = []
            dst_ctrl: list[list[float]] = []

            for t in np.linspace(0.0, 1.0, 6):
                for bx, by in [(float(t * (rw - 1)), 0.0), (float(t * (rw - 1)), float(rh - 1))]:
                    src_ctrl.append([bx, by])
                    dst_ctrl.append([bx, by])
            for t in np.linspace(0.2, 0.8, 4):
                for bx, by in [(0.0, float(t * (rh - 1))), (float(rw - 1), float(t * (rh - 1)))]:
                    src_ctrl.append([bx, by])
                    dst_ctrl.append([bx, by])

            upper_pinned = [
                10, 151, 9, 168, 6, 197, 195,
                33, 133, 159, 145, 362, 263, 386, 374,
            ]
            for idx in upper_pinned:
                p_l = lpts[idx].tolist()
                src_ctrl.append(p_l)
                dst_ctrl.append(p_l)

            nose_tip_lift = v_axis * (fh * 0.013 * nose_amt)
            for nt_idx in (5, 4, 1, 2):
                pn = lpts[nt_idx].copy()
                qn = pn - nose_tip_lift * (0.5 if nt_idx == 5 else 1.0)
                src_ctrl.append(pn.tolist())
                dst_ctrl.append(qn.tolist())

            mouth_center_lift = v_axis * (fh * 0.008 * chin)
            for mc_idx in (0, 13, 14, 17):
                pm = lpts[mc_idx].copy()
                src_ctrl.append(pm.tolist())
                dst_ctrl.append((pm - mouth_center_lift).tolist())

            for m_idx in (61, 291):
                pm = lpts[m_idx].copy()
                qm = pm - v_axis * (fh * 0.015 * chin)
                src_ctrl.append(pm.tolist())
                dst_ctrl.append(qm.tolist())

            face_origin = lpts[197]
            oval_pts = lpts[_MP_FACE_OVAL]
            n_oval = len(oval_pts)
            raw_deltas = np.zeros_like(oval_pts)

            rel = oval_pts - top_pt
            v_coords = (rel @ v_axis) / axis_len
            u_coords = rel @ u_axis

            for i in range(n_oval):
                p = oval_pts[i]
                vn = float(np.clip(v_coords[i], 0.0, 1.05))
                un = float(u_coords[i])
                abs_u = abs(un)
                sign_u = 1.0 if un >= 0 else -1.0
                inward_u = -sign_u * u_axis

                delta = np.zeros(2, dtype=np.float32)

                if vn > 0.26:
                    ideal_half_w = 0.485 * fw * (
                        math.cos(min(1.0, max(0.0, (vn - 0.26) / 0.76)) * (math.pi * 0.465)) ** 0.80
                    )
                    bulge_excess = max(0.0, abs_u - ideal_half_w)

                    if slim > 0 and vn < 0.98:
                        t_s = min(1.0, (vn - 0.26) / 0.72)
                        bell_s = math.sin(math.pi * t_s) ** 1.12
                        inward_shift = (fw * 0.062 * bell_s + 0.45 * bulge_excess * bell_s) * slim
                        delta += inward_u * inward_shift
                        delta -= v_axis * (fh * 0.015 * bell_s * slim)
                        delta += (face_origin - p) * (0.028 * slim * bell_s)

                    if chin > 0 and vn > 0.54:
                        t_c = min(1.0, (vn - 0.54) / 0.46)
                        side_taper = math.sin(math.pi * min(1.0, t_c * 1.06)) ** 1.08
                        tip_guard = min(1.0, abs_u / (0.075 * fw + 1e-4))
                        delta += inward_u * (fw * 0.056 * chin * side_taper * tip_guard)
                        lift_curve = t_c ** 1.75
                        delta -= v_axis * (fh * 0.038 * chin * lift_curve)

                raw_deltas[i] = delta

            kernel = np.array([0.12, 0.23, 0.30, 0.23, 0.12], dtype=np.float32)
            smooth_deltas = np.zeros_like(raw_deltas)
            for k_off, kw in zip((-2, -1, 0, 1, 2), kernel):
                smooth_deltas += kw * np.roll(raw_deltas, k_off, axis=0)

            for i in range(n_oval):
                p = oval_pts[i]
                src_ctrl.append(p.tolist())
                dst_ctrl.append((p + smooth_deltas[i]).tolist())

            if nose_amt > 0:
                nose_center = lpts[4]
                for w_idx in (129, 358, 48, 278, 64, 294):
                    pw = lpts[w_idx].copy()
                    lat = float(np.dot(pw - nose_center, u_axis))
                    qw = pw - u_axis * (lat * 0.20 * nose_amt) - nose_tip_lift * 0.65
                    src_ctrl.append(pw.tolist())
                    dst_ctrl.append(qw.tolist())
                bridge_c = lpts[195]
                for b_idx in (196, 419, 3, 248):
                    pb = lpts[b_idx].copy()
                    lat = float(np.dot(pb - bridge_c, u_axis))
                    qb = pb - u_axis * (lat * 0.15 * nose_amt)
                    src_ctrl.append(pb.tolist())
                    dst_ctrl.append(qb.tolist())

            map_x, map_y = _solve_tps_warp(
                np.array(src_ctrl, dtype=np.float32),
                np.array(dst_ctrl, dtype=np.float32),
                rw,
                rh,
                grid=42,
            )

            if eyes_amt > 0:
                has_iris = len(lpts) >= 478
                eye_pairs = [
                    (_MP_LEFT_EYE, lpts[468] if has_iris else lpts[_MP_LEFT_EYE].mean(axis=0)),
                    (_MP_RIGHT_EYE, lpts[473] if has_iris else lpts[_MP_RIGHT_EYE].mean(axis=0)),
                ]
                for e_idx, ec in eye_pairs:
                    ew = float(np.linalg.norm(lpts[e_idx[0]] - lpts[e_idx[8]]))
                    er = max(ew * 0.92, fw * 0.108)
                    dx = map_x - float(ec[0])
                    dy = map_y - float(ec[1])
                    du = dx * u_axis[0] + dy * u_axis[1]
                    dv = dx * v_axis[0] + dy * v_axis[1]
                    d2 = du * du + dv * dv
                    r2 = er * er
                    m = d2 < r2
                    if np.any(m):
                        norm = 1.0 - d2[m] / r2
                        falloff = norm * norm
                        v_bias = np.where(dv[m] < 0.0, 1.28, 0.68)
                        sc_u = 1.0 - (0.18 * eyes_amt) * falloff
                        sc_v = 1.0 - (0.22 * eyes_amt) * falloff * v_bias
                        new_du = du[m] * sc_u
                        new_dv = dv[m] * sc_v
                        map_x[m] = float(ec[0]) + new_du * u_axis[0] + new_dv * v_axis[0]
                        map_y[m] = float(ec[1]) + new_du * u_axis[1] + new_dv * v_axis[1]

            roi = cv2.remap(
                roi,
                map_x,
                map_y,
                interpolation=cv2.INTER_CUBIC,
                borderMode=cv2.BORDER_REFLECT_101,
            )

        rgb[y0:y1, x0:x1] = roi

    # STAGE C: FAST MULTI-SCALE NECK & EXPOSED BODY SKIN HARMONIZATION
    if b_str > 0 and skin_lab_refs:
        body_scale = min(1.0, 1024.0 / max(w, h))
        bw = max(16, int(round(w * body_scale)))
        bh = max(16, int(round(h * body_scale)))
        small_rgb = (
            cv2.resize(rgb, (bw, bh), interpolation=cv2.INTER_AREA)
            if body_scale < 0.99
            else rgb
        )
        small_lab = cv2.cvtColor(small_rgb, cv2.COLOR_RGB2LAB).astype(np.float32)

        outside_face = np.ones((bh, bw), dtype=np.float32)
        for flm in res.multi_face_landmarks:
            pts_s = np.array([[lm.x * bw, lm.y * bh] for lm in flm.landmark], dtype=np.int32)
            cv2.fillPoly(outside_face, [pts_s[_MP_FACE_OVAL]], 0.0)
        outside_face = cv2.GaussianBlur(outside_face, (31, 31), 0)

        r_s = small_rgb[:, :, 0].astype(np.float32)
        g_s = small_rgb[:, :, 1].astype(np.float32)
        b_s = small_rgb[:, :, 2].astype(np.float32)
        cb_s = 128.0 - 0.168736 * r_s - 0.331264 * g_s + 0.5 * b_s
        cr_s = 128.0 + 0.5 * r_s - 0.418688 * g_s - 0.081312 * b_s
        max_s = np.maximum(np.maximum(r_s, g_s), b_s)
        min_s = np.minimum(np.minimum(r_s, g_s), b_s)
        sat_s = (max_s - min_s) / (max_s + 1e-4)

        nat_skin_s = (
            outside_face
            * np.clip((cb_s - 90.0) / 9.0, 0.0, 1.0)
            * np.clip((127.0 - cb_s) / 10.0, 0.0, 1.0)
            * np.clip((cr_s - 133.0) / 8.0, 0.0, 1.0)
            * np.clip((170.0 - cr_s) / 10.0, 0.0, 1.0)
            * np.clip((0.46 - sat_s) / 0.14, 0.0, 1.0)
            * np.clip((sat_s - 0.06) / 0.06, 0.0, 1.0)
            * np.clip((small_lab[:, :, 0] - 45.0) / 25.0, 0.0, 1.0)
        )
        nat_skin_s = cv2.GaussianBlur(nat_skin_s, (9, 9), 0)

        neck_focus_s = np.zeros((bh, bw), dtype=np.float32)
        for nc, rx_n, ry_n in neck_zones:
            cv2.ellipse(
                neck_focus_s,
                (int(nc[0] * body_scale), int(nc[1] * body_scale)),
                (max(6, int(rx_n * body_scale)), max(6, int(ry_n * body_scale))),
                0, 0, 360, 1.0, -1,
            )
        neck_focus_s = cv2.GaussianBlur(neck_focus_s, (35, 35), 0)

        body_lift_s = ((0.035 + 0.075 * b_str) + (0.065 * b_str) * neck_focus_s) * nat_skin_s
        if np.max(body_lift_s) > 0.005:
            body_lift = (
                cv2.resize(body_lift_s, (w, h), interpolation=cv2.INTER_LINEAR)
                if body_scale < 0.99
                else body_lift_s
            )
            full_lab = cv2.cvtColor(rgb, cv2.COLOR_RGB2LAB).astype(np.float32)
            L_n = np.clip(full_lab[:, :, 0] / 255.0, 0.0, 1.0)
            full_lab[:, :, 0] = np.clip(
                (L_n + body_lift * L_n * (1.0 - L_n) * 1.85) * 255.0,
                0.0,
                255.0,
            )
            if tone_mode == "clear":
                nat_skin_full = (
                    cv2.resize(nat_skin_s, (w, h), interpolation=cv2.INTER_LINEAR)
                    if body_scale < 0.99
                    else nat_skin_s
                )
                full_lab[:, :, 2] = np.clip(
                    full_lab[:, :, 2]
                    - np.maximum(0.0, full_lab[:, :, 2] - 137.0) * (0.22 * b_str) * nat_skin_full,
                    0.0,
                    255.0,
                )
            rgb = cv2.cvtColor(full_lab.astype(np.uint8), cv2.COLOR_LAB2RGB)

    return Image.fromarray(rgb, mode="RGB"), faces_count


def convert_raw_to_jpeg(
    src_raw: Path,
    dst_jpg: Path,
    options: ConvertOptions,
) -> dict[str, Any]:
    """Decode a Nikon RAW file (.NEF/.NRW) and save as JPEG with optional resize, Super Beauty v2.0 & EXIF."""
    t0 = time.perf_counter()

    ext = src_raw.suffix.lower()
    if ext not in SUPPORTED_EXTENSIONS:
        raise ValueError(
            f"不支持的文件格式 '{ext or '无后缀'}'，请上传相机 RAW 文件（支持 NEF/CR2/CR3/ARW/RAF/ORF/RW2/DNG/PEF 等）。"
        )

    quality = max(1, min(100, int(options.quality)))
    beauty_level = max(0, min(100, int(options.beauty_level)))
    skin_tone = options.skin_tone if options.skin_tone in ("clear", "natural", "warm") else "clear"
    eye_bright = max(0, min(100, int(options.eye_bright)))
    slim_face = max(0, min(100, int(options.slim_face)))
    big_eyes = max(0, min(100, int(options.big_eyes)))
    chin_reshape = max(0, min(100, int(options.chin_reshape)))
    slim_nose = max(0, min(100, int(options.slim_nose)))

    # 1. Extract EXIF summary before processing
    exif_summary = extract_exif_summary(src_raw)

    # 2. Decode RAW via LibRaw (rawpy)
    try:
        with rawpy.imread(str(src_raw)) as raw:
            use_camera_wb = options.wb_mode != "auto"
            use_auto_wb = options.wb_mode == "auto"
            rgb = raw.postprocess(
                use_camera_wb=use_camera_wb,
                use_auto_wb=use_auto_wb,
                output_bps=8,
                no_auto_bright=False,
                output_color=rawpy.ColorSpace.sRGB,
            )
    except Exception as exc:
        raise ValueError(f"无法解析该 RAW 文件，请确认是有效的相机 RAW 文件：{exc}") from exc

    img = Image.fromarray(rgb, mode="RGB")
    orig_w, orig_h = img.size

    # 3. Resize if requested
    target_w, target_h = _compute_target_size(orig_w, orig_h, options)
    if (target_w, target_h) != (orig_w, orig_h):
        img = img.resize((target_w, target_h), Image.Resampling.LANCZOS)

    # 4. Super Beauty v2.0 portrait studio pipeline
    faces_detected = 0
    if (
        beauty_level > 0
        or eye_bright > 0
        or slim_face > 0
        or big_eyes > 0
        or chin_reshape > 0
        or slim_nose > 0
    ):
        img, faces_detected = apply_portrait_studio(
            img,
            beauty_level=beauty_level,
            skin_tone=skin_tone,
            eye_bright=eye_bright,
            slim_face=slim_face,
            big_eyes=big_eyes,
            chin_reshape=chin_reshape,
            slim_nose=slim_nose,
        )

    # 5. Save JPEG with high-quality subsampling for high quality settings
    subsampling = 0 if quality >= 90 else 2
    dst_jpg.parent.mkdir(parents=True, exist_ok=True)
    img.save(
        str(dst_jpg),
        format="JPEG",
        quality=quality,
        optimize=True,
        subsampling=subsampling,
    )

    # 6. Preserve EXIF metadata
    exif_preserved = False
    if options.keep_exif:
        if has_exiftool():
            exif_preserved = _copy_exif_with_exiftool(
                src_raw, dst_jpg, target_w, target_h, options.strip_gps
            )
        if not exif_preserved:
            exif_preserved = _copy_exif_with_piexif(src_raw, dst_jpg, target_w, target_h)

    duration_ms = round((time.perf_counter() - t0) * 1000, 1)

    return {
        "original_size": os.path.getsize(src_raw),
        "output_size": os.path.getsize(dst_jpg),
        "original_dimensions": {"width": orig_w, "height": orig_h},
        "output_dimensions": {"width": target_w, "height": target_h},
        "exif": exif_summary,
        "exif_preserved": exif_preserved,
        "beauty_level": beauty_level,
        "skin_tone": skin_tone,
        "eye_bright": eye_bright,
        "slim_face": slim_face,
        "big_eyes": big_eyes,
        "chin_reshape": chin_reshape,
        "slim_nose": slim_nose,
        "faces_detected": faces_detected,
        "duration_ms": duration_ms,
    }


def extract_fast_raw_preview(src_raw: Path, max_edge: int = 480) -> bytes:
    """Extract a fast JPEG preview from a Nikon RAW (.NEF/.NRW) file using its embedded thumbnail.
    Falls back to fast half-size LibRaw decoding if no embedded thumbnail is available.
    """
    max_edge = max(120, min(2400, int(max_edge)))
    img: Image.Image | None = None

    with rawpy.imread(str(src_raw)) as raw:
        try:
            thumb = raw.extract_thumb()
            if thumb.format == rawpy.ThumbFormat.JPEG:
                img = Image.open(io.BytesIO(thumb.data))
                img = ImageOps.exif_transpose(img).convert("RGB")
            elif thumb.format == rawpy.ThumbFormat.BITMAP:
                img = Image.fromarray(thumb.data).convert("RGB")
        except Exception:
            img = None

        if img is None:
            rgb = raw.postprocess(
                use_camera_wb=True,
                half_size=True,
                output_bps=8,
                output_color=rawpy.ColorSpace.sRGB,
            )
            img = Image.fromarray(rgb, mode="RGB")

    w, h = img.size
    long_edge = max(w, h)
    if long_edge > max_edge:
        scale = max_edge / float(long_edge)
        img = img.resize(
            (max(1, round(w * scale)), max(1, round(h * scale))),
            Image.Resampling.BILINEAR if max_edge <= 640 else Image.Resampling.LANCZOS,
        )

    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=82 if max_edge <= 640 else 88)
    return buf.getvalue()

