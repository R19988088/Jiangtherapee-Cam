"""Export the GlassCam EMA as mobile NHWC TFLite graphs."""
import argparse
import math
from pathlib import Path
import sys

import flatbuffers
import numpy as np
import tflite as tf
import torch


class Graph:
    def __init__(self):
        self.b = flatbuffers.Builder(64 * 1024 * 1024)
        self.buffers = [self.buffer(None)]
        self.tensors = []
        self.shapes = []
        self.operators = []
        self.codes = []

    def vector(self, values, offsets=False):
        self.b.StartVector(4, len(values), 4)
        write = self.b.PrependUOffsetTRelative if offsets else self.b.PrependInt32
        for value in reversed(values):
            write(int(value))
        return self.b.EndVector()

    def buffer(self, values):
        data = self.b.CreateByteVector(values.tobytes()) if values is not None else None
        tf.BufferStart(self.b)
        if data is not None:
            tf.BufferAddData(self.b, data)
        return tf.BufferEnd(self.b)

    def tensor(self, shape, values=None, name=None):
        b = self.b
        self.shapes.append(tuple(shape))
        index = len(self.tensors)
        buffer = 0
        dtype = tf.TensorType.FLOAT32
        if values is not None:
            buffer = len(self.buffers)
            self.buffers.append(self.buffer(values))
            if values.dtype.kind == "i":
                dtype = tf.TensorType.INT32
        dims = self.vector(shape)
        label = b.CreateString(name or str(index))
        tf.TensorStart(b)
        tf.TensorAddShape(b, dims)
        tf.TensorAddType(b, dtype)
        tf.TensorAddName(b, label)
        tf.TensorAddBuffer(b, buffer)
        self.tensors.append(tf.TensorEnd(b))
        return index

    def const(self, values, integer=False):
        values = np.asarray(values, dtype="<i4" if integer else "<f4", order="C")
        return self.tensor(values.shape, values)

    def op(self, name, inputs, shape=None, options=None, **fields):
        b = self.b
        output = self.tensor(shape or self.shapes[inputs[0]])
        code = getattr(tf.BuiltinOperator, name)
        if code not in self.codes:
            self.codes.append(code)
        ins, outs = self.vector(inputs), self.vector([output])
        config = None
        if options:
            getattr(tf, options + "Start")(b)
            for key, value in fields.items():
                getattr(tf, options + "Add" + key)(b, value)
            config = getattr(tf, options + "End")(b)
        tf.OperatorStart(b)
        tf.OperatorAddOpcodeIndex(b, self.codes.index(code))
        tf.OperatorAddInputs(b, ins)
        tf.OperatorAddOutputs(b, outs)
        if config is not None:
            tf.OperatorAddBuiltinOptionsType(b, getattr(tf.BuiltinOptions, options))
            tf.OperatorAddBuiltinOptions(b, config)
        self.operators.append(tf.OperatorEnd(b))
        return output

    def conv(self, x, layer, *, scale=1.0, input_order=None, shuffle=1, rgb=False, replicate=False):
        weight = layer.weight.detach().numpy()
        bias = layer.bias.detach().numpy()
        if rgb:
            weight = weight.copy().reshape(3, -1, *weight.shape[1:])
            bias = bias.copy().reshape(3, -1)
            w_green, b_green = weight[0].copy(), bias[0].copy()
            weight = np.stack((w_green + weight[1], w_green, w_green + weight[2])).reshape(layer.weight.shape)
            bias = np.stack((b_green + bias[1], b_green, b_green + bias[2])).reshape(layer.bias.shape)
        if shuffle > 1:
            order = np.arange(len(bias)).reshape(-1, shuffle**2).T.ravel()
            weight, bias = weight[order], bias[order]
        if input_order is not None:
            weight = weight[:, input_order]
        weight = weight * np.asarray(scale).reshape(-1, 1, 1, 1)
        bias = bias * np.asarray(scale).reshape(-1)
        batch, h, w, _ = self.shapes[x]
        k, stride = layer.kernel_size[0], layer.stride[0]
        if replicate:
            dims = self.const([[0, 0], [1, 1], [1, 1], [0, 0]], True)
            x = self.op("MIRROR_PAD", [x, dims], (batch, h + 2, w + 2, self.shapes[x][-1]),
                        "MirrorPadOptions", Mode=tf.MirrorPadMode.SYMMETRIC)
        x = self.op("CONV_2D", [x, self.const(weight.transpose(0, 2, 3, 1)), self.const(bias)],
                    (batch, h // stride, w // stride, len(bias)), "Conv2DOptions",
                    Padding=tf.Padding.SAME if layer.padding[0] and not replicate else tf.Padding.VALID,
                    StrideH=stride, StrideW=stride, DilationHFactor=1, DilationWFactor=1)
        if shuffle > 1:
            x = self.op("DEPTH_TO_SPACE", [x], (batch, h * shuffle, w * shuffle, len(bias) // shuffle**2),
                        "DepthToSpaceOptions", BlockSize=shuffle)
        return x

    def concat(self, *inputs):
        return self.op("CONCATENATION", inputs, (*self.shapes[inputs[0]][:-1],
                       sum(self.shapes[x][-1] for x in inputs)), "ConcatenationOptions", Axis=3)

    def slice(self, x, start, count):
        shape = (*self.shapes[x][:-1], count)
        return self.op("SLICE", [x, self.const([0, 0, 0, start], True), self.const(shape, True)],
                       shape, "SliceOptions")

    def binary(self, kind, x, y):
        return self.op(kind, [x, y], options=kind.title() + "Options")

    def swish(self, x):
        return self.binary("MUL", x, self.op("LOGISTIC", [x]))

    def blocks(self, x, blocks):
        for block in blocks:
            a = self.conv(self.swish(x), block.first)
            a = self.conv(self.swish(a), block.second, scale=block.scale.detach().numpy().reshape(-1))
            x = self.binary("ADD", x, a)
        return x

    def spatial(self, x, step, up=False):
        batch, h, w, channels = self.shapes[x]
        if up:
            h, w = h * step, w * step
            return self.op("RESIZE_BILINEAR", [x, self.const([h, w], True)], (batch, h, w, channels),
                           "ResizeBilinearOptions", HalfPixelCenters=True)
        return self.op("AVERAGE_POOL_2D", [x], (batch, h // step, w // step, channels), "Pool2DOptions",
                       Padding=tf.Padding.VALID, StrideH=step, StrideW=step, FilterHeight=step, FilterWidth=step)

    def unshuffle(self, x, step):
        batch, h, w, channels = self.shapes[x]
        return self.op("SPACE_TO_DEPTH", [x], (batch, h // step, w // step, channels * step**2),
                       "SpaceToDepthOptions", BlockSize=step)

    def film(self, x, condition, layer):
        film = self.conv(condition, layer)
        channels = self.shapes[x][-1]
        gain = self.op("TANH", [self.slice(film, 0, channels)])
        gain = self.binary("ADD", self.binary("MUL", gain, self.const(.25)), self.const(1))
        return self.binary("ADD", self.binary("MUL", x, gain), self.slice(film, channels, channels))

    def finish(self, inputs, outputs, destination):
        b = self.b
        codes = []
        for code in self.codes:
            tf.OperatorCodeStart(b)
            tf.OperatorCodeAddBuiltinCode(b, code)
            tf.OperatorCodeAddDeprecatedBuiltinCode(b, min(code, 127))
            tf.OperatorCodeAddVersion(b, 1)
            codes.append(tf.OperatorCodeEnd(b))
        tensors = self.vector(self.tensors, True)
        operators = self.vector(self.operators, True)
        ins, outs = self.vector(inputs), self.vector(outputs)
        tf.SubGraphStart(b)
        tf.SubGraphAddTensors(b, tensors)
        tf.SubGraphAddOperators(b, operators)
        tf.SubGraphAddInputs(b, ins)
        tf.SubGraphAddOutputs(b, outs)
        sub = tf.SubGraphEnd(b)
        codes = self.vector(codes, True)
        graphs = self.vector([sub], True)
        buffers = self.vector(self.buffers, True)
        tf.ModelStart(b)
        tf.ModelAddVersion(b, 3)
        tf.ModelAddOperatorCodes(b, codes)
        tf.ModelAddSubgraphs(b, graphs)
        tf.ModelAddBuffers(b, buffers)
        b.Finish(tf.ModelEnd(b), file_identifier=b"TFL3")
        destination.write_bytes(b.Output())


def export_frame(net, size, output):
    g = Graph()
    inputs = g.tensor((1, size, size, 17), name="frame")
    x = inputs
    for layer in net.body:
        x = g.conv(x, layer) if isinstance(layer, torch.nn.Conv2d) else g.swish(x)
    x = g.conv(g.swish(x), net.head)
    conf = g.op("LOGISTIC", [g.slice(x, 0, 1)])
    offset = g.binary("MUL", g.op("TANH", [g.slice(x, 1, 2)]), g.const(.5))
    g.finish([inputs], [conf, offset], output)


def export_prior(net, size, output):
    g = Graph()
    stats = g.tensor((1, size * 4, size * 4, 18), name="statistics")
    aux = g.tensor((1, size, size, 24), name="auxiliary")
    condition = g.slice(aux, 12, 4)
    support = g.op("RELU", [g.slice(aux, 8, 3)])
    support = g.binary("MUL", g.op("LOG", [g.binary("ADD", support, g.const(1.))]), g.const(1 / math.log(8)))
    packed = g.concat(g.unshuffle(stats, 4), aux)
    i = np.r_[np.arange(288).reshape(18, 16).T.ravel(), np.arange(288, 312)]
    first = g.conv(packed, net.stem, input_order=i, replicate=True)
    x = first
    skips = []
    for encode, down in zip(net.encode, net.down):
        x = g.blocks(x, encode)
        skips.append(x)
        x = g.conv(x, down)
    x = g.blocks(g.film(x, g.spatial(condition, 16), net.middle_film), net.middle)
    for level in (3, 2, 1, 0):
        x = g.conv(x, net.up[level], scale=.85, shuffle=2)
        x = g.binary("ADD", x, g.binary("MUL", skips[level], g.const(math.sqrt(1 - .85**2))))
        if level:
            x = g.binary("ADD", x, g.conv(g.spatial(support, 2**level), net.support_proj[level - 1]))
        x = g.blocks(x, net.decode[level])
    x = g.conv(g.concat(x, first), net.to_native, shuffle=2)
    gate = g.op("LOGISTIC", [g.conv(g.swish(x), net.gate)])
    evidence = g.conv(g.unshuffle(stats, 2), net.evidence, input_order=np.arange(72).reshape(18, 4).T.ravel())
    x = g.film(g.binary("ADD", x, g.binary("MUL", gate, evidence)), g.spatial(condition, 2, True), net.detail_film)
    x = g.swish(g.binary("ADD", x, g.conv(g.swish(g.conv(g.swish(x), net.detail[0])), net.detail[2])))
    base = g.conv(x, net.head, shuffle=2, rgb=True)
    fine = g.conv(x, net.to_2x, shuffle=2)
    refine = g.conv(g.concat(base, fine, stats), net.refine_2x[0], replicate=True)
    refine = g.conv(g.swish(refine), net.refine_2x[2], rgb=True, replicate=True)
    g.finish([stats, aux], [g.binary("ADD", base, refine)], output)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("bundle", type=Path)
    p.add_argument("destination", type=Path)
    p.add_argument("--cells", type=int, default=320)
    p.add_argument("--checkpoint", type=Path, required=True, help="Export a Fast-steered EMA checkpoint")
    args = p.parse_args()
    assert args.cells >= 16 and args.cells % 16 == 0
    bundle = args.bundle.resolve()
    sys.path.insert(0, str(bundle if (bundle / "n7").is_dir() else bundle / "research"))
    from n7.pipeline import load_checkpoint
    model, _ = load_checkpoint(args.checkpoint)
    if model.sampling != "fast-steered":
        p.error("--checkpoint must use Fast-steered sampling")
    model.eval()
    args.destination.mkdir(parents=True, exist_ok=True)
    export_prior(model.prior, args.cells, args.destination / "prior.tflite")
    export_frame(model.frame_check, args.cells if args.cells == 32 else args.cells + 8, args.destination / "frame.tflite")


if __name__ == "__main__":
    main()
