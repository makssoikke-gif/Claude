"""Компилирует -npu модели под Hexagon на x86 (без телефона) и показывает, что NPU не берёт."""
import io
import os
import subprocess
import sys
import urllib.request
import numpy as np
import onnxruntime as ort
from PIL import Image

# каждая модель в отдельном процессе: падение библиотеки QNN не должно ронять всю проверку
if len(sys.argv) == 3 and sys.argv[2] in ("strict", "diagnose"):
    import onnxruntime_qnn as qnn

    path, fallback = sys.argv[1], sys.argv[2] == "diagnose"
    ort.register_execution_provider_library("QNNExecutionProvider", qnn.get_library_path())
    devices = [d for d in ort.get_ep_devices() if d.ep_name == "QNNExecutionProvider"]
    options = ort.SessionOptions()
    # те же параметры, что и в приложении
    options.add_provider_for_devices(devices[:1], {"backend_path": qnn.get_qnn_htp_path(), "htp_arch": "69",
                                                   "enable_htp_fp16_precision": "0"})
    if fallback:
        options.log_severity_level = 0
    else:
        options.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    session = ort.InferenceSession(path, sess_options=options)
    print("СКОМПИЛИРОВАНО", flush=True)
    if not fallback:
        # настоящие фото не из калибровки: приложение сверяет NPU с CPU тоже на снимке, порог 0.04
        base = "https://raw.githubusercontent.com/xinntao/Real-ESRGAN/master/inputs/"
        photo = Image.open(io.BytesIO(urllib.request.urlopen(base + "children-alpha.png").read())).convert("RGB")
        a = np.asarray(photo, dtype=np.float32) / 255
        h, w, _ = a.shape
        spots = [(h // 2, w // 2), (h // 4, w // 4), (h // 2, w // 4)]
        tiles = [a[y - 64:y + 64, x - 64:x + 64].transpose(2, 0, 1)[None].copy() for y, x in spots]
        # эталон: исходная float-модель (без -npu), она же работает в приложении при сверке с CPU
        reference = ort.InferenceSession(path.replace("-npu.onnx", ".onnx"), providers=["CPUExecutionProvider"])
        packed = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
        name = session.get_inputs()[0].name
        for i, tile in enumerate(tiles):
            want = reference.run(None, {name: tile})[0].clip(0, 1)
            got = session.run(None, {name: tile})[0].clip(0, 1)
            quant = packed.run(None, {name: tile})[0].clip(0, 1)
            print(f"СЧЁТ фото {i}: эмулятор NPU против оригинала {np.abs(got - want).mean():.4f}, "
                  f"сжатая на CPU против оригинала {np.abs(quant - want).mean():.4f}", flush=True)
    sys.exit(0)

failed = []
for path in sys.argv[1:]:
    print(f"===== {os.path.basename(path)}", flush=True)
    r = subprocess.run([sys.executable, __file__, path, "strict"], capture_output=True, text=True, timeout=1500)
    print(r.stdout[-1500:])
    if r.returncode == 0:
        continue
    failed.append(path)
    print(r.stderr[-2000:])
    # второй проход с откатом на CPU: журнал перечисляет все неподдержанные узлы сразу
    r = subprocess.run([sys.executable, __file__, path, "diagnose"], capture_output=True, text=True, timeout=1500)
    keys = ("not supported", "unsupported", "Unsupported", "failed to", "Failed to", "not selected", "Validation")
    lines = [line for line in (r.stdout + r.stderr).splitlines() if any(k in line for k in keys)]
    print("\n".join(dict.fromkeys(line[-400:] for line in lines[:80])), flush=True)
sys.exit(1 if failed else 0)
