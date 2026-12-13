"""Фиксирует вход 128x128 и заменяет nearest-Resize на Concat + DepthToSpace (для QNN)."""
import sys
import numpy as np
import onnx
import onnxruntime as ort
from onnx import helper, shape_inference
from onnxruntime.tools.onnx_model_utils import fix_output_shapes, make_input_shape_fixed

d = sys.argv[1]
import os

required = [f"general-dn{p}" for p in (0, 25, 50, 75, 100)] + ["animevideov3"]
optional = ["clearreality", "nomosweb", "x2plus", "anime6b", "x4plus", "x4net", "bsrgan"]

def run(model, x):
    s = ort.InferenceSession(model.SerializeToString(), providers=["CPUExecutionProvider"])
    return s.run(None, {s.get_inputs()[0].name: x})[0]

x = np.random.default_rng(0).random((1, 3, 128, 128), dtype=np.float32)


def fix(name):
    path = f"{d}/{name}.onnx"
    model = onnx.load(path)
    make_input_shape_fixed(model.graph, model.graph.input[0].name, [1, 3, 128, 128])
    fix_output_shapes(model)
    expected = run(model, x)
    inferred = shape_inference.infer_shapes(model, data_prop=True).graph
    shapes = {v.name: [dim.dim_value for dim in v.type.tensor_type.shape.dim]
              for v in list(inferred.value_info) + list(inferred.input) + list(inferred.output)}
    nodes, replaced = [], 0
    for node in model.graph.node:
        if node.op_type != "Resize":
            nodes.append(node)
            continue
        before, after = shapes[node.input[0]], shapes[node.output[0]]
        k = after[2] // before[2]
        assert k > 1 and after[1] == before[1] and after[3] == before[3] * k, (before, after)
        joined = node.output[0] + "_repeat"
        nodes.append(helper.make_node("Concat", [node.input[0]] * (k * k), [joined], name=joined, axis=1))
        nodes.append(helper.make_node("DepthToSpace", [joined], list(node.output), name=joined + "_shuffle",
                                      blocksize=k, mode="DCR"))
        replaced += 1
    del model.graph.node[:]
    model.graph.node.extend(nodes)
    # убираем константы, которые были нужны только для Resize
    used = {i for n in model.graph.node for i in n.input}
    for n in [n for n in model.graph.node if n.op_type == "Constant" and n.output[0] not in used]:
        model.graph.node.remove(n)
    for t in [t for t in model.graph.initializer if t.name not in used]:
        model.graph.initializer.remove(t)
    onnx.checker.check_model(model)
    diff = float(np.abs(run(model, x) - expected).max())
    assert diff < 1e-4, (name, replaced, diff)
    onnx.save(model, path)
    ops = sorted({n.op_type for n in model.graph.node})
    print(f"NPUFIX {name}: заменено Resize: {replaced}, расхождение {diff:.6f}, операции {ops}", flush=True)


for name in required + optional:
    if (name in optional or os.environ.get("ONLY")) and not os.path.exists(f"{d}/{name}.onnx"):
        continue
    try:
        fix(name)
    except Exception as e:
        if name in required:
            raise
        # модель остаётся как есть: для CPU и GPU она годится
        print(f"::warning::{name}: не подготовлена для NPU: {type(e).__name__}: {str(e)[:300]}", flush=True)
