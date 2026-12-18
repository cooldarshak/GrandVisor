# GrandVisor Multiview

The original supplied in chat was the visual reference for this manual vector reconstruction. Some letterforms, gradients, colours and edges differ from the raster. Use Preview.png to compare at the original canvas size. The narrow black edge at the top of the screenshot is omitted.

- Vector contains the reference layout, widescreen artwork, transparent versions, reversed ink for light backgrounds, single-colour marks, car, helmet and compact wordmark. Paths are editable and require no fonts. PDF artwork is RGB.
- PNG contains transparent exports. Transparent-4416.png is the largest horizontal logo. Use For-light-backgrounds on white.
- Screen contains 16:9 PNG files at 720p, 1080p, 1440p and 2160p. GrandVisor-3840.png is 4K UHD.
- Android contains a standalone resource pack and integration notes.
- Icons contains the standalone red helmet on navy as an SVG and 1024 px PNG. It also works as a square profile image.
- Store includes the 512 px Play icon, a 1024 × 500 feature graphic (use Feature-RGB.png for upload) and a 1280 × 720 TV banner.
- Web contains favicons, Apple touch artwork and a web manifest. Serve the manifest and its icons from the same directory.
- Social contains a 1200 × 630 link preview and its SVG source.

Working colours are midnight navy #031035 and ivory #FAF6EF with a shaded red helmet. Keep the aspect ratio intact.

## Android app

Run `python3 make_icon.py app/src/main/res /tmp/grandvisor-preview.png` from the repository root with Inkscape installed to refresh the app resources. The installer maps the packaged Android artwork to the existing launcher and TV resource names. The app renders the full logo at sign-in and on the TV receiver, and uses the compact wordmark in narrow headers and sheets. Each has a light-background variant that preserves the red helmet.

Run `python3 -m unittest scripts.test_grandvisor_branding` to check the installed artwork and manifest.
