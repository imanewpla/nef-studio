from __future__ import annotations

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
from PIL import Image, ImageFilter

try:
    import mediapipe as mp
except Exception:  # pragma: no cover
    mp = None

SUPPORTED_EXTENSIONS = {".nef", ".nrw"}

# MediaPipe FaceMesh ordered landmark subsets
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


def _solve_tps_warp(
    src_pts: np.ndarray,
    dst_pts: np.ndarray,
    rw: int,
    rh: int,
    grid: int = 36,
) -> tuple[np.ndarray, np.ndarray]:
    """Solve regularized Thin-Plate Spline inverse warp (dst -> src) and evaluate on a fast subgrid."""
    n = len(dst_pts)
    diff = dst_pts[:, None, :] - dst_pts[None, :, :]
    r2 = np.sum(diff * diff, axis=2)
    K = r2 * np.log(r2 + 1e-6)
    reg = max(10.0, (rw * rh) * 0.00025)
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

    dx = cv2.resize(q_disp[:, 0].reshape(grid, grid).astype(np.float32), (rw, rh), interpolation=cv2.INTER_CUBIC)
    dy = cv2.resize(q_disp[:, 1].reshape(grid, grid).astype(np.float32), (rw, rh), interpolation=cv2.INTER_CUBIC)

    base_x, base_y = np.meshgrid(np.arange(rw, dtype=np.float32), np.arange(rh, dtype=np.float32))
    return base_x + dx, base_y + dy


