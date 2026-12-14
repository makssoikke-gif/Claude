"""Depth Anything V2 Small (Apache-2.0) -> ONNX с фиксированным входом 336x252 и INT8/16-копия для NPU."""
import io
import os
import sys
import urllib.request
import numpy as np
import onnx
import onnxruntime as ort
import onnxslim
from onnxruntime.quantization import CalibrationDataReader, QuantType, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config, qnn_preprocess_model
from onnxruntime.tools.onnx_model_utils import make_input_shape_fixed
from PIL import Image

H, W = 336, 252
out = sys.argv[1]
os.makedirs(out, exist_ok=True)
os.makedirs("models", exist_ok=True)
source, fixed, final = "models/source.onnx", "models/fixed.onnx", f"{out}/depth.onnx"
urllib.request.urlretrieve(
    "https://huggingface.co/onnx-community/depth-anything-v2-small/resolve/main/onnx/model.onnx", source)

model = onnx.load(source)
make_input_shape_fixed(model.graph, model.graph.input[0].name, [1, 3, H, W])
onnx.save(model, fixed)
onnxslim.slim(fixed, final)

mean = np.array([0.485, 0.456, 0.406], np.float32)
std = np.array([0.229, 0.224, 0.225], np.float32)
base = "https://raw.githubusercontent.com/xinntao/Real-ESRGAN/master/inputs/"
samples = []
rng = np.random.default_rng(0)
for name in ("0014.jpg", "00003.png", "OST_009.png", "ADE_val_00000114.jpg", "wolf_gray.jpg", "0030.jpg"):
    try:
        image = Image.open(io.BytesIO(urllib.request.urlopen(base + name).read())).convert("RGB")
    except Exception as e:
        print("::warning::нет картинки", name, e)
        continue
    for flip in (False, True):
        for scale in (1.0, 0.7):
            im = image.transpose(Image.FLIP_LEFT_RIGHT) if flip else image
            cw = int(min(im.width, im.height * W / H) * scale)
            ch = int(cw * H / W)
            x, y = rng.integers(0, im.width - cw + 1), rng.integers(0, im.height - ch + 1)
            a = np.asarray(im.crop((x, y, x + cw, y + ch)).resize((W, H)), np.float32) / 255
            samples.append(((a - mean) / std).transpose(2, 0, 1)[None].astype(np.float32))
assert len(samples) >= 12, "мало картинок для проверки"


def run(path, x):
    s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    return s.run(None, {s.get_inputs()[0].name: x})[0]


def similarity(a, b, inputs):
    return min(float(np.corrcoef(run(a, x).ravel(), run(b, x).ravel())[0, 1]) for x in inputs)


shape = run(final, samples[0]).shape
assert shape[-2:] == (H, W), shape
score = similarity(source, final, samples[:3])
print(f"FIXED: корреляция с исходной {score:.5f}", flush=True)
assert score > 0.99


class Reader(CalibrationDataReader):
    def __init__(self, name):
        self.data = iter([{name: x} for x in samples])

    def get_next(self):
        return next(self.data, None)


# копия для NPU необязательна: без неё приложение возьмёт GPU или CPU
try:
    prep, trial = "models/prep.onnx", "models/npu.onnx"
    if not qnn_preprocess_model(final, prep):
        prep = final
    name = onnx.load(prep).graph.input[0].name
    best = 0.0
    # сначала обычное сжатие, затем по каналам: оно точнее для трансформера
    for per_channel in (False, True):
        config = get_qnn_qdq_config(prep, Reader(name), activation_type=QuantType.QUInt16,
                                    weight_type=QuantType.QUInt8, per_channel=per_channel)
        quantize(prep, trial, config)
        score = similarity(final, trial, samples[::4])
        print(f"QUANT per_channel={per_channel}: корреляция {score:.5f}", flush=True)
        if score > best and score > 0.97:
            best = score
            os.replace(trial, f"{out}/depth-npu.onnx")
        if best > 0.99:
            break
    if not best:
        print("::warning::квантованная копия неточная, не включена", flush=True)
except Exception as e:
    print(f"::warning::квантование не удалось: {type(e).__name__}: {str(e)[:300]}", flush=True)
