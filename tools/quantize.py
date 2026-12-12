"""Фиксирует вход 128x128 и делает INT8/16-версии компактных моделей для NPU."""
import io
import sys
import urllib.request
import numpy as np
import onnx
import onnxruntime as ort
from onnxruntime.quantization import CalibrationDataReader, QuantType, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config, qnn_preprocess_model
from onnxruntime.tools.onnx_model_utils import fix_output_shapes, make_input_shape_fixed
from PIL import Image

d = sys.argv[1]
names = [f"general-dn{p}" for p in (0, 25, 50, 75, 100)]
for name in names:
    m = onnx.load(f"{d}/{name}.onnx")
    make_input_shape_fixed(m.graph, m.graph.input[0].name, [1, 3, 128, 128])
    fix_output_shapes(m)
    onnx.save(m, f"{d}/{name}.onnx")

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

for name in names + ["animevideov3"]:
    try:
        src, prep, out = f"{d}/{name}.onnx", f"models/{name}-prep.onnx", f"{d}/{name}-npu.onnx"
        if not qnn_preprocess_model(src, prep):
            prep = src
        input_name = onnx.load(prep).graph.input[0].name
        quantize(prep, out, get_qnn_qdq_config(prep, Reader(input_name),
                 activation_type=QuantType.QUInt16, weight_type=QuantType.QUInt8))
        mse = np.mean([(run(src, t).clip(0, 1) - run(out, t).clip(0, 1)) ** 2 for t in tiles[::6]])
        print(f"QUANT {name}: PSNR к оригиналу {10 * np.log10(1 / max(mse, 1e-12)):.1f} дБ", flush=True)
    except Exception as e:
        print(f"::warning::квантование {name} не удалось: {type(e).__name__}: {e}", flush=True)