def apply_portrait_studio(
    img: Image.Image,
    beauty_level: int = 0,
    slim_face: int = 0,
    big_eyes: int = 0,
    chin_reshape: int = 0,
    slim_nose: int = 0,
) -> tuple[Image.Image, int]:
    """Studio-grade portrait retouching using MediaPipe 468 landmarks:
    - Thin-Plate Spline (TPS) continuous smooth jawline/chin/nose sculpting (zero dents/notches)
    - Exact face-oval bilateral skin smoothing with eye/brow/lip/wig protection
    - 3D Dodge & Burn lighting (T-zone + apple cheeks highlight, subtle jawline contour)
    Falls back cleanly to OpenCV if MediaPipe is unavailable.
    """
    b_str = max(0, min(100, int(beauty_level))) / 100.0
    slim = max(0, min(100, int(slim_face))) / 100.0
    eyes_amt = max(0, min(100, int(big_eyes))) / 100.0
    chin = max(0, min(100, int(chin_reshape))) / 100.0
    nose_amt = max(0, min(100, int(slim_nose))) / 100.0

    if b_str <= 0 and slim <= 0 and eyes_amt <= 0 and chin <= 0 and nose_amt <= 0:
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

    # Run MediaPipe FaceMesh on a fast working copy (max 1600px long edge)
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

    for flm in res.multi_face_landmarks:
        pts = np.array([[lm.x * w, lm.y * h] for lm in flm.landmark], dtype=np.float32)
        oval = pts[_MP_FACE_OVAL]
        min_x, min_y = oval.min(axis=0)
        max_x, max_y = oval.max(axis=0)
        fw = float(max_x - min_x)
        fh = float(max_y - min_y)

        pad = int(round(max(fw, fh) * 0.35))
        x0 = max(0, int(min_x) - pad)
        y0 = max(0, int(min_y) - pad)
        x1 = min(w, int(max_x) + pad)
        y1 = min(h, int(max_y) + pad)
        rw, rh = x1 - x0, y1 - y0
        if rw < 24 or rh < 24:
            continue

        lpts = pts - np.array([x0, y0], dtype=np.float32)
        roi = rgb[y0:y1, x0:x1].copy()

        top_pt = lpts[10]
        chin_pt = lpts[152]
        axis_v = chin_pt - top_pt
        axis_len = float(np.linalg.norm(axis_v)) + 1e-5
        axis_u = axis_v / axis_len
        nose_tip = lpts[1]

        # 1. Smooth TPS Face Sculpting (continuous jawline + chin proportion + nose slimming + big eyes)
        if slim > 0 or chin > 0 or nose_amt > 0 or eyes_amt > 0:
            src_ctrl: list[list[float]] = []
            dst_ctrl: list[list[float]] = []

            # Fixed ROI border ring
            for t in np.linspace(0.0, 1.0, 5):
                for bx, by in [(float(t * (rw - 1)), 0.0), (float(t * (rw - 1)), float(rh - 1))]:
                    src_ctrl.append([bx, by])
                    dst_ctrl.append([bx, by])
            for t in np.linspace(0.25, 0.75, 3):
                for bx, by in [(0.0, float(t * (rh - 1))), (float(rw - 1), float(t * (rh - 1)))]:
                    src_ctrl.append([bx, by])
                    dst_ctrl.append([bx, by])

            # Fixed internal feature anchors (eyes, nose bridge, mouth — prevents pinching!)
            fixed_indices = [
                10, 151, 9, 168, 6, 197, 195, 5, 1, 4,
                33, 133, 159, 145, 362, 263, 386, 374,
                61, 291, 0, 17, 13, 14,
            ]
            for idx in fixed_indices:
                p_list = lpts[idx].tolist()
                src_ctrl.append(p_list)
                dst_ctrl.append(p_list)

            # Continuous 36-point jawline & chin sculpting
            for i, lm_idx in enumerate(_MP_FACE_OVAL):
                p = lpts[lm_idx].copy()
                q = p.copy()
                sym_pos = min(i, 36 - i) / 18.0  # 0 at forehead, 0.5 at mid-cheek, 1.0 at chin

                if sym_pos > 0.30:
                    proj = float(np.dot(p - top_pt, axis_u))
                    mid_pt = top_pt + axis_u * proj
                    inward = mid_pt - p
                    inward_len = float(np.linalg.norm(inward)) + 1e-5
                    inward_u = inward / inward_len

                    if slim > 0 and sym_pos < 0.96:
                        t_slim = (sym_pos - 0.30) / 0.66
                        w_slim = math.sin(math.pi * t_slim) ** 1.35
                        q += inward_u * (fw * 0.068 * slim * w_slim)

                    if chin > 0 and sym_pos > 0.58:
                        t_chin = (sym_pos - 0.58) / 0.42
                        w_taper = math.sin(math.pi * min(1.0, t_chin * 1.15)) ** 1.2
                        q += inward_u * (fw * 0.055 * chin * w_taper)
                        w_lift = t_chin ** 2.2
                        q -= axis_u * (fh * 0.032 * chin * w_lift)

                src_ctrl.append(p.tolist())
                dst_ctrl.append(q.tolist())

            if nose_amt > 0:
                for wing_idx in (129, 358, 48, 278):
                    p = lpts[wing_idx].copy()
                    v = nose_tip - p
                    v_len = float(np.linalg.norm(v)) + 1e-5
                    q = p + (v / v_len) * (fw * 0.022 * nose_amt)
                    src_ctrl.append(p.tolist())
                    dst_ctrl.append(q.tolist())

            map_x, map_y = _solve_tps_warp(
                np.array(src_ctrl, dtype=np.float32),
                np.array(dst_ctrl, dtype=np.float32),
                rw,
                rh,
                grid=36,
            )

            if eyes_amt > 0:
                for eye_indices in (_MP_LEFT_EYE, _MP_RIGHT_EYE):
                    epts = lpts[eye_indices]
                    ecx, ecy = float(epts[:, 0].mean()), float(epts[:, 1].mean())
                    ew = float(epts[:, 0].max() - epts[:, 0].min())
                    er = max(ew * 0.92, fw * 0.10)
                    _apply_local_magnify(map_x, map_y, ecx, ecy, er, 0.18 * eyes_amt)

            roi = cv2.remap(
                roi,
                map_x,
                map_y,
                interpolation=cv2.INTER_CUBIC,
                borderMode=cv2.BORDER_REFLECT_101,
            )

        # 2. Face-contour-masked bilateral beauty + 3D Dodge & Burn
        if b_str > 0:
            roi_f = roi.astype(np.float32)

            face_mask = np.zeros((rh, rw), dtype=np.float32)
            cv2.fillPoly(face_mask, [lpts[_MP_FACE_OVAL].astype(np.int32)], 1.0)
            for excl in (_MP_LEFT_EYE, _MP_RIGHT_EYE, _MP_LEFT_BROW, _MP_RIGHT_BROW, _MP_LIPS):
                cv2.fillPoly(face_mask, [lpts[excl].astype(np.int32)], 0.0)
            fk = max(5, int(round(fw * 0.06)) | 1)
            face_mask = cv2.GaussianBlur(face_mask, (fk, fk), 0)

            r_c, g_c, b_c = roi_f[:, :, 0], roi_f[:, :, 1], roi_f[:, :, 2]
            y_c = 0.299 * r_c + 0.587 * g_c + 0.114 * b_c
            cb_c = 128.0 - 0.168736 * r_c - 0.331264 * g_c + 0.5 * b_c
            cr_c = 128.0 + 0.5 * r_c - 0.418688 * g_c - 0.081312 * b_c
            max_c = np.maximum(np.maximum(r_c, g_c), b_c)
            min_c = np.minimum(np.minimum(r_c, g_c), b_c)
            sat = (max_c - min_c) / (max_c + 1e-4)
            skin_guard = (
                np.clip((cb_c - 88.0) / 10.0, 0.0, 1.0)
                * np.clip((cr_c - 128.0) / 10.0, 0.0, 1.0)
                * np.clip((y_c - 48.0) / 35.0, 0.0, 1.0)
                * np.clip((0.48 - sat) / 0.16, 0.0, 1.0)
            )
            skin_mask = np.clip(face_mask * skin_guard, 0.0, 1.0)

            # Bilateral smoothing (working copy capped at 1400px for 45MP speed)
            work_s = min(1.0, 1400.0 / max(rw, rh))
            if work_s < 0.99:
                small_roi = cv2.resize(
                    roi,
                    (max(1, int(round(rw * work_s))), max(1, int(round(rh * work_s)))),
                    interpolation=cv2.INTER_AREA,
                )
                d = int(round(7 + 8 * b_str)) | 1
                sc = 28.0 + 38.0 * b_str
                ss = 12.0 + 18.0 * b_str
                bs = cv2.bilateralFilter(small_roi, d, sc, ss)
                bs = cv2.bilateralFilter(bs, d, sc * 0.85, ss * 0.85)
                bilat = cv2.resize(bs, (rw, rh), interpolation=cv2.INTER_CUBIC).astype(np.float32)
            else:
                d = int(round(7 + 8 * b_str)) | 1
                sc = 28.0 + 38.0 * b_str
                ss = 12.0 + 18.0 * b_str
                b1 = cv2.bilateralFilter(roi, d, sc, ss)
                bilat = cv2.bilateralFilter(b1, d, sc * 0.85, ss * 0.85).astype(np.float32)

            fine_k = max(3, int(round(fw / 90.0)) | 1)
            micro = roi_f - cv2.GaussianBlur(roi_f, (fine_k, fine_k), 0)
            smooth_skin = np.clip(bilat + micro * (0.26 * (1.0 - 0.5 * b_str)), 0.0, 255.0)

            alpha = (0.18 + 0.65 * b_str) * skin_mask
            roi_f = roi_f * (1.0 - alpha[:, :, None]) + smooth_skin * alpha[:, :, None]

            # 3D Studio Dodge & Burn (T-zone & apple cheeks highlight + subtle jawline contour)
            highlight = np.zeros((rh, rw), dtype=np.float32)
            nb_pts = lpts[[168, 6, 197, 195, 5, 4]].astype(np.int32)
            cv2.polylines(highlight, [nb_pts], False, 0.9, max(2, int(fw * 0.045)))
            for ck_idx in (118, 347, 151):
                cx_i, cy_i = int(lpts[ck_idx][0]), int(lpts[ck_idx][1])
                cv2.circle(highlight, (cx_i, cy_i), max(4, int(fw * 0.12)), 0.65, -1)
            hk = max(9, int(round(fw * 0.18)) | 1)
            highlight = cv2.GaussianBlur(highlight, (hk, hk), 0) * skin_mask

            contour = np.zeros((rh, rw), dtype=np.float32)
            jaw_pts = lpts[_MP_FACE_OVAL[9:28]].astype(np.int32)
            cv2.polylines(contour, [jaw_pts], False, 0.7, max(3, int(fw * 0.06)))
            contour = cv2.GaussianBlur(contour, (hk, hk), 0) * skin_mask

            norm = np.clip(roi_f / 255.0, 0.0, 1.0)
            lift = (
                (0.04 + 0.12 * b_str) * skin_mask
                + (0.08 * b_str) * highlight
                - (0.045 * b_str) * contour
            )
            norm = np.clip(norm + lift[:, :, None] * norm * (1.0 - norm) * 1.85, 0.0, 1.0)
            roi = np.clip(norm * 255.0, 0.0, 255.0).astype(np.uint8)

        rgb[y0:y1, x0:x1] = roi

    return Image.fromarray(rgb, mode="RGB"), faces_count


