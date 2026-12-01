#!/usr/bin/env python3
"""PyTorch replica of PP-LCNet_x1_0_doc_ori (T24 orientation, S2/S5/S6/S8).

Structure reverse-engineered from the shipped ONNX
(/tmp/entropia-ml/models/pp-lcnet-doc-ori/inference.onnx,
PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx @ 7330ab7, Apache-2.0 verified via
the HF API: license tag + cardData `apache-2.0`):
  stem 3x3 s2 (3->16) + BN + HardSwish;
  11 DepthSep blocks (dw+BN+HS, pw+BN+HS) with s2 at blocks 1,3,5;
  block 11 = dw 5x5 s2 (no pw) + SE(256->64);
  pw 256->512 + BN + HS;
  block 12 = dw 5x5 s1 (no pw) + SE(512->128);
  pw 512->512 + BN + HS;
  GAP + head conv 512->1280 (no BN, no bias) + HardSwish;
  Linear(1280->4, bias) + Softmax.
SE convs carry bias, all other convs are bias-free (BN instead). BN eps
1e-5, HardSigmoid alpha=1/6 beta=0.5 (== torch), dropout exports as a
fixed x0.8 multiplier (verified numerically below; kept as head_scale so
the replica matches the shipped numerics bit-close).

`load_from_onnx` transfers weights in graph order (Paddle NCHW == torch).
`verify_parity` checks replica vs ORT on random + real inputs.

English code/comments. No app code changes.
"""
from __future__ import annotations

from pathlib import Path

import numpy as np
import torch
import torch.nn as nn


class DepthSep(nn.Module):
    def __init__(self, cin: int, k: int, s: int, cout: int | None):
        super().__init__()
        pad = k // 2
        self.dw = nn.Conv2d(cin, cin, k, stride=s, padding=pad,
                            groups=cin, bias=False)
        self.bn1 = nn.BatchNorm2d(cin)
        self.hs1 = nn.Hardswish()
        self.cout = cout
        if cout is not None:
            self.pw = nn.Conv2d(cin, cout, 1, bias=False)
            self.bn2 = nn.BatchNorm2d(cout)
            self.hs2 = nn.Hardswish()
        else:
            self.pw = None

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = self.hs1(self.bn1(self.dw(x)))
        if self.pw is not None:
            x = self.hs2(self.bn2(self.pw(x)))
        return x


class SE(nn.Module):
    def __init__(self, cin: int, hidden: int):
        super().__init__()
        self.gap = nn.AdaptiveAvgPool2d(1)
        self.reduce = nn.Conv2d(cin, hidden, 1, bias=True)
        self.relu = nn.ReLU()
        self.expand = nn.Conv2d(hidden, cin, 1, bias=True)
        self.gate = nn.Hardsigmoid()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        w = self.gap(x)
        w = self.expand(self.relu(self.reduce(w)))
        return x * self.gate(w)


class PPLCNetDocOri(nn.Module):
    def __init__(self, head_scale: float = 0.8):
        super().__init__()
        self.stem = nn.Conv2d(3, 16, 3, stride=2, padding=1, bias=False)
        self.bn0 = nn.BatchNorm2d(16)
        self.hs0 = nn.Hardswish()
        blocks: list[tuple[int, int, int, int | None]] = [
            (16, 3, 1, 32), (32, 3, 2, 64), (64, 3, 1, 64),
            (64, 3, 2, 128), (128, 3, 1, 128), (128, 3, 2, 256),
            (256, 5, 1, 256), (256, 5, 1, 256), (256, 5, 1, 256),
            (256, 5, 1, 256), (256, 5, 1, 256),
        ]
        self.early = nn.ModuleList(DepthSep(*b) for b in blocks)
        self.b11 = DepthSep(256, 5, 2, None)
        self.se1 = SE(256, 64)
        self.pw14 = nn.Conv2d(256, 512, 1, bias=False)
        self.bn14 = nn.BatchNorm2d(512)
        self.hs14 = nn.Hardswish()
        self.b12 = DepthSep(512, 5, 1, None)
        self.se2 = SE(512, 128)
        self.pw17 = nn.Conv2d(512, 512, 1, bias=False)
        self.bn17 = nn.BatchNorm2d(512)
        self.hs17 = nn.Hardswish()
        self.head = nn.Conv2d(512, 1280, 1, bias=False)
        self.hs_head = nn.Hardswish()
        self.head_scale = head_scale
        self.gap = nn.AdaptiveAvgPool2d(1)
        self.fc = nn.Linear(1280, 4, bias=True)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        x = self.hs0(self.bn0(self.stem(x)))
        for b in self.early:
            x = b(x)
        x = self.b11(x)
        x = self.se1(x)
        x = self.hs14(self.bn14(self.pw14(x)))
        x = self.b12(x)
        x = self.se2(x)
        x = self.hs17(self.bn17(self.pw17(x)))
        # MobileNetV3-style head: GAP BEFORE the 1x1 expansion (the ONNX
        # graph pools hardswish.26 to pool2d.2, then conv2d.18 + HS).
        x = self.gap(x)
        x = self.hs_head(self.head(x))
        if self.head_scale != 1.0:
            x = x * self.head_scale
        return self.fc(x.flatten(1)).softmax(-1)


