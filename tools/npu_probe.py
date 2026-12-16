"""Диагностика: компилирует модели под Hexagon v69 на x86 и перечисляет узлы, которые NPU не берёт.
Только отчёт, сборку не роняет: на телефоне приложение само выберет NPU, GPU или CPU.

Запуск: python tools/npu_probe.py model.onnx [model.onnx ...]
"""
import os
import subprocess
import sys

import onnxruntime as ort

if len(sys.argv) == 3 and sys.argv[2] in ("strict", "diagnose"):
    import onnxruntime_qnn as qnn

    path, fallback = sys.argv[1], sys.argv[2] == "diagnose"
    ort.register_execution_provider_library("QNNExecutionProvider", qnn.get_library_path())
    devices = [d for d in ort.get_ep_devices() if d.ep_name == "QNNExecutionProvider"]
    options = ort.SessionOptions()
    options.add_provider_for_devices(devices[:1], {"backend_path": qnn.get_qnn_htp_path(), "htp_arch": "69", "soc_model": "36",
                                                   "enable_htp_fp16_precision": "1"})
    if fallback:
        options.log_severity_level = 0
    else:
        options.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    ort.InferenceSession(path, sess_options=options)
    print("СКОМПИЛИРОВАНО", flush=True)
    sys.exit(0)

for path in sys.argv[1:]:
    print(f"===== {os.path.basename(path)} (FP16, Hexagon v69)", flush=True)
    try:
        r = subprocess.run([sys.executable, __file__, path, "strict"], capture_output=True, text=True, timeout=1500)
    except subprocess.TimeoutExpired:
        print(f"::warning::{os.path.basename(path)}: компиляция под NPU не уложилась в 25 минут", flush=True)
        continue
    print(r.stdout[-800:])
    if r.returncode == 0:
        print(f"NPUPROBE {os.path.basename(path)}: целиком на NPU", flush=True)
        continue
    print(r.stderr[-1500:])
    r = subprocess.run([sys.executable, __file__, path, "diagnose"], capture_output=True, text=True, timeout=1500)
    keys = ("not supported", "unsupported", "Unsupported", "failed to", "Failed to", "not selected", "Validation")
    lines = [line for line in (r.stdout + r.stderr).splitlines() if any(k in line for k in keys)]
    print("\n".join(dict.fromkeys(line[-300:] for line in lines[:60])), flush=True)
    print(f"::warning::NPUPROBE {os.path.basename(path)}: часть узлов не на NPU, на телефоне будет NPU+CPU или CPU", flush=True)