def convert_raw_to_jpeg(
    src_raw: Path,
    dst_jpg: Path,
    options: ConvertOptions,
) -> dict[str, Any]:
    """Decode a Nikon RAW file (.NEF/.NRW) and save as JPEG with optional resize, beauty, reshape & EXIF."""
    t0 = time.perf_counter()

    ext = src_raw.suffix.lower()
    if ext not in SUPPORTED_EXTENSIONS:
        raise ValueError(
            f"不支持的文件格式 '{ext or '无后缀'}'，请上传尼康 RAW 文件（.NEF 或 .NRW）。"
        )

    quality = max(1, min(100, int(options.quality)))
    beauty_level = max(0, min(100, int(options.beauty_level)))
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
        raise ValueError(f"无法解析该 RAW 文件，请确认是有效的尼康 NEF/NRW 文件：{exc}") from exc

    img = Image.fromarray(rgb, mode="RGB")
    orig_w, orig_h = img.size

    # 3. Resize if requested
    target_w, target_h = _compute_target_size(orig_w, orig_h, options)
    if (target_w, target_h) != (orig_w, orig_h):
        img = img.resize((target_w, target_h), Image.Resampling.LANCZOS)

    # 4. Studio portrait sculpting (TPS jawline/chin/nose/eyes) + 3D Dodge & Burn bilateral beauty
    faces_detected = 0
    if beauty_level > 0 or slim_face > 0 or big_eyes > 0 or chin_reshape > 0 or slim_nose > 0:
        img, faces_detected = apply_portrait_studio(
            img,
            beauty_level=beauty_level,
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
        "slim_face": slim_face,
        "big_eyes": big_eyes,
        "chin_reshape": chin_reshape,
        "slim_nose": slim_nose,
        "faces_detected": faces_detected,
        "duration_ms": duration_ms,
    }
