"""Смешивает веса general и wdn (так же, как denoise_strength в Real-ESRGAN)."""
import sys
import numpy as np
import onnx
from onnx import numpy_helper

strong_path, weak_path, out_dir = sys.argv[1:4]
strong = onnx.load(strong_path)
weak = {t.name: numpy_helper.to_array(t) for t in onnx.load(weak_path).graph.initializer}
assert len(strong.graph.initializer) > 30, "веса не найдены в initializer"
assert {t.name for t in strong.graph.initializer} == set(weak), "модели не совпадают по именам весов"
original = {t.name: numpy_helper.to_array(t).copy() for t in strong.graph.initializer}
for percent in (0, 25, 50, 75, 100):
    s = percent / 100
    for t in strong.graph.initializer:
        a, b = original[t.name], weak[t.name]
        assert a.shape == b.shape, t.name
        if np.issubdtype(a.dtype, np.floating):
            mixed = (s * a + (1 - s) * b).astype(a.dtype)
        else:
            assert np.array_equal(a, b), t.name
            mixed = a
        t.CopyFrom(numpy_helper.from_array(mixed, t.name))
    onnx.save(strong, f"{out_dir}/general-dn{percent}.onnx")
