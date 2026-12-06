"""Compare 32-cell TFLite graphs with the supplied EMA parity fixture."""

import argparse
from pathlib import Path

import numpy as np
from ai_edge_litert.interpreter import Interpreter


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sample", type=Path)
    parser.add_argument("models", type=Path)
    args = parser.parse_args()

    def read(name, frames, channels, size):
        return np.fromfile(args.sample / name, "<f4").reshape(
            frames, channels, size, size).transpose(0, 2, 3, 1).copy()

    def open_model(name):
        model = Interpreter(model_path=str(args.models / (name + ".tflite")), num_threads=1)
        model.allocate_tensors()
        return model

    def invoke(model, tensors):
        for item, values in zip(model.get_input_details(), tensors):
            model.set_tensor(item["index"], values)
        model.invoke()
        return [model.get_tensor(item["index"]) for item in model.get_output_details()]

    frame = open_model("frame")
    inputs = read("frame_inputs.f32", 6, 17, 32)
    confidence = read("confidence_fp32.f32", 7, 3, 32)[1:, ..., :1]
    offsets = read("offset_fp32.f32", 7, 2, 32)[1:]
    checks = [invoke(frame, [inputs[i:i+1]]) for i in range(len(inputs))]
    prior = open_model("prior")
    residual, = invoke(prior, [read("statistics.f32", 1, 18, 128),
                              read("auxiliary.f32", 1, 24, 32)])
    for name, got, expected in (
        ("confidence", np.concatenate([item[0] for item in checks]), confidence),
        ("offset", np.concatenate([item[1] for item in checks]), offsets),
        ("residual", residual, read("residual_fp32.f32", 1, 3, 128)),
    ):
        error = (got - expected).astype(np.float64)
        print(f"{name}: max={np.max(np.abs(error)):.8g}, rms={np.sqrt(np.mean(error**2)):.8g}")
        np.testing.assert_allclose(got, expected, atol=2e-5, rtol=1e-4)


if __name__ == "__main__":
    main()
