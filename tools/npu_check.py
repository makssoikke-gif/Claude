"""Компилирует -npu модели под Hexagon на x86 (без телефона) той же версией QAIRT, что и в APK."""
import os
import subprocess
import sys

# каждая модель в отдельном процессе: падение библиотеки QNN не должно ронять всю проверку
if len(sys.argv) == 3 and sys.argv[2] == "child":
    import onnxruntime as ort
    import onnxruntime_qnn as qnn

    ort.register_execution_provider_library("QNNExecutionProvider", qnn.get_library_path())
    devices = [d for d in ort.get_ep_devices() if d.ep_name == "QNNExecutionProvider"]
    options = ort.SessionOptions()
    # те же параметры, что и в приложении
    options.add_provider_for_devices(devices[:1], {"backend_path": qnn.get_qnn_htp_path(), "htp_arch": "69",
                                                   "enable_htp_fp16_precision": "0"})
    options.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    ort.InferenceSession(sys.argv[1], sess_options=options)
    print("СКОМПИЛИРОВАНО", flush=True)
    sys.exit(0)

failed = []
for path in sys.argv[1:]:
    name = os.path.basename(path)
    try:
        r = subprocess.run([sys.executable, __file__, path, "child"], capture_output=True, text=True, timeout=900)
        ok = r.returncode == 0
        error = "" if ok else (r.stderr.strip().splitlines() or ["?"])[-1][-300:]
    except subprocess.TimeoutExpired:
        ok, error = False, "дольше 15 минут"
    print(f"RESULT {name}: {'OK' if ok else 'НЕТ'} {error}", flush=True)
    if not ok:
        failed.append(name)
sys.exit(1 if failed else 0)
