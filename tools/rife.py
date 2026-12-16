"""RIFE для приложения: по паре кадров 384x640 считает поток и маску (ONNX, фиксированный размер).

Кадры потом сводятся в полном разрешении на телефоне, поэтому из сети нужны только flow и mask,
а не готовый средний кадр.

Запуск: python tools/rife.py <куда писать> <клон hzwer/Practical-RIFE>
"""
import glob
import os
import shutil
import sys
import urllib.request
import zipfile

import numpy as np
import onnxruntime as ort
import torch

out_dir, repo = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
H, W = 384, 640  # кратно 128, как требует RIFE при scale=1

# первая рабочая ссылка выигрывает; lite быстрее и для телефона достаточна
ZIPS = [
    "https://huggingface.co/anon0077/RIFE-Models/resolve/main/RIFE_v4.25.lite.zip",
    "https://huggingface.co/Bash2X/RIFE-Models/resolve/main/RIFE_v4.25.lite.zip",
    "https://huggingface.co/anon0077/RIFE-Models/resolve/main/RIFE_v4.22.lite.zip",
    "https://huggingface.co/anon0077/RIFE-Models/resolve/main/RIFE_v4.25.zip",
    "https://huggingface.co/anon0077/RIFE-Models/resolve/main/RIFE_v4.22.zip",
]

os.makedirs("models", exist_ok=True)
got = None
for url in ZIPS:
    try:
        path = "models/rife.zip"
        urllib.request.urlretrieve(url, path)
        zipfile.ZipFile(path).extractall("models/rife")
        if glob.glob("models/rife/**/flownet.pkl", recursive=True):
            got = url
            break
        print(f"::warning::в {url} нет flownet.pkl", flush=True)
    except Exception as e:
        print(f"::warning::{url}: {type(e).__name__}: {e}", flush=True)
        shutil.rmtree("models/rife", ignore_errors=True)
assert got, "ни одна ссылка на веса RIFE не открылась"
print("RIFE веса:", got, flush=True)

weights = glob.glob("models/rife/**/flownet.pkl", recursive=True)[0]
src = os.path.dirname(weights)
train_log = os.path.join(repo, "train_log")
os.makedirs(train_log, exist_ok=True)
for f in glob.glob(os.path.join(src, "*.py")) + [weights]:
    shutil.copy(f, train_log)
open(os.path.join(train_log, "__init__.py"), "a").close()

os.chdir(repo)
sys.path.insert(0, repo)
from model.warplayer import warp  # noqa: E402
from train_log.IFNet_HDv3 import IFNet  # noqa: E402

net = IFNet()
state = torch.load(os.path.join(train_log, "flownet.pkl"), map_location="cpu")
state = {k.replace("module.", ""): v for k, v in state.items()}
missing, unexpected = net.load_state_dict(state, strict=False)
print(f"RIFE: не хватает весов {len(missing)}, лишних {len(unexpected)}", flush=True)
assert len(missing) < 4, missing[:8]
net.eval()

blocks = len([k for k in net._modules if k.startswith("block")])
scale_list = [2 ** i for i in range(blocks - 1, -1, -1)]
print("RIFE: блоков", blocks, "масштабы", scale_list, flush=True)

# тестовая пара: гладкая картинка и её сдвиг
rng = np.random.default_rng(1)
base = torch.nn.functional.interpolate(torch.from_numpy(rng.random((1, 3, 24, 40), dtype=np.float32)),
                                       size=(H + 16, W + 16), mode="bilinear", align_corners=False)
img0 = base[:, :, 8:8 + H, 8:8 + W].contiguous()
img1 = base[:, :, 8 - 4:8 - 4 + H, 8 + 6:8 + 6 + W].contiguous()
pair = torch.cat([img0, img1], 1)

with torch.no_grad():
    flow_list, mask, merged = net(pair, 0.5, scale_list)
    flow = flow_list[-1]
    # в одних версиях маска возвращается до sigmoid, в других после: сверяем с готовым кадром
    w0 = warp(img0, flow[:, :2])
    w1 = warp(img1, flow[:, 2:4])
    raw = (w0 * mask + w1 * (1 - mask) - merged[-1]).abs().mean().item()
    sig = torch.sigmoid(mask)
    activated = (w0 * sig + w1 * (1 - sig) - merged[-1]).abs().mean().item()
apply_sigmoid = activated < raw
print(f"RIFE: расхождение маски без sigmoid {raw:.5f}, с sigmoid {activated:.5f}", flush=True)
assert min(raw, activated) < 2e-3, "не получилось воспроизвести готовый кадр из flow и mask"


class FlowMask(torch.nn.Module):
    def __init__(self):
        super().__init__()
        self.net = net

    def forward(self, imgs):
        flow_list, mask, _ = self.net(imgs, 0.5, scale_list)
        m = torch.sigmoid(mask) if apply_sigmoid else mask
        return torch.cat([flow_list[-1], m], 1)


wrapper = FlowMask().eval()
os.makedirs(out_dir, exist_ok=True)
target = os.path.join(out_dir, "rife.onnx")
with torch.no_grad():
    expected = wrapper(pair).numpy()
    torch.onnx.export(wrapper, pair, target, opset_version=17, input_names=["imgs"],
                      output_names=["flowmask"], dynamo=False)
session = ort.InferenceSession(target, providers=["CPUExecutionProvider"])
result = session.run(None, {"imgs": pair.numpy()})[0]
diff = float(np.abs(result - expected).max())
print(f"RIFE: ONNX {result.shape}, макс. расхождение {diff:.5f}, поток: {np.abs(result[0, :4]).mean():.2f} пикс. в среднем",
      flush=True)
assert result.shape == (1, 5, H, W) and diff < 0.05, diff
ops = sorted({n.op_type for n in __import__("onnx").load(target).graph.node})
print("RIFE: операции", ops, flush=True)
print(f"RIFE: {os.path.getsize(target) / 1e6:.1f} МБ", flush=True)
