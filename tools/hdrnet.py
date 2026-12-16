"""ExpandNet (LDR -> HDR) для приложения: ONNX 1x3x540x960 без SELU, Expand и записи в срезы.

Запуск: python tools/hdrnet.py <куда писать> <клон dmarnerides/hdr-expandnet>
"""
import os
import sys

import numpy as np
import onnxruntime as ort
import torch
from torch.nn import functional as F

out_dir, repo = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
H, W = 540, 960
sys.path.insert(0, repo)
from model import ExpandNet  # noqa: E402

net = ExpandNet()
net.load_state_dict(torch.load(os.path.join(repo, "weights.pth"), map_location="cpu"))
net.eval()

SCALE, ALPHA = 1.0507009873554805, 1.6732632423543772


def selu(x):
    """SELU обычной арифметикой: relu + exp, без отдельной операции Selu, которой может не быть на NPU."""
    r = torch.relu(x)
    return SCALE * (r + ALPHA * (torch.exp(x - r) - 1))


for m in net.modules():
    if isinstance(m, torch.nn.SELU):
        m.forward = selu


class Wrapped(torch.nn.Module):
    """Тот же ExpandNet, но глобальный вектор не растягивается в 540x960, а прибавляется как смещение:
    свёртка 1x1 по склейке каналов равна сумме трёх свёрток по частям, глобальная часть постоянна по кадру."""

    def __init__(self, n):
        super().__init__()
        self.n = n
        first = n.end_net[0][0]
        self.first = first
        self.last = n.end_net[1]

    def forward(self, x):
        n = self.n
        local = n.local_net(x)
        mid = n.mid_net(x)
        small = F.interpolate(x, (256, 256), mode="bilinear", align_corners=False)
        glob = n.glob_net(small)
        w = self.first.weight
        y = F.conv2d(local, w[:, :128]) + F.conv2d(mid, w[:, 128:192])
        y = y + F.conv2d(glob, w[:, 192:], self.first.bias)
        return torch.sigmoid(self.last(selu(y)))


wrapper = Wrapped(net).eval()
x = torch.from_numpy(np.random.default_rng(0).random((1, 3, H, W), dtype=np.float32))
with torch.no_grad():
    # эталон: исходная сеть, но с той же арифметической SELU, она эквивалентна nn.SELU
    expected = net(x).numpy()
    ours = wrapper(x).numpy()
    print(f"HDR: расхождение переписанной сети с исходной {np.abs(ours - expected).max():.2e}", flush=True)
    assert np.abs(ours - expected).max() < 1e-3
    os.makedirs(out_dir, exist_ok=True)
    target = os.path.join(out_dir, "hdrnet.onnx")
    torch.onnx.export(wrapper, x, target, opset_version=17, input_names=["input"], output_names=["output"],
                      dynamo=False)
got = ort.InferenceSession(target, providers=["CPUExecutionProvider"]).run(None, {"input": x.numpy()})[0]
diff = float(np.abs(got - expected).max())
print(f"HDR: ONNX {got.shape}, макс. расхождение {diff:.2e}, {os.path.getsize(target) / 1e6:.1f} МБ", flush=True)
assert got.shape == (1, 3, H, W) and diff < 1e-2, diff
ops = sorted({n.op_type for n in __import__("onnx").load(target).graph.node})
print("HDR: операции", ops, flush=True)
