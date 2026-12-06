"""Express N7 Prior's one-pixel edge replication with LiteRT GPU operators."""

import argparse
from pathlib import Path

import flatbuffers
import numpy as np
from ai_edge_litert import schema_py_generated as schema


def convert(data):
    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(data, 0))
    graph, = model.subgraphs

    def op_code(code):
        for index, item in enumerate(model.operatorCodes):
            if item.builtinCode == code:
                return index
        item = schema.OperatorCodeT()
        item.builtinCode = item.deprecatedBuiltinCode = code
        model.operatorCodes.append(item)
        return len(model.operatorCodes) - 1

    def tensor(shape, name, values=None):
        item = schema.TensorT()
        item.name = name
        item.shape = shape
        item.type = schema.TensorType.FLOAT32
        if values is not None:
            buffer = schema.BufferT()
            buffer.data = np.asarray(values, dtype="<i4").view(np.uint8)
            item.buffer = len(model.buffers)
            item.type = schema.TensorType.INT32
            model.buffers.append(buffer)
        graph.tensors.append(item)
        return len(graph.tensors) - 1

    def op(code, inputs, output, kind, options):
        item = schema.OperatorT()
        item.opcodeIndex = op_code(code)
        item.inputs = inputs
        item.outputs = [output]
        item.builtinOptionsType = kind
        item.builtinOptions = options
        return item

    def replicate_axis(source, output, axis):
        shape = list(graph.tensors[source].shape)
        edge = shape.copy()
        edge[axis] = 1
        result = []
        endpoints = []
        for offset in (0, shape[axis] - 1):
            start = [0, 0, 0, 0]
            start[axis] = offset
            name = f"edge_{source}_{axis}_{offset}"
            endpoints.append(tensor(edge, name))
            result.append(op(schema.BuiltinOperator.SLICE,
                             [source, tensor([4], name + "_start", start), tensor([4], name + "_size", edge)],
                             endpoints[-1], schema.BuiltinOptions.SliceOptions, schema.SliceOptionsT()))
        options = schema.ConcatenationOptionsT()
        options.axis = axis
        result.append(op(schema.BuiltinOperator.CONCATENATION, [endpoints[0], source, endpoints[1]], output,
                         schema.BuiltinOptions.ConcatenationOptions, options))
        return result

    operators = []
    changed = 0
    for item in graph.operators:
        if model.operatorCodes[item.opcodeIndex].builtinCode != schema.BuiltinOperator.MIRROR_PAD:
            operators.append(item)
            continue
        source, padding = item.inputs
        output, = item.outputs
        pad = np.frombuffer(model.buffers[graph.tensors[padding].buffer].data, dtype="<i4").tolist()
        if item.builtinOptions.mode != schema.MirrorPadMode.SYMMETRIC or pad != [0, 0, 1, 1, 1, 1, 0, 0]:
            raise ValueError("Unexpected padding in the N7 Prior graph")
        batch, height, width, channels = graph.tensors[source].shape
        horizontal = tensor([batch, height, width + 2, channels], f"horizontal_pad_{source}")
        operators.extend(replicate_axis(source, horizontal, 2))
        operators.extend(replicate_axis(horizontal, output, 1))
        changed += 1
    if changed == 0:
        raise ValueError("No edge replication operators found")
    graph.operators = operators
    builder = flatbuffers.Builder(len(data) + 65536)
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    return builder.Output()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.write_bytes(convert(args.source.read_bytes()))
