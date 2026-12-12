"""Local, stateless ONNX inference. One JSON request per line on private child pipes."""
import json
from pathlib import Path
import sys

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

ort.disable_telemetry_events()
options = ort.SessionOptions()
options.intra_op_num_threads = 2
options.inter_op_num_threads = 1
root = Path(sys.argv[1])


def load(folder, file):
    tokenizer = Tokenizer.from_file(str(root / folder / 'tokenizer.json'))
    tokenizer.enable_truncation(max_length=512)
    tokenizer.enable_padding(pad_id=1, pad_token='<pad>')
    model = ort.InferenceSession(str(root / folder / file), options, providers=['CPUExecutionProvider'])

    def evaluate(pairs):
        tokens = tokenizer.encode_batch(pairs)
        inputs = dict(input_ids=np.array([t.ids for t in tokens], dtype=np.int64),
                      attention_mask=np.array([t.attention_mask for t in tokens], dtype=np.int64),
                      token_type_ids=np.array([t.type_ids for t in tokens], dtype=np.int64))
        output = model.run(None, {i.name: inputs[i.name] for i in model.get_inputs()})[0]
        return output, inputs['attention_mask']
    return evaluate


embed = load('e5', 'model_quantized.onnx')
rank = load('rerank', 'model_qint8_arm64.onnx')


def infer(req):
    if 'documents' in req:
        scores = []
        docs = req['documents']
        for i in range(0, len(docs), 4):
            logits, _ = rank([(req['query'], doc) for doc in docs[i:i+4]])
            scores.extend(logits.flatten().tolist())
        return scores
    output, mask = embed([req['text']])
    pooled = (output * mask[..., None]).sum(axis=1)[0]
    return (pooled / np.linalg.norm(pooled)).tolist()


for line in sys.stdin:
    try:
        print(json.dumps(infer(json.loads(line)), allow_nan=False), flush=True)
    except Exception:
        print('null', flush=True)
