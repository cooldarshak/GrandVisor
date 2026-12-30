#!/usr/bin/env python3
"""Screen a small HUD glyph atlas against native-size antialiased reference masks."""
import argparse
import hashlib
import json
import math
from pathlib import Path
from statistics import median
import subprocess
from tempfile import TemporaryDirectory
from time import perf_counter

from PIL import Image


def atlas(generator, root, name, font, charset, kind, size, pixel_range):
    image_path = root / f"{name}.bmp"
    layout_path = root / f"{name}.json"
    started = perf_counter()
    process = subprocess.run([generator, "-font", str(font), "-charset", str(charset), "-type", kind,
                              "-size", str(size), "-pxrange", str(pixel_range), "-yorigin", "top", "-format", "bmp",
                              "-imageout", str(image_path), "-json", str(layout_path)],
                             text=True, capture_output=True, timeout=120)
    if process.returncode:
        raise RuntimeError(f"{kind} export failed: {process.stderr.strip() or process.stdout.strip()}")
    elapsed = (perf_counter() - started) * 1000
    layout = json.loads(layout_path.read_text())
    with Image.open(image_path) as result:
        image = result.convert("RGB" if kind == "msdf" else "L")
    glyphs = {glyph["unicode"]: glyph for glyph in layout["glyphs"] if "atlasBounds" in glyph}
    return image, glyphs, elapsed


def bounds(rect):
    return rect["left"], min(rect["top"], rect["bottom"]), rect["right"], max(rect["top"], rect["bottom"])


def sample(image, glyph, size, output):
    tex = bounds(glyph["atlasBounds"])
    plane = tuple(value * size for value in bounds(glyph["planeBounds"]))
    scale_x = (tex[2] - tex[0]) / (plane[2] - plane[0])
    scale_y = (tex[3] - tex[1]) / (plane[3] - plane[1])
    # Isolate the glyph before sampling so neighbouring packed glyphs cannot leak into its reference.
    x0, y0, x1, y1 = math.floor(tex[0]), math.floor(tex[1]), math.ceil(tex[2]), math.ceil(tex[3])
    cropped = image.crop((x0, y0, x1, y1))
    offset_x = tex[0] - x0 + (output[0] - plane[0]) * scale_x
    offset_y = tex[1] - y0 + (output[1] - plane[1]) * scale_y
    return cropped.transform((output[2] - output[0], output[3] - output[1]), Image.Transform.AFFINE,
                             (scale_x, 0, offset_x, 0, scale_y, offset_y), Image.Resampling.BILINEAR)


def compare_fields(distance, distance_glyphs, mask, mask_glyphs, output_size, scale, pixel_range):
    if not distance_glyphs.keys() or distance_glyphs.keys() != mask_glyphs.keys():
        raise ValueError("The distance and reference atlases must cover the same visible glyphs")
    intersection = union = visible = 0
    absolute_error = 0.0
    for codepoint, glyph in distance_glyphs.items():
        reference = mask_glyphs[codepoint]
        left, top, right, bottom = bounds(glyph["planeBounds"])
        other_left, other_top, other_right, other_bottom = bounds(reference["planeBounds"])
        output = (math.floor(min(left, other_left) * output_size), math.floor(min(top, other_top) * output_size),
                  math.ceil(max(right, other_right) * output_size), math.ceil(max(bottom, other_bottom) * output_size))
        pixels = sample(distance, glyph, output_size, output)
        reference_pixels = sample(mask, reference, output_size, output)
        colors = pixels.tobytes()
        for index, alpha in enumerate(reference_pixels.tobytes()):
            signed_distance = median(colors[index * 3:index * 3 + 3]) / 255 - 0.5
            field_alpha = min(1.0, max(0.0, signed_distance * pixel_range * scale + 0.5))
            target = alpha / 255
            if field_alpha > 0 or target > 0:
                visible += 1
                absolute_error += abs(field_alpha - target)
            intersection += field_alpha >= 0.5 and target >= 0.5
            union += field_alpha >= 0.5 or target >= 0.5
    if not union or not visible:
        raise ValueError("The glyphs have no visible reference coverage")
    return {"glyphs": len(distance_glyphs), "comparedNonemptyPixels": visible,
            "meanAbsoluteAlphaError": absolute_error / visible, "halfCoverageOverlap": intersection / union}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--generator", default="msdf-atlas-gen")
    parser.add_argument("--font", required=True, type=Path)
    parser.add_argument("--font-license", required=True, type=Path)
    parser.add_argument("--size", type=int, default=24)
    parser.add_argument("--pixel-range", type=float, default=4)
    parser.add_argument("--scales", type=float, default=[0.5, 1, 2], nargs="+")
    args = parser.parse_args()
    if (args.size <= 0 or not math.isfinite(args.pixel_range) or args.pixel_range <= 0
            or not all(math.isfinite(scale) and scale > 0 and round(scale * args.size) >= 1 for scale in args.scales)):
        parser.error("Use positive sizes and scales that produce a nonempty glyph")
    if not args.font.is_file() or not args.font_license.is_file():
        parser.error("Use a local font and its license file")
    characters = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ+-."
    with TemporaryDirectory(prefix="a5-glyphs-") as scratch:
        root = Path(scratch)
        charset = root / "characters.txt"
        charset.write_text(json.dumps(characters) + "\n")
        image, glyphs, duration_ms = atlas(args.generator, root, "distance", args.font, charset,
                                           "msdf", args.size, args.pixel_range)
        if set(glyphs) != set(map(ord, characters)):
            raise ValueError("The font is missing one or more timing and marker glyphs")
        comparisons = []
        for index, requested_scale in enumerate(args.scales):
            size = round(args.size * requested_scale)
            mask, mask_glyphs, mask_ms = atlas(args.generator, root, f"mask-{index}", args.font, charset,
                                              "softmask", size, args.pixel_range)
            scale = size / args.size
            comparison = compare_fields(image, glyphs, mask, mask_glyphs, size, scale, args.pixel_range)
            comparisons.append({"requestedScale": requested_scale, "actualScale": scale, "maskGenerationMs": mask_ms,
                                "maskA8UploadBytes": mask.width * mask.height, **comparison})
    print(json.dumps({"scope": "OFFLINE_GLYPH_RASTER_AND_TEXTURE_SIZE_ONLY", "font": args.font.name,
                      "fontSha256": hashlib.sha256(args.font.read_bytes()).hexdigest(),
                      "license": args.font_license.name,
                      "licenseSha256": hashlib.sha256(args.font_license.read_bytes()).hexdigest(),
                      "distanceGenerationMs": duration_ms, "distanceRgbUploadBytes": image.width * image.height * 3,
                      "samples": comparisons}, indent=2))


if __name__ == "__main__":
    main()
