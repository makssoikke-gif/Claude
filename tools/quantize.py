"""Делает INT8/16-версии моделей для NPU."""
import io
import os
import sys
import time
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
    def __init__(self, input_name, samples):
        self.data = iter([{input_name: t} for t in samples])
    def get_next(self):
        return next(self.data, None)

def psnr(a_path, b_path, step=6):
    a = ort.InferenceSession(a_path, providers=["CPUExecutionProvider"])
    b = ort.InferenceSession(b_path, providers=["CPUExecutionProvider"])
    def out(s, t):
        return s.run(None, {s.get_inputs()[0].name: t})[0].clip(0, 1)
    mse = np.mean([(out(a, t) - out(b, t)) ** 2 for t in tiles[::step]])
    return 10 * np.log10(1 / max(mse, 1e-12))

# (активации, веса, по каналам)
CONFIGS = [(QuantType.QUInt16, QuantType.QUInt8, False),
           # запасной вариант, если первый не дотянул до порога
           (QuantType.QUInt16, QuantType.QUInt8, True)]

names += ["animevideov3", "clearreality", "nomosweb", "x2plus", "anime6b", "x4plus", "x4net", "bsrgan"]

for name in names:
    src, out, trial = f"{d}/{name}.onnx", f"{d}/{name}-npu.onnx", f"models/{name}-trial.onnx"
    if not os.path.exists(src):
        continue
    started = time.time()
    # тяжёлые модели считаются секундами на плитку, им хватит меньшей выборки
    heavy = os.path.getsize(src) > 8_000_000
    samples, step = (tiles[::3], 12) if heavy else (tiles, 6)
    prep = f"models/{name}-prep.onnx"
    best = 0.0
    try:
        if not qnn_preprocess_model(src, prep):
            prep = src
        print(f"PREP {name}: {psnr(src, prep, step):.1f} дБ", flush=True)
    except Exception as e:
        print(f"PREP {name} не удался: {e}", flush=True)
        prep = src
    input_name = onnx.load(prep).graph.input[0].name
    for activation, weight, per_channel in CONFIGS:
        if best >= 30:
            break
        label = f"a={activation.name} w={weight.name} per_channel={per_channel}"
        try:
            config = get_qnn_qdq_config(prep, Reader(input_name, samples), activation_type=activation,
                                        weight_type=weight, per_channel=per_channel)
            quantize(prep, trial, config)
            score = psnr(src, trial, step)
            print(f"QUANT {name} [{label}]: {score:.1f} дБ", flush=True)
            if score > best:
                best = score
                os.replace(trial, out)
        except Exception as e:
            print(f"QUANT {name} [{label}] не удалось: {type(e).__name__}: {str(e)[:200]}", flush=True)
    print(f"TIME {name}: {time.time() - started:.0f} с", flush=True)
    # плохую копию не кладём в APK: лучше FP16 или CPU
    if best < 30 and os.path.exists(out):
        os.remove(out)
        print(f"::warning::{name}: лучший результат {best:.1f} дБ, версия для NPU не включена", flush=True)

# без этих двух NPU в приложении бесполезен: лучше уронить сборку, чем молча выпустить такой APK
for name in () if os.environ.get("ONLY") else ("general-dn50", "animevideov3"):
    assert os.path.exists(f"{d}/{name}-npu.onnx"), f"нет NPU-версии {name}"