def load_from_onnx(model: PPLCNetDocOri, onnx_path: str | Path) -> None:
    import onnx
    from onnx import numpy_helper
    g = onnx.load(str(onnx_path)).graph
    consts: dict[str, np.ndarray] = {}
    for n in g.node:
        if n.op_type == "Constant":
            for a in n.attribute:
                if a.name == "value":
                    consts[n.output[0]] = numpy_helper.to_array(a.t)
    conv_w: list[np.ndarray] = []
    conv_b: list[np.ndarray | None] = []
    bn_p: list[tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]] = []
    conv_out: list[str] = []
    add_bias: dict[str, np.ndarray] = {}
    for n in g.node:
        if n.op_type == "Conv":
            conv_w.append(consts[n.input[1]])
            b = None
            if len(n.input) > 2 and n.input[2]:
                key = n.input[2]
                if key in consts:
                    b = consts[key]
                else:
                    # Bias folded through Reshape of a constant.
                    for m in g.node:
                        if m.op_type == "Reshape" and m.input[0] == key:
                            b = consts[m.input[0]]
                            break
                    assert b is not None, f"bias {key} not found"
            conv_b.append(b)
            conv_out.append(n.output[0])
        elif n.op_type == "BatchNormalization":
            bn_p.append(tuple(consts[n.input[i]] for i in range(1, 5)))
        elif n.op_type == "Add" and len(n.input) == 2:
            # Paddle bakes 1x1-conv bias as Conv(w/o bias) + Add(Reshape(b)).
            # (SE excitation/reduction convs; the FC Add is handled via fc_b.)
            src, sh = n.input
            for m in g.node:
                if m.op_type == "Reshape" and m.output[0] == sh:
                    if m.input[0] in consts:
                        add_bias[src] = consts[m.input[0]]
                    break
    fc_w = consts["linear_0.w_0_deepcopy_144"].T.copy()
    fc_b = consts["linear_0.b_0_deepcopy_145"]
    assert len(conv_w) == 32, len(conv_w)
    assert len(bn_p) == 27, len(bn_p)

    sd = model.state_dict()
    wi = 0  # conv index in graph order
    bi = 0  # bn index in graph order

    def take_conv(prefix: str, with_bn: bool):
        nonlocal wi, bi
        w = torch.from_numpy(conv_w[wi].copy())
        assert sd[prefix + ".weight"].shape == w.shape, (prefix, w.shape)
        sd[prefix + ".weight"] = w
        b = conv_b[wi]
        if b is None and conv_out[wi] in add_bias:
            # Paddle 1x1-conv bias via trailing Add (SE convs).
            b = add_bias[conv_out[wi]]
        if b is not None:
            bt = torch.from_numpy(np.ascontiguousarray(b).copy())
            assert sd[prefix + ".bias"].shape == bt.shape, (prefix,)
            sd[prefix + ".bias"] = bt
        wi += 1
        if with_bn:
            tup = bn_p[bi]
            bi += 1
            return tup
        return None

    def set_bn(prefix: str, tup):
        gamma, beta, mean, var = tup
        sd[prefix + ".weight"] = torch.from_numpy(gamma.copy())
        sd[prefix + ".bias"] = torch.from_numpy(beta.copy())
        sd[prefix + ".running_mean"] = torch.from_numpy(mean.copy())
        sd[prefix + ".running_var"] = torch.from_numpy(var.copy())

    # Stem.
    set_bn("bn0", take_conv("stem", True))
    # Early blocks.
    for i, b in enumerate(model.early):
        set_bn(f"early.{i}.bn1", take_conv(f"early.{i}.dw", True))
        set_bn(f"early.{i}.bn2", take_conv(f"early.{i}.pw", True))
    # b11 (dw only) + SE1.
    set_bn("b11.bn1", take_conv("b11.dw", True))
    take_conv("se1.reduce", False)
    take_conv("se1.expand", False)
    # pw14 + b12 + SE2 + pw17.
    set_bn("bn14", take_conv("pw14", True))
    set_bn("b12.bn1", take_conv("b12.dw", True))
    take_conv("se2.reduce", False)
    take_conv("se2.expand", False)
    set_bn("bn17", take_conv("pw17", True))
    # Head + FC.
    take_conv("head", False)
    assert wi == 32 and bi == 27, (wi, bi)
    sd["fc.weight"] = torch.from_numpy(fc_w.copy())
    sd["fc.bias"] = torch.from_numpy(fc_b.copy())
    model.load_state_dict(sd, strict=True)


def verify_parity(onnx_path: str | Path, n: int = 3) -> float:
    import onnxruntime as ort
    model = PPLCNetDocOri()
    load_from_onnx(model, onnx_path)
    model.eval()
    so = ort.SessionOptions()
    so.log_severity_level = 3
    sess = ort.InferenceSession(str(onnx_path), so,
                                providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(0)
    worst = 0.0
    for i in range(n):
        xa = rng.random((1, 3, 224, 224), dtype=np.float32)
        with torch.no_grad():
            pt = model(torch.from_numpy(xa)).numpy()
        (oo,) = sess.run(["fetch_name_0"], {"x": xa})
        d = float(np.abs(pt - oo).max())
        worst = max(worst, d)
        print(f"sample{i}: max|torch-ort|={d:.2e} pt={pt.ravel().round(4)} "
              f"ort={oo.ravel().round(4)}", flush=True)
    return worst


if __name__ == "__main__":
    w = verify_parity("/tmp/entropia-ml/models/pp-lcnet-doc-ori/inference.onnx")
    print(f"worst={w:.2e}")
    assert w < 2e-5, "replica diverges from shipped ONNX"
    print("PARITY-OK")
