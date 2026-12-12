"""Делает INT8/16-версии компактных моделей для NPU."""
import io
import os
import sys
import urllib.request
import numpy as np
import onnx
import onnxruntime as ort
from onnxruntime.quantization import CalibrationDataReader, QuantType, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config, qnn_preprocess_model
from PIL import Image

d = sys.argv[1]
names = [f"general-dn{p}" for p in (0, 25, 50, 75, 100)]

base = "https://raw.githubusercontent.com/xinntao/Real-ESRGAN/master/inputs/"
tiles = []
rng = np.random.default_rng(0)
for f in ("0014.jpg", "00003.png", "OST_009.png", "ADE_val_00000114.jpg", "wolf_gray.jpg", "0030.jpg"):
    try:
        img = Image.open(io.BytesIO(urllib.request.urlopen(base + f).read())).convert("RGB")
    except Exception as e:
        print("::warning::нет картинки", f, e)
        continue
    a = np.asarray(img, dtype=np.float32) / 255
    h, w, _ = a.shape
    for _ in range(12):
        y, x = rng.integers(0, max(1, h - 127)), rng.integers(0, max(1, w - 127))
        t = a[y:y + 128, x:x + 128]
        t = np.pad(t, ((0, 128 - t.shape[0]), (0, 128 - t.shape[1]), (0, 0)), mode="edge")
        tiles.append(t.transpose(2, 0, 1)[None].copy())
assert len(tiles) >= 24, "мало картинок для калибровки"

class Reader(CalibrationDataReader):
    def __init__(self, input_name):
        self.data = iter([{input_name: t} for t in tiles])
    def get_next(self):
        return next(self.data, None)

def run(path, x):
    s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    return s.run(None, {s.get_inputs()[0].name: x})[0]

def psnr(a_path, b_path):
    mse = np.mean([(run(a_path, t).clip(0, 1) - run(b_path, t).clip(0, 1)) ** 2 for t in tiles[::6]])
    return 10 * np.log10(1 / max(mse, 1e-12))

# (активации, веса, по каналам)
CONFIGS = [(QuantType.QUInt16, QuantType.QUInt8, False)]

for name in names + ["animevideov3"]:
    src, out, trial = f"{d}/{name}.onnx", f"{d}/{name}-npu.onnx", f"models/{name}-trial.onnx"
    prep = f"models/{name}-prep.onnx"
    best = 0.0
    try:
        if not qnn_preprocess_model(src, prep):
            prep = src
        print(f"PREP {name}: {psnr(src, prep):.1f} дБ", flush=True)
    except Exception as e:
        print(f"PREP {name} не удался: {e}", flush=True)
        prep = src
    input_name = onnx.load(prep).graph.input[0].name
    for activation, weight, per_channel in CONFIGS:
        label = f"a={activation.name} w={weight.name} per_channel={per_channel}"
        try:
            quantize(prep, trial, get_qnn_qdq_config(prep, Reader(input_name), activation_type=activation,
                     weight_type=weight, per_channel=per_channel))
            score = psnr(src, trial)
            print(f"QUANT {name} [{label}]: {score:.1f} дБ", flush=True)
            if score > best:
                best = score
                os.replace(trial, out)
        except Exception as e:
            print(f"QUANT {name} [{label}] не удалось: {type(e).__name__}: {str(e)[:200]}", flush=True)
    # плохую копию не кладём в APK: лучше FP16 или CPU
    if best < 30 and os.path.exists(out):
        os.remove(out)
        print(f"::warning::{name}: лучший результат {best:.1f} дБ, версия для NPU не включена", flush=True)

# диагностика: какая операция портит сжатую модель
path = f"{d}/animevideov3.onnx"
types = sorted({n.op_type for n in onnx.load(path).graph.node} - {"Constant"})
for skipped in types:
    try:
        config = get_qnn_qdq_config(path, Reader(onnx.load(path).graph.input[0].name), activation_type=QuantType.QUInt16,
                                    weight_type=QuantType.QUInt8, op_types_to_quantize=[t for t in types if t != skipped])
        quantize(path, "models/diag.onnx", config)
        print(f"DIAG без {skipped}: {psnr(path, 'models/diag.onnx'):.1f} дБ", flush=True)
    except Exception as e:
        print(f"DIAG без {skipped}: {type(e).__name__}: {str(e)[:200]}", flush=True)
