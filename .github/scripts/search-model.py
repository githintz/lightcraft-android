#!/usr/bin/env python3
"""Makes the three files for searching photos by words (ROADMAP, "Search by words") from the ONNX files of
SigLIP 2 base (Apache-2.0): huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX, revision dedd1e35.

    make.py <folder with vision_model.onnx, text_model_fp16.onnx and tokenizer.json> <folder for the results>

The 8-bit files offered there are no good (their pictures come out only 73 % like the full model's): four steps have a
few very large values that 8 bits can't hold. They stay as they are here, and the result is as good as the full model.
search-pieces.bin is the list of word pieces out of tokenizer.json, zlib-packed: "LCWL1\n", how many (4 bytes, big-endian), then
each piece in the order of its number, as one byte with its length and its UTF-8 bytes.
Needs: onnx, onnxruntime, numpy.
"""
import json, os, struct, sys, zlib
import numpy as np, onnx
from onnx import numpy_helper
from onnxruntime.quantization import QuantType, quantize_dynamic
from onnxruntime.quantization.matmul_nbits_quantizer import MatMulNBitsQuantizer

KEEP = [f"/vision_model/encoder/layers.{n}/mlp/fc2/MatMul" for n in (5, 9, 6, 10)]


def pictures(src, out):
    quantize_dynamic(src, out, per_channel=True, weight_type=QuantType.QInt8, op_types_to_quantize=["MatMul"],
                     nodes_to_exclude=KEEP, extra_options={"MatMulConstBOnly": True})


def words(src, out):
    m = onnx.load(src)
    version = next(o.version for o in m.opset_import if o.domain in ("", "ai.onnx"))
    # everything in full numbers first, then the multiplications and the word table in 4 bits
    for x in m.graph.initializer:
        if x.data_type == onnx.TensorProto.FLOAT16:
            x.CopyFrom(numpy_helper.from_array(numpy_helper.to_array(x).astype(np.float32), x.name))
    for n in m.graph.node:
        for a in n.attribute:
            if n.op_type == "Cast" and a.name == "to" and a.i == onnx.TensorProto.FLOAT16:
                a.i = onnx.TensorProto.FLOAT
            if n.op_type in ("Constant", "ConstantOfShape") and a.type == onnx.AttributeProto.TENSOR and a.t.data_type == onnx.TensorProto.FLOAT16:
                a.t.CopyFrom(numpy_helper.from_array(numpy_helper.to_array(a.t).astype(np.float32), a.t.name))
    del m.graph.value_info[:]
    for o in m.graph.output:
        o.type.tensor_type.elem_type = onnx.TensorProto.FLOAT
    q = MatMulNBitsQuantizer(m, block_size=32, is_symmetric=True, accuracy_level=4, op_types_to_quantize=("MatMul", "Gather"))
    q.process()
    for o in q.model.model.opset_import:  # (raised by the tool, though nothing in the file needs it, and older steps don't fit it)
        if o.domain in ("", "ai.onnx"):
            o.version = version
    q.model.save_model_to_file(out)


def pieces(src, out):
    with open(src, encoding="utf-8") as f:
        vocab = json.load(f)["model"]["vocab"]
    names = [None] * len(vocab)
    for piece, number in vocab.items():
        names[number] = piece.encode()
    assert all(n is not None and len(n) < 256 for n in names)
    raw = b"LCWL1\n" + struct.pack(">I", len(names)) + b"".join(bytes([len(n)]) + n for n in names)
    with open(out, "wb") as f:
        f.write(zlib.compress(raw, 9))


if __name__ == "__main__":
    src, out = sys.argv[1:3]
    os.makedirs(out, exist_ok=True)
    pictures(os.path.join(src, "vision_model.onnx"), os.path.join(out, "search-pictures.onnx"))
    words(os.path.join(src, "text_model_fp16.onnx"), os.path.join(out, "search-words.onnx"))
    pieces(os.path.join(src, "tokenizer.json"), os.path.join(out, "search-pieces.bin"))
    for f in sorted(os.listdir(out)):
        print(f, os.path.getsize(os.path.join(out, f)))
