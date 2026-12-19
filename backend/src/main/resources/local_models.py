"""Private, offline file adapter. Executed by Java with an isolated Python interpreter."""
import sys
import json
import subprocess
import os
from pathlib import Path
from zipfile import ZipFile

lab = Path(sys.executable).parents[2]
os.environ.update(MINERU_HOME=str(lab), MINERU_MODEL_SOURCE="local",
                  MINERU_TELEMETRY_DISABLED="1", HF_HUB_OFFLINE="1",
                  MODELSCOPE_OFFLINE="1", GRADIO_ANALYTICS_ENABLED="False",
                  PYTHONUTF8="1", PYTHONDONTWRITEBYTECODE="1")


def parse(source):
    pdf = source.suffix == ".pdf"
    target = source.with_name("result.zip")
    subprocess.run([str(Path(sys.executable).with_name("mineru-kit.exe")), "parse", str(source),
                    "-o", str(target), "--tier", "basic" if pdf else "flash",
                    "--format", "zip"], check=True, stdout=subprocess.DEVNULL)
    with ZipFile(target) as z:
        def read(name):
            entry, = [f for f in z.infolist() if f.filename.split("/")[-1] == name]
            if entry.file_size > 32_000_000:
                raise ValueError("oversized output")
            return z.read(entry).decode("utf-8-sig")

        if not pdf:
            return {"text": read("markdown.md"), "missing": []}
        import pypdfium2 as pdfium
        with pdfium.PdfDocument(str(source)) as document:
            count = len(document)
        pages = {}
        for page in json.loads(read("structured_content.json"))["pages"]:
            index = page["page_idx"]
            if index in pages or not 0 <= index < count:
                raise ValueError("page mismatch")
            content = [b.get("content") for b in page["blocks"]]
            pages[index] = "\n".join(x for x in content if isinstance(x, str) and x.strip())
        missing = [i+1 for i in range(count) if not pages.get(i)]
        return {"text": "\n\n".join(f"# 第 {i+1} 页\n\n{pages[i]}" for i in range(count)
                                    if pages.get(i)), "missing": missing}


def embed(source):
    import numpy as np
    import onnxruntime as ort
    from tokenizers import Tokenizer
    root = lab / "rag-graph-c/retrieval/model-cache/5617a9f61b028005a4858fdac845db406aefb181/onnx"
    tokenizer = Tokenizer.from_file(str(root / "tokenizer.json"))
    tokenizer.enable_truncation(max_length=512)
    tokenizer.enable_padding(pad_id=tokenizer.token_to_id("<pad>"), pad_token="<pad>")
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    session = ort.InferenceSession(str(root / "model.onnx"), options, providers=["CPUExecutionProvider"])
    texts = json.loads(source.read_text(encoding="utf8"))
    vectors = []
    for i in range(0, len(texts), 4):
        batch = tokenizer.encode_batch(texts[i:i+4])
        out, = session.run(["sentence_embedding"], {
            "input_ids": np.array([x.ids for x in batch], dtype=np.int64),
            "attention_mask": np.array([x.attention_mask for x in batch], dtype=np.int64)})
        if out.shape != (len(batch), 1024) or not np.allclose(np.linalg.norm(out, axis=1), 1, atol=1e-5):
            raise ValueError("invalid embeddings")
        vectors.extend(out.tolist())
    return vectors


def ocr(source):
    import base64
    import io
    import numpy as np
    from PIL import Image
    from mineru.model.ocr.pp_ocr_v6_onnx import PPOCRv6ONNX

    root = lab / "models/MinerU-4_models_onnx/OCR/paddleocr"
    engine = PPOCRv6ONNX(str(root / "ch_PP-OCRv6_tiny_det_infer.onnx"),
                        str(root / "ch_PP-OCRv6_small_rec_infer.onnx"),
                        intra_op_num_threads=4)
    result = []
    for data in json.loads(source.read_text(encoding="utf8")):
        try:
            with Image.open(io.BytesIO(base64.b64decode(data, validate=True))) as image:
                if image.width * image.height > 16_000_000:
                    raise ValueError("image too large")
                image.thumbnail((2400, 2400))
                rgba = image.convert("RGBA")
                background = Image.new("RGB", rgba.size, "white")
                background.paste(rgba, mask=rgba.getchannel("A"))
                blocks = engine.ocr(np.asarray(background)[:, :, ::-1].copy())[0] or []
            result.append(" ".join(item[1][0].strip() for item in blocks if item[1][0].strip())[:5_000])
        except (OSError, ValueError, RuntimeError):
            result.append("")
    return result


if __name__ == "__main__":
    path = Path(sys.argv[1]).resolve()
    result = {".json": embed, ".ocr": ocr}.get(path.suffix, parse)(path)
    path.with_name("output.json").write_text(json.dumps(result, ensure_ascii=False, allow_nan=False), encoding="utf8")
