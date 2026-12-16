"""Конвертирует официальные веса в ONNX (вход 1x3x128x128) и сверяет результат с PyTorch."""
import os
import sys
import urllib.request
import numpy as np
import onnxruntime as ort
import torch
from spandrel import ModelLoader

ESR = "https://github.com/xinntao/Real-ESRGAN/releases/download"
KAIR = "https://github.com/cszn/KAIR/releases/download/v1.0"
MODELS = {
    "animevideov3": f"{ESR}/v0.2.5.0/realesr-animevideov3.pth",
    "x4plus": f"{ESR}/v0.1.0/RealESRGAN_x4plus.pth",
    "x4net": f"{ESR}/v0.1.1/RealESRNet_x4plus.pth",
    "x2plus": f"{ESR}/v0.2.1/RealESRGAN_x2plus.pth",
    "anime6b": f"{ESR}/v0.2.2.4/RealESRGAN_x4plus_anime_6B.pth",
    "bsrgan": f"{KAIR}/BSRGAN.pth",
    "scunet": f"{KAIR}/scunet_color_real_psnr.pth",
    "swinir_s": "https://github.com/JingyunLiang/SwinIR/releases/download/v0.0/002_lightweightSR_DIV2K_s64w8_SwinIR-S_x4.pth",
    # фото-модели полегче: быстрее x4plus, но без "пластика" General v3
    "clearreality": "https://huggingface.co/Kim2091/ClearRealityV1/resolve/main/4x-ClearRealityV1.pth",
    "nomosweb": "https://github.com/Phhofm/models/releases/download/4xNomosWebPhoto_RealPLKSR/4xNomosWebPhoto_RealPLKSR.pth",
}


def unshuffle(input, downscale_factor):
    """pixel_unshuffle свёрткой с шагом r: NPU не умеет перестановки шестимерных тензоров."""
    x, r = input, downscale_factor
    c = x.shape[1]
    kernel = torch.eye(r * r, dtype=x.dtype).reshape(r * r, 1, r, r).repeat(c, 1, 1, 1)
    return torch.nn.functional.conv2d(x, kernel, stride=r, groups=c)


def group_norm(x, m):
    """GroupNorm обычной арифметикой: InstanceNormalization, в который его пишет экспортёр, NPU не собирает."""
    _, c, h, w = (int(v) for v in x.shape)
    g = m.num_groups
    y = x.reshape(1, g, c // g * h, w)
    y = y - y.mean(dim=[2, 3], keepdim=True)
    y = y * torch.rsqrt((y * y).mean(dim=[2, 3], keepdim=True) + m.eps)
    return y.reshape(1, c, h, w) * m.weight.reshape(1, c, 1, 1) + m.bias.reshape(1, c, 1, 1)


def mish(x):
    """Та же Mish без Softplus, которого нет на Hexagon v69: tanh(ln(1+e^x)) = (1-q*q)/(1+q*q), q = 1-sigmoid(x)."""
    q = 1 - torch.sigmoid(x)
    return x * (1 - q * q) / (1 + q * q)


def simplify(model):
    """Переписывает в RealPLKSR всё, что NPU не берёт: GroupNorm, запись в срез и repeat_interleave."""
    for m in model.modules():
        if isinstance(m, torch.nn.GroupNorm):
            m.forward = lambda x, m=m: group_norm(x, m)
        if isinstance(m, torch.nn.Mish):
            m.forward = mish
        if type(m).__name__ == "PLKConv2d":
            m.forward = lambda x, m=m: torch.cat([m.conv(x[:, :m.idx]), x[:, m.idx:]], dim=1)
    if type(model).__name__ == "RealPLKSR":
        n = model.repeat_op.keywords["repeats"]

        def repeat(x):
            # повтор каждого канала n раз склейкой срезов
            return torch.cat([x[:, c:c + 1] for c in range(x.shape[1]) for _ in range(n)], dim=1)

        model.repeat_op = repeat


native_unshuffle = (torch.pixel_unshuffle, torch.nn.functional.pixel_unshuffle)
out_dir = sys.argv[1]
failed = []
# для быстрой проверки можно взять только часть моделей: ONLY=a,b
# в приложении нужны только эти две модели (быстрая general собирается blend.py)
only = os.environ.get("ONLY", "animevideov3,nomosweb").split(",")
for name, url in MODELS.items():
    if only and name not in only:
        continue
    try:
        path = f"models/{name}.pth"
        urllib.request.urlretrieve(url, path)
        model = ModelLoader(device="cpu").load_from_file(path).model.eval()
        x = torch.from_numpy(np.random.default_rng(0).random((1, 3, 128, 128), dtype=np.float32))
        with torch.no_grad():
            expected = model(x).numpy()
            # в ONNX пишем с заменой, а сверяем с исходным вычислением выше
            torch.pixel_unshuffle = torch.nn.functional.pixel_unshuffle = unshuffle
            simplify(model)
            target = f"{out_dir}/{name}.onnx"
            torch.onnx.export(model, x, target, opset_version=17, input_names=["input"],
                              output_names=["output"], dynamo=False)
            torch.pixel_unshuffle, torch.nn.functional.pixel_unshuffle = native_unshuffle
        got = ort.InferenceSession(target, providers=["CPUExecutionProvider"]).run(None, {"input": x.numpy()})[0]
        diff = float(np.abs(got - expected).mean())
        assert got.shape == expected.shape and diff < 0.005, f"расхождение {diff}"
        print(f"OK {name}: выход {got.shape[-1]}, расхождение {diff:.6f}", flush=True)
    except Exception as e:
        if os.path.exists(f"{out_dir}/{name}.onnx"):
            os.remove(f"{out_dir}/{name}.onnx")
        failed.append(name)
        print(f"::warning::модель {name} не конвертирована: {type(e).__name__}: {e}", flush=True)
# приложение покажет только те модели, что есть, но обязательные должны быть
# nomosweb не обязательна: без неё «Медленно» берёт другую модель
assert "animevideov3" not in failed, failed
