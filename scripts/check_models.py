# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

"""Optional CPU smoke test for the model interfaces used by Rotateyes.

Run with the host-only dependencies listed in docs/audit-0.7.0.md.
Uses synthetic inputs and the same local assets that verify.sh checks in both APKs.
"""

from pathlib import Path

import ncnn
import numpy as np
from ai_edge_litert.interpreter import Interpreter

MODELS = Path(__file__).resolve().parents[1] / "app/src/main/assets/models"


def check_litert(filename, edge, output_shapes):
    model = Interpreter(model_path=str(MODELS / filename), num_threads=1)
    model.allocate_tensors()
    (image,) = model.get_input_details()
    expected = (1, edge, edge, 3)
    if tuple(image["shape"]) != expected or image["dtype"] != np.float32:
        raise ValueError(f"{filename} requires a float32 image of shape {expected}")
    model.set_tensor(image["index"], np.zeros(expected, dtype=np.float32))
    model.invoke()
    outputs = [model.get_tensor(item["index"]) for item in model.get_output_details()]
    shapes = sorted(tensor.shape for tensor in outputs)
    if shapes != sorted(output_shapes):
        raise ValueError(f"{filename} has incompatible outputs {shapes}")
    if not all(t.dtype == np.float32 and np.isfinite(t).all() for t in outputs):
        raise ValueError(f"{filename} must produce finite float32 values")
    print(filename, shapes)


def check_yunet():
    net = ncnn.Net()
    net.opt.num_threads = 1
    if net.load_param(str(MODELS / "yunet.ncnn.param")) != 0:
        raise ValueError("Cannot load YuNet parameters")
    if net.load_model(str(MODELS / "yunet.ncnn.bin")) != 0:
        raise ValueError("Cannot load YuNet weights")

    # Input dimensions after padding to a multiple of 32. Each feature level
    # supplies classification, objectness, rectangle and five keypoint pairs.
    for width, height in ((256, 192), (192, 256), (288, 192)):
        pixels = np.full((3, height, width), 128, dtype=np.float32)
        extractor = net.create_extractor()
        if extractor.input("in0", ncnn.Mat(pixels)) != 0:
            raise ValueError("Cannot set YuNet input")
        for level, stride in enumerate((8, 16, 32)):
            anchors = (width // stride) * (height // stride)
            for head, columns in enumerate((1, 1, 4, 10)):
                name = f"out{head * 3 + level}"
                status, output = extractor.extract(name)
                if status != 0 or (output.h, output.w) != (anchors, columns):
                    raise ValueError(f"Invalid YuNet output {name} at {width}x{height}")
                if not np.isfinite(output.numpy()).all():
                    raise ValueError(f"Non-finite YuNet output {name}")
        print(f"YuNet {width}x{height} passed all 12 output checks")


if __name__ == "__main__":
    check_litert("blaze_face_short_range.tflite", 128, [(1, 896, 16), (1, 896, 1)])
    check_litert("face_landmarks_detector.tflite", 256, [(1, 1, 1, 478 * 3), (1, 1, 1, 1), (1, 1)])
    check_yunet()
