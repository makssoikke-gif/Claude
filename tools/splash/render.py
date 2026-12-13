"""Рендер заставки: python3 render.py [кадры.png ...секунды] | video"""
import base64, pathlib, subprocess, sys
from playwright.sync_api import sync_playwright

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
FPS = 90

with sync_playwright() as p:
    page = p.chromium.launch().new_page(viewport={"width": 1220, "height": 2712})
    page.on("pageerror", lambda e: print("JS:", e))
    page.goto((HERE / "splash.html").as_uri())
    page.evaluate("document.fonts.load(\"800 100px 'Inter Display'\")")

    def frame(t):
        url = page.evaluate("t => { draw(t); return c.toDataURL('image/png') }", t)
        return base64.b64decode(url.split(",", 1)[1])

    if sys.argv[1] != "video":
        for t in sys.argv[2:]:
            pathlib.Path(sys.argv[1], f"f{t}.png").write_bytes(frame(float(t)))
        sys.exit()

    out = ROOT / "app/src/main/res/raw/splash.mp4"
    out.parent.mkdir(parents=True, exist_ok=True)
    ff = subprocess.Popen(
        ["ffmpeg", "-y", "-v", "error", "-f", "image2pipe", "-framerate", str(FPS), "-i", "-",
         "-vf", "scale=in_range=pc:out_range=tv:out_color_matrix=bt709,format=yuv420p",
         "-c:v", "libx265", "-preset", "medium", "-crf", "20", "-tag:v", "hvc1",
         "-x265-params", "log-level=error:bframes=2:keyint=90",
         "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709", "-color_range", "tv",
         "-movflags", "+faststart", str(out)], stdin=subprocess.PIPE)
    duration = page.evaluate("DUR")
    for i in range(round(duration * FPS)):
        ff.stdin.write(frame(i / FPS))
    ff.stdin.close()
    assert ff.wait() == 0

    events = page.evaluate("events()")
    lines = ",\n".join(f"        Beat({round(t * 1000)}L, VibrationEffect.Composition.PRIMITIVE_{n}, {s}f)" for t, n, s in events)
    (ROOT / "app/src/main/java/com/example/upscale/SplashBeats.kt").write_text(
        "package com.example.upscale\n\nimport android.os.VibrationEffect\n\n"
        "// создано tools/splash/render.py из того же таймлайна, что и видео\n"
        "class Beat(val at: Long, val primitive: Int, val scale: Float)\n\n"
        "object SplashBeats {\n    val all = listOf(\n" + lines + "\n    )\n}\n")
    print(len(events), "beats,", out.stat().st_size, "bytes")
