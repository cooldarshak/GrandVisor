"""Install the approved GrandVisor artwork into Android resources.

Usage: python make_icon.py <res dir> <preview.png>
"""
from pathlib import Path
from shutil import copyfile
import sys
import subprocess

brand = Path(__file__).resolve().parent / "branding"
source = brand / "Android/res"
res, preview = map(Path, sys.argv[1:])


def install(asset, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    copyfile(asset, destination)


for density in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"):
    folder = f"mipmap-{density}"
    for icon in ("ic_launcher", "ic_launcher_round"):
        install(source / folder / ("gv_round.png" if icon.endswith("_round") else "gv_launcher.png"), res / folder / f"{icon}.png")
    install(source / folder / "gv_foreground.png", res / folder / "ic_launcher_foreground.png")
    install(source / folder / "gv_monochrome.png", res / folder / "ic_launcher_monochrome.png")

for api in (26, 33):
    folder = f"mipmap-anydpi-v{api}"
    template = (source / folder / "gv_launcher.xml").read_text()
    xml = template.replace("gv_navy", "ic_launcher_background").replace("gv_", "ic_launcher_")
    (res / folder).mkdir(parents=True, exist_ok=True)
    for icon in ("ic_launcher", "ic_launcher_round"):
        (res / folder / f"{icon}.xml").write_text(xml)

(res / "values").mkdir(parents=True, exist_ok=True)
colors = (source / "values/gv_colors.xml").read_text()
(res / "values/ic_launcher_background.xml").write_text(colors.replace("gv_navy", "ic_launcher_background"))
install(source / "drawable-xhdpi/gv_banner.png", res / "drawable-xhdpi/tv_banner.png")
install(brand / "Icons/Launcher.png", preview)


# Render the transparent SVGs directly to keep the visor red in both themes.
def render(art, name, width):
    target = res / "drawable-nodpi" / f"grandvisor_{name}.png"
    target.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["inkscape", str(brand / "Vector" / f"{art}.svg"),
                    "-w", str(width), "-o", str(target.resolve())], check=True)


render("Wordmark", "wordmark", 960)
render("Wordmark-light", "wordmark_light", 960)
render("Transparent", "logo", 1104)
render("For-light-backgrounds", "logo_light", 1104)
