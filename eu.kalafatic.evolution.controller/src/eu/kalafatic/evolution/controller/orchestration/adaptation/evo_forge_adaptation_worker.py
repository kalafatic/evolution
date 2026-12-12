#!/usr/bin/env python3
"""
EVO Forge isolated adaptation worker.

Protocol: one process per operation, driven by <job-dir>/request.json. The worker
writes <job-dir>/status.json atomically, appends <job-dir>/events.jsonl, and writes
<job-dir>/result.json at termination.

This worker is optional at EVO startup. It never touches the original model
directory and never writes outside the job directory.
"""
from __future__ import annotations

import argparse
import json
import math
import os
import random
import re
import shutil
import signal
import sys
import time
import traceback
import zipfile
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Tuple

STOP = {"pause": False, "cancel": False}
START = time.time()


def now_ms() -> int:
    return int(time.time() * 1000)


def atomic_json(path: Path, obj: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(obj, indent=2, default=str), encoding="utf-8")
    os.replace(tmp, path)


def append_event(job_dir: Path, event: Dict[str, Any]) -> None:
    event.setdefault("ts", now_ms())
    with open(job_dir / "events.jsonl", "a", encoding="utf-8") as f:
        f.write(json.dumps(event, default=str) + "\n")


def read_json(path: Path, default=None):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return default


def status(job_dir: Path, **kw) -> None:
    state = kw.get("state", "RUNNING")
    payload = {
        "protocol": 1,
        "state": state,
        "phase": kw.get("phase", ""),
        "pid": os.getpid(),
        "step": kw.get("step", 0),
        "totalSteps": kw.get("totalSteps", 0),
        "epoch": kw.get("epoch", 0.0),
        "loss": kw.get("loss", -1.0),
        "valLoss": kw.get("valLoss", -1.0),
        "learningRate": kw.get("learningRate", -1.0),
        "gradNorm": kw.get("gradNorm", -1.0),
        "tokensPerSec": kw.get("tokensPerSec", -1.0),
        "vramUsedBytes": kw.get("vramUsedBytes", -1),
        "ramUsedBytes": kw.get("ramUsedBytes", -1),
        "etaSeconds": kw.get("etaSeconds", -1.0),
        "checkpoint": kw.get("checkpoint", ""),
        "message": kw.get("message", ""),
        "updatedAt": now_ms(),
    }
    atomic_json(job_dir / "status.json", payload)


def result(job_dir: Path, **kw) -> None:
    kw.setdefault("state", "COMPLETED")
    atomic_json(job_dir / "result.json", kw)


def finished(job_dir: Path, **kw) -> None:
    result(job_dir, **kw)
    status(job_dir, state=kw.get("state", "COMPLETED"), phase="DONE",
           message=kw.get("message", ""), step=kw.get("step", 0),
           totalSteps=kw.get("totalSteps", 0), loss=kw.get("loss", -1.0),
           valLoss=kw.get("valLoss", -1.0), tokensPerSec=kw.get("tokensPerSec", -1.0),
           checkpoint=kw.get("checkpoint", ""))


def _signal(signum, frame):
    # Java writes pause.request/cancel.request before/with SIGTERM. Default to pause
    # when neither file exists, because a checkpoint is safer than losing progress.
    if (Path(os.environ.get("EVO_JOB_DIR", ".")) / "cancel.request").exists():
        STOP["cancel"] = True
    else:
        STOP["pause"] = True


signal.signal(signal.SIGTERM, _signal)
signal.signal(signal.SIGINT, _signal)


def capability_report() -> Dict[str, Any]:
    out: Dict[str, Any] = {
        "available": False, "python": sys.version.split()[0], "torch": "", "cuda": "",
        "transformers": "", "peft": "", "trl": "", "bitsandbytes": "",
        "gpuName": "", "computeCapabilityMajor": -1, "computeCapabilityMinor": -1,
        "cudaAvailable": False, "bf16": False, "qlora": False, "diagnostic": "",
        "raw": {},
    }
    try:
        import torch
        out["torch"] = torch.__version__
        out["cuda"] = torch.version.cuda or ""
        out["cudaAvailable"] = torch.cuda.is_available()
        if out["cudaAvailable"]:
            props = torch.cuda.get_device_properties(0)
            out["gpuName"] = props.name
            cc = props.major * 10 + props.minor
            out["computeCapabilityMajor"] = props.major
            out["computeCapabilityMinor"] = props.minor
            out["raw"]["archList"] = ",".join(torch.cuda.get_arch_list())
            out["bf16"] = bool(getattr(torch.cuda, "is_bf16_supported", lambda: False)())
            try:
                a = torch.randn(16, 16, device="cuda", dtype=torch.bfloat16) if out["bf16"] else torch.randn(16, 16, device="cuda")
                b = a @ a
                torch.cuda.synchronize()
                out["raw"]["gpuMatmul"] = "PASS"
            except Exception as e:
                out["diagnostic"] = "GPU matmul failed: %s" % e
    except Exception as e:
        out["diagnostic"] = "torch unavailable: %s" % e
        return out
    for name, key in [("transformers", "transformers"), ("peft", "peft"), ("trl", "trl")]:
        try:
            m = __import__(name)
            out[key] = getattr(m, "__version__", "?")
        except Exception as e:
            out["diagnostic"] = (out["diagnostic"] + "; " if out["diagnostic"] else "") + f"{name}: {e}"
    try:
        import bitsandbytes as bnb
        out["bitsandbytes"] = getattr(bnb, "__version__", "?")
        # Do not advertise QLoRA from package presence alone. A real 4-bit
        # quantize/dequantize kernel must succeed on this device.
        try:
            import bitsandbytes.functional as bf
            x = torch.randn(64, 64, device="cuda", dtype=torch.bfloat16)
            q = bf.quantize_4bit(x, quant_type="nf4")
            y = bf.dequantize_4bit(q)
            torch.cuda.synchronize()
            out["qlora"] = bool(y.shape == x.shape)
            out["raw"]["qloraProbe"] = "PASS" if out["qlora"] else "FAIL"
        except Exception as qe:
            out["qlora"] = False
            out["raw"]["qloraProbe"] = "FAIL: " + str(qe)[:300]
    except Exception as e:
        out["diagnostic"] = (out["diagnostic"] + "; " if out["diagnostic"] else "") + f"bitsandbytes: {e}"
    out["available"] = bool(out["torch"] and out["transformers"] and out["peft"] and out["trl"])
    return out


def inspect_model(req: Dict[str, Any], job_dir: Path) -> Dict[str, Any]:
    from transformers import AutoConfig, AutoTokenizer
    model_path = Path(req["modelPath"])
    trust = bool(req.get("remoteCodeApproved", False)) and _requires_remote(model_path)
    cfg = AutoConfig.from_pretrained(str(model_path), trust_remote_code=trust)
    tok = AutoTokenizer.from_pretrained(str(model_path), trust_remote_code=trust)
    sample = "public class Hello { public static void main(String[] a) { System.out.println(\"hi\"); } }"
    ids = tok.encode(sample)
    decoded = tok.decode(ids)
    chat_template = getattr(tok, "chat_template", None)
    return {
        "modelPath": str(model_path),
        "configClass": type(cfg).__name__,
        "modelType": getattr(cfg, "model_type", ""),
        "architectures": getattr(cfg, "architectures", []),
        "vocabSize": getattr(cfg, "vocab_size", 0),
        "hiddenSize": getattr(cfg, "hidden_size", getattr(cfg, "d_model", 0)),
        "numLayers": getattr(cfg, "num_hidden_layers", getattr(cfg, "num_layers", 0)),
        "numHeads": getattr(cfg, "num_attention_heads", getattr(cfg, "num_heads", 0)),
        "torchDtype": str(getattr(cfg, "torch_dtype", "")),
        "tokenizerClass": type(tok).__name__,
        "tokenizerVocab": len(tok),
        "chatTemplate": bool(chat_template),
        "sampleIds": ids[:20],
        "sampleDecoded": decoded[:200],
        "specialTokens": {
            "bos": getattr(tok, "bos_token", None),
            "eos": getattr(tok, "eos_token", None),
            "pad": getattr(tok, "pad_token", None),
            "unk": getattr(tok, "unk_token", None),
        },
        "trustRemoteCode": trust,
    }


def _requires_remote(model_path: Path) -> bool:
    return any((model_path / n).is_file() for n in ("modeling_deepseek.py", "configuration_deepseek.py"))


def read_evodata(path: Path) -> Tuple[Dict[str, Any], List[Dict[str, Any]], List[Dict[str, Any]]]:
    meta: Dict[str, Any] = {}
    train: List[Dict[str, Any]] = []
    val: List[Dict[str, Any]] = []
    with zipfile.ZipFile(path) as z:
        names = set(z.namelist())
        if "metadata.json" in names:
            meta = json.loads(z.read("metadata.json").decode("utf-8"))
        for name, target in (("data.jsonl", train), ("val_data.jsonl", val)):
            if name not in names:
                continue
            with z.open(name) as f:
                for line in f:
                    line = line.decode("utf-8", "replace").strip()
                    if not line:
                        continue
                    try:
                        target.append(json.loads(line))
                    except Exception:
                        pass
    return meta, train, val


def conversation_text(record: Dict[str, Any]) -> str:
    msgs = record.get("messages") or record.get("conversationMessages")
    if msgs:
        return "\n".join(f"{m.get('role','user')}: {m.get('text', m.get('content',''))}" for m in msgs)
    return record.get("text") or ""


def build_samples(tokenizer, records: List[Dict[str, Any]], objective: str,
                  training_format: str, max_seq: int, max_samples: int) -> List[Dict[str, Any]]:
    eos = tokenizer.eos_token
    if eos is None:
        eos = tokenizer.pad_token or ""
    out: List[Dict[str, Any]] = []
    for rec in records[:max_samples]:
        try:
            if objective.upper().startswith("CPT"):
                text = conversation_text(rec)
                if not text:
                    continue
                text = text + (eos or "")
                enc = tokenizer(text, truncation=True, max_length=max_seq, return_tensors=None)
                ids = enc["input_ids"]
                if len(ids) < 2:
                    continue
                out.append({"input_ids": ids, "labels": list(ids), "attention_mask": [1] * len(ids)})
            else:
                # SFT: explicit format. For plain_completion, mask the prompt.
                fmt = (training_format or "").strip().lower()
                inst = rec.get("instruction") or rec.get("prompt")
                resp = rec.get("response")
                msgs = rec.get("messages") or rec.get("conversationMessages")
                if msgs and fmt in ("deepseek_chat", "chat_template", "auto"):
                    if not getattr(tokenizer, "chat_template", None):
                        raise RuntimeError("REQUIRES_CONFIGURATION: model tokenizer has no chat template; choose plain_completion or provide a verified format")
                    # Use the last user message and the last assistant response.
                    last_user = ""
                    last_assistant = ""
                    for m in msgs:
                        if m.get("role") == "user":
                            last_user = m.get("text", m.get("content", ""))
                        elif m.get("role") == "assistant":
                            last_assistant = m.get("text", m.get("content", ""))
                    if not last_user or not last_assistant:
                        continue
                    prompt = tokenizer.apply_chat_template(
                        [{"role": "user", "content": last_user}],
                        tokenize=False, add_generation_prompt=True)
                    full = prompt + last_assistant + (eos or "")
                elif fmt == "plain_completion" or fmt == "":
                    if not inst or not resp:
                        continue
                    prompt = "### Instruction:\n" + str(inst).strip() + "\n\n### Response:\n"
                    full = prompt + str(resp).strip() + (eos or "")
                    if fmt == "":
                        # This is an explicit fallback only for instruction/response
                        # records; it is recorded in the result as a configuration.
                        pass
                else:
                    raise RuntimeError("Unsupported trainingFormat: " + training_format)
                p_ids = tokenizer(prompt, truncation=True, max_length=max_seq, add_special_tokens=False)["input_ids"]
                full_ids = tokenizer(full, truncation=True, max_length=max_seq, add_special_tokens=False)["input_ids"]
                if len(full_ids) < 2 or len(p_ids) >= len(full_ids):
                    continue
                labels = list(full_ids)
                for i in range(min(len(p_ids), len(labels))):
                    labels[i] = -100
                # With next-token shifting, the last prompt position predicts the
                # first response token and must be trainable.
                if len(p_ids) - 1 < len(labels):
                    labels[len(p_ids) - 1] = full_ids[len(p_ids) - 1]
                out.append({"input_ids": full_ids, "labels": labels, "attention_mask": [1] * len(full_ids)})
        except RuntimeError:
            raise
        except Exception:
            continue
    return out


def collate(batch, pad_id: int):
    import torch
    maxlen = max(len(x["input_ids"]) for x in batch)
    input_ids, labels, attn = [], [], []
    for x in batch:
        n = len(x["input_ids"])
        pad = maxlen - n
        input_ids.append(x["input_ids"] + [pad_id] * pad)
        labels.append(x["labels"] + [-100] * pad)
        attn.append(x["attention_mask"] + [0] * pad)
    return torch.tensor(input_ids, dtype=torch.long), \
           torch.tensor(labels, dtype=torch.long), \
           torch.tensor(attn, dtype=torch.long)


def latest_checkpoint(job_dir: Path) -> Optional[Path]:
    root = job_dir / "checkpoints"
    if not root.is_dir():
        return None
    cps = sorted([p for p in root.iterdir() if p.is_dir() and p.name.startswith("checkpoint-")],
                 key=lambda p: int(re.sub(r"\D", "", p.name) or "0"))
    return cps[-1] if cps else None


def save_checkpoint(job_dir: Path, model, tokenizer, optimizer, step: int, epoch: float,
                    loss: float, objective: str) -> Path:
    cp = job_dir / "checkpoints" / f"checkpoint-{step}"
    cp.mkdir(parents=True, exist_ok=True)
    model.save_pretrained(cp)
    tokenizer.save_pretrained(cp)
    if optimizer is not None:
        import torch
        torch.save(optimizer.state_dict(), cp / "optimizer.pt")
    atomic_json(cp / "trainer_state.json", {
        "step": step, "epoch": epoch, "loss": loss, "objective": objective,
        "createdAt": now_ms(),
    })
    return cp


def ensure_training_vram(model_path: Path, qlora: bool) -> None:
    """Fail fast when the model cannot fit in free VRAM.

    device_map="auto" would otherwise offload part of the model to CPU, which silently
    produces NaN losses in BF16 training. Raising a clear error is safer than a corrupt run.
    """
    import torch
    if not torch.cuda.is_available() or qlora:
        return
    try:
        free_b, _ = torch.cuda.mem_get_info()
    except Exception:
        free_b = 0
    weight_bytes = 0
    try:
        weight_bytes = sum(p.stat().st_size for p in Path(model_path).glob("*.safetensors"))
    except Exception:
        weight_bytes = 0
    if weight_bytes > 0 and free_b < int(weight_bytes * 1.02) + (512 << 20):
        raise RuntimeError(
            "INSUFFICIENT_VRAM: model weights require %.2f GB but only %.2f GB is free. "
            "Release GPU memory (for example unload an Ollama model) or use QLoRA."
            % (weight_bytes / 1e9, free_b / 1e9))


def train(req: Dict[str, Any], job_dir: Path, operation: str) -> None:
    import torch
    from torch.utils.data import DataLoader, Dataset
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import LoraConfig, get_peft_model, PeftModel, prepare_model_for_kbit_training

    model_path = Path(req["modelPath"])
    dataset_path = Path(req["datasetPath"])
    objective = str(req.get("objective", "CPT")).upper()
    method = str(req.get("method", "LORA")).upper()
    max_seq = int(req.get("maxSeqLen", 512))
    batch_size = max(1, int(req.get("batchSize", 1)))
    accum = max(1, int(req.get("gradientAccumulation", 8)))
    epochs = max(1, int(req.get("epochs", 1)))
    max_steps = max(1, int(req.get("maxSteps", 20)))
    lr = float(req.get("learningRate", 2e-4))
    checkpoint_interval = max(1, int(req.get("checkpointInterval", 10)))
    training_format = str(req.get("trainingFormat", ""))
    remote = bool(req.get("remoteCodeApproved", False)) and _requires_remote(model_path)

    status(job_dir, phase="LOADING_TOKENIZER", message="Loading original tokenizer", state="RUNNING")
    tokenizer = AutoTokenizer.from_pretrained(str(model_path), trust_remote_code=remote)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token
    meta, train_records, val_records = read_evodata(dataset_path)
    max_samples = int(req.get("maxSamples", 2000))
    status(job_dir, phase="BUILDING_DATA", message="Building model-tokenizer batches", state="RUNNING")
    if objective == "CPT_AND_SFT":
        # Build both phases from the same records.
        phases = ["CPT", "SFT"]
    else:
        phases = [objective]
    phase_samples = {}
    for ph in phases:
        phase_samples[ph] = build_samples(tokenizer, train_records, ph, training_format, max_seq, max_samples)
        if not phase_samples[ph]:
            raise RuntimeError(f"No trainable samples for objective {ph}; check dataset format/objective/trainingFormat")
    val_samples = build_samples(tokenizer, val_records, phases[-1], training_format, max_seq, 64)

    status(job_dir, phase="LOADING_MODEL", message="Loading pretrained weights", state="RUNNING")
    dtype = torch.bfloat16 if str(req.get("precision", "bf16")).lower() in ("bf16", "bfloat16") else torch.float16
    load_kwargs: Dict[str, Any] = dict(
        torch_dtype=dtype,
        low_cpu_mem_usage=True,
        trust_remote_code=remote,
    )
    if torch.cuda.is_available():
        load_kwargs["device_map"] = "auto"
    else:
        load_kwargs["device_map"] = {"": "cpu"}

    qlora = method in ("QLORA", "QLORA_4BIT")
    if qlora:
        try:
            from transformers import BitsAndBytesConfig
            load_kwargs["quantization_config"] = BitsAndBytesConfig(
                load_in_4bit=True, bnb_4bit_quant_type="nf4",
                bnb_4bit_compute_dtype=dtype, bnb_4bit_use_double_quant=True)
        except Exception as e:
            raise RuntimeError("QLoRA requested but bitsandbytes/transformers 4-bit support is unavailable: %s" % e)

    # Insufficient-VRAM guard. device_map="auto" would otherwise offload part of the model
    # to CPU, which silently produces NaN losses in BF16 training. Fail with a clear,
    # actionable error instead of a corrupt run.
    ensure_training_vram(model_path, qlora)

    model = AutoModelForCausalLM.from_pretrained(str(model_path), **load_kwargs)
    model.config.use_cache = False
    if qlora:
        model = prepare_model_for_kbit_training(model)
    try:
        model.gradient_checkpointing_enable()
    except Exception:
        pass

    lora = method in ("LORA", "QLORA", "QLORA_4BIT")
    cfg = None
    if lora:
        target = [t.strip() for t in str(req.get("targetModules", "")).split(",") if t.strip()]
        if not target:
            # Standard Llama linear modules; for unknown architectures PEFT will
            # raise and the Java/UI must require explicit target modules.
            target = ["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"]
        cfg = LoraConfig(
            r=int(req.get("loraRank", 16)),
            lora_alpha=int(req.get("loraAlpha", 32)),
            lora_dropout=float(req.get("loraDropout", 0.05)),
            bias="none",
            task_type="CAUSAL_LM",
            target_modules=target,
        )

    start_step = 0
    start_epoch = 0
    resume = latest_checkpoint(job_dir) if operation == "resume" else None
    if resume and (resume / "adapter_config.json").is_file():
        status(job_dir, phase="RESUMING", message="Loading adapter checkpoint " + resume.name, state="RUNNING")
        model = PeftModel.from_pretrained(model, str(resume), is_trainable=True)
    elif lora:
        model = get_peft_model(model, cfg)
        try:
            model.print_trainable_parameters()
        except Exception:
            pass
    # Full fine-tuning is intentionally possible but not advertised as feasible.

    try:
        model.gradient_checkpointing_enable()
    except Exception:
        pass
    model.train()
    trainable = [p for p in model.parameters() if p.requires_grad]
    if not trainable:
        raise RuntimeError("No trainable parameters (LoRA target modules did not match the model).")
    optimizer = torch.optim.AdamW(trainable, lr=lr, weight_decay=0.01)
    if resume:
        status(job_dir, phase="RESUMING", message="Loading checkpoint " + resume.name, state="RUNNING")
        state = read_json(resume / "trainer_state.json", {}) or {}
        start_step = int(state.get("step", 0))
        # Checkpoints record the 1-based epoch that completed. Resume at the
        # beginning of that epoch so the remaining budget is actually consumed.
        start_epoch = max(0, int(state.get("epoch", 1)) - 1)
        if not (resume / "adapter_config.json").is_file():
            sd = torch.load(resume / "pytorch_model.bin", map_location="cpu")
            model.load_state_dict(sd)
        opt_path = resume / "optimizer.pt"
        if opt_path.is_file():
            try:
                optimizer.load_state_dict(torch.load(opt_path, map_location="cpu"))
            except Exception as e:
                append_event(job_dir, {"type": "warning", "message": "optimizer state not restored: %s" % e})

    class BlockDataset(Dataset):
        def __init__(self, samples): self.samples = samples
        def __len__(self): return len(self.samples)
        def __getitem__(self, i): return self.samples[i]

    total_steps = max_steps
    global_step = start_step
    best_loss = float("inf")
    last_loss = -1.0
    pad_id = tokenizer.pad_token_id or tokenizer.eos_token_id
    status(job_dir, phase="TRAINING", state="RUNNING", step=global_step,
           totalSteps=total_steps, message="Training started", epoch=start_epoch)

    phase_budget = max(1, max_steps // len(phases)) if len(phases) > 1 else max_steps
    for ph in phases:
        phase_target = min(max_steps, global_step + phase_budget)
        samples = phase_samples[ph]
        loader = DataLoader(BlockDataset(samples), batch_size=batch_size, shuffle=True,
                            collate_fn=lambda b: collate(b, pad_id))
        for epoch in range(start_epoch, epochs):
            epoch_loss = 0.0
            n = 0
            optimizer.zero_grad(set_to_none=True)
            for i, (ids, labels, attn) in enumerate(loader):
                if STOP["pause"] or STOP["cancel"]:
                    break
                device = next(model.parameters()).device
                ids = ids.to(device); labels = labels.to(device); attn = attn.to(device)
                out = model(input_ids=ids, attention_mask=attn, labels=labels)
                loss = out.loss
                if not torch.isfinite(loss):
                    raise RuntimeError("Non-finite training loss: %s" % loss)
                (loss / accum).backward()
                last_loss = float(loss.detach().cpu())
                epoch_loss += last_loss
                n += 1
                if (i + 1) % accum == 0:
                    grad_norm = torch.nn.utils.clip_grad_norm_(trainable, 1.0)
                    optimizer.step()
                    optimizer.zero_grad(set_to_none=True)
                    global_step += 1
                    lr_now = optimizer.param_groups[0]["lr"]
                    vram = -1
                    ram = -1
                    try:
                        if torch.cuda.is_available():
                            free, total = torch.cuda.mem_get_info()
                            vram = int(total - free)
                        import psutil
                        ram = int(psutil.Process().memory_info().rss)
                    except Exception:
                        pass
                    elapsed = max(0.001, time.time() - START)
                    tps = float((global_step + 1) * batch_size * max(1, max_seq)) / elapsed
                    status(job_dir, phase="TRAINING", state="RUNNING", step=global_step,
                           totalSteps=total_steps, epoch=epoch + 1, loss=last_loss,
                           learningRate=lr_now, gradNorm=float(grad_norm), tokensPerSec=tps,
                           vramUsedBytes=vram, ramUsedBytes=ram,
                           etaSeconds=max(0.0, (total_steps - global_step) * (elapsed / max(1, global_step))),
                           message=f"{ph} step {global_step}/{total_steps}")
                    append_event(job_dir, {
                        "type": "metrics", "step": global_step, "phase": ph,
                        "loss": last_loss, "learningRate": lr_now,
                        "gradNorm": float(grad_norm), "tokensPerSec": tps,
                        "vramUsedBytes": vram, "ramUsedBytes": ram,
                    })
                    if global_step % checkpoint_interval == 0 or global_step >= total_steps:
                        status(job_dir, phase="CHECKPOINTING", state="CHECKPOINTING", step=global_step,
                               totalSteps=total_steps, message="Saving checkpoint")
                        cp = save_checkpoint(job_dir, model, tokenizer, optimizer, global_step, epoch + 1,
                                             epoch_loss / max(1, n), ph)
                        append_event(job_dir, {"type": "checkpoint", "path": str(cp), "step": global_step})
                        status(job_dir, phase="TRAINING", state="RUNNING", step=global_step,
                               totalSteps=total_steps, checkpoint=str(cp), message="Checkpoint saved")
                    if global_step >= phase_target:
                        break
            if STOP["pause"] or STOP["cancel"] or global_step >= phase_target:
                break
        if STOP["pause"] or STOP["cancel"] or global_step >= max_steps:
            break

    # Final checkpoint always captures the last valid state.
    cp = save_checkpoint(job_dir, model, tokenizer, optimizer, global_step, epochs,
                         float(last_loss if last_loss >= 0 else 0.0), phases[-1])
    if str(req.get("method", "")).upper() in ("LORA", "QLORA", "QLORA_4BIT"):
        adapter_dir = job_dir / "adapter"
        adapter_dir.mkdir(parents=True, exist_ok=True)
        model.save_pretrained(adapter_dir)
        tokenizer.save_pretrained(adapter_dir)
        adapter_path = str(adapter_dir)
    else:
        adapter_path = ""
    if STOP["cancel"]:
        finished(job_dir, state="CANCELLED", message="Cancelled by user", step=global_step,
                 totalSteps=total_steps, checkpoint=str(cp), adapterPath=adapter_path,
                 checkpoints=[str(p) for p in (job_dir / "checkpoints").iterdir() if p.is_dir()])
        return
    if STOP["pause"]:
        finished(job_dir, state="PAUSED", message="Paused after checkpoint", step=global_step,
                 totalSteps=total_steps, checkpoint=str(cp), adapterPath=adapter_path,
                 checkpoints=[str(p) for p in (job_dir / "checkpoints").iterdir() if p.is_dir()])
        return
    finished(job_dir, state="COMPLETED", message="Training complete", step=global_step,
             totalSteps=total_steps, loss=float(last_loss if last_loss >= 0 else 0.0),
             checkpoint=str(cp), adapterPath=adapter_path,
             checkpoints=[str(p) for p in (job_dir / "checkpoints").iterdir() if p.is_dir()])


def default_prompts() -> List[Dict[str, str]]:
    return [
        {"id": "java25", "category": "Java", "prompt": "Write a Java 25 method that returns whether a string is a valid OSGi symbolic name."},
        {"id": "osgi", "category": "OSGi", "prompt": "Explain the difference between Require-Bundle and Import-Package in OSGi."},
        {"id": "rcp", "category": "Eclipse RCP", "prompt": "Explain how an Eclipse RCP view is registered and opened."},
        {"id": "mcp", "category": "MCP", "prompt": "What is the Model Context Protocol and how does a client discover tools?"},
        {"id": "evo", "category": "EVO", "prompt": "What is the role of IterationManager in the EVO Darwin architecture?"},
        {"id": "code", "category": "Coding", "prompt": "Write a Java method that computes SHA-256 of a UTF-8 string."},
    ]


def generate_with_meta(model, tokenizer, prompt: str, max_new_tokens: int = 96):
    import torch
    device = next(model.parameters()).device
    enc = tokenizer(prompt, return_tensors="pt").to(device)
    # Repetition diagnosis (see FORGE_DEEPSEEK_EXPERIMENT_REPORT.md): greedy decoding on
    # this base model repeats and frequently never emits EOS. Use sampled decoding with a
    # repetition penalty and a fixed seed so evaluation is reproducible and comparable.
    torch.manual_seed(1234)
    with torch.no_grad():
        out = model.generate(
            **enc, max_new_tokens=max_new_tokens, do_sample=True,
            temperature=0.7, top_p=0.9, repetition_penalty=1.15,
            pad_token_id=tokenizer.pad_token_id or tokenizer.eos_token_id,
            eos_token_id=tokenizer.eos_token_id)
    seq = out[0][enc["input_ids"].shape[1]:]
    text = tokenizer.decode(seq, skip_special_tokens=True)
    eos_reached = bool(seq.shape[0] > 0 and seq[-1].item() == tokenizer.eos_token_id)
    return text, eos_reached, int(seq.shape[0])


def generate(model, tokenizer, prompt: str, max_new_tokens: int = 96) -> str:
    return generate_with_meta(model, tokenizer, prompt, max_new_tokens)[0]


def load_for_eval(req: Dict[str, Any], adapter: Optional[Path]):
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import PeftModel
    model_path = Path(req["modelPath"])
    remote = bool(req.get("remoteCodeApproved", False)) and _requires_remote(model_path)
    tokenizer = AutoTokenizer.from_pretrained(str(model_path), trust_remote_code=remote)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token
    dtype = torch.bfloat16 if torch.cuda.is_available() else torch.float32
    kwargs = dict(torch_dtype=dtype, low_cpu_mem_usage=True, trust_remote_code=remote)
    if torch.cuda.is_available():
        kwargs["device_map"] = "auto"
    else:
        kwargs["device_map"] = {"": "cpu"}
    model = AutoModelForCausalLM.from_pretrained(str(model_path), **kwargs)
    if adapter and (adapter / "adapter_config.json").is_file():
        model = PeftModel.from_pretrained(model, str(adapter))
    model.eval()
    return model, tokenizer


def evaluate(req: Dict[str, Any], job_dir: Path) -> None:
    (job_dir / "evaluation").mkdir(parents=True, exist_ok=True)
    prompts = read_json(job_dir / "evaluation-prompts.json", None) or default_prompts()
    status(job_dir, phase="EVALUATING_BASELINE", state="RUNNING", message="Evaluating original model")
    model, tokenizer = load_for_eval(req, None)
    baseline = []
    for p in prompts:
        t0 = time.time()
        text, eos_reached, n_new = generate_with_meta(model, tokenizer, p["prompt"])
        baseline.append({**p, "output": text, "latencyMs": int((time.time() - t0) * 1000),
                         "terminated": eos_reached, "newTokens": n_new, "model": "baseline"})
    atomic_json(job_dir / "evaluation" / "baseline.json", {"model": req["modelPath"], "results": baseline})
    del model
    try:
        import torch, gc
        gc.collect(); torch.cuda.empty_cache()
    except Exception:
        pass

    adapter = Path(req.get("adapterPath", "")) if req.get("adapterPath") else None
    status(job_dir, phase="EVALUATING_ADAPTED", state="RUNNING", message="Evaluating adapted model")
    model, tokenizer = load_for_eval(req, adapter)
    adapted = []
    for p in prompts:
        t0 = time.time()
        text, eos_reached, n_new = generate_with_meta(model, tokenizer, p["prompt"])
        adapted.append({**p, "output": text, "latencyMs": int((time.time() - t0) * 1000),
                        "terminated": eos_reached, "newTokens": n_new, "model": "adapted"})
    atomic_json(job_dir / "evaluation" / "adapted.json", {"model": str(adapter), "results": adapted})

    # Structural comparison. Semantic scoring is deliberately not fabricated.
    critical = False
    per = []
    for b, a in zip(baseline, adapted):
        def degenerate(s):
            words = re.findall(r"\w+", s.lower())
            return len(words) < 3 or (len(words) > 8 and len(set(words)) / len(words) < 0.15)
        bd, ad = degenerate(b["output"]), degenerate(a["output"])
        if ad and not bd:
            critical = True
        per.append({
            "id": b["id"], "category": b["category"],
            "baseline": b["output"], "adapted": a["output"],
            "baselineLatencyMs": b["latencyMs"], "adaptedLatencyMs": a["latencyMs"],
            "baselineDegenerate": bd, "adaptedDegenerate": ad,
            "improved": (not ad and bd),
            "regression": (ad and not bd),
        })
    atomic_json(job_dir / "evaluation" / "comparison.json", {
        "criticalRegression": critical,
        "perPrompt": per,
        "baselinePath": str(job_dir / "evaluation" / "baseline.json"),
        "adaptedPath": str(job_dir / "evaluation" / "adapted.json"),
        "note": "Structural/degeneration comparison only; semantic scoring is performed by the Java evaluation layer.",
    })
    finished(job_dir, state="COMPLETED", message="Evaluation complete",
             baselinePath=str(job_dir / "evaluation" / "baseline.json"),
             adaptedPath=str(job_dir / "evaluation" / "adapted.json"),
             comparisonPath=str(job_dir / "evaluation" / "comparison.json"))


def export(req: Dict[str, Any], job_dir: Path) -> None:
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer
    from peft import PeftModel
    model_path = Path(req["modelPath"])
    adapter = Path(req.get("adapterPath", job_dir / "adapter"))
    merged = job_dir / "merged"
    merged.mkdir(parents=True, exist_ok=True)
    remote = bool(req.get("remoteCodeApproved", False)) and _requires_remote(model_path)
    status(job_dir, phase="LOADING_MODEL", state="RUNNING", message="Loading base model for export")
    tokenizer = AutoTokenizer.from_pretrained(str(model_path), trust_remote_code=remote)
    dtype = torch.bfloat16 if torch.cuda.is_available() else torch.float32
    kwargs = dict(torch_dtype=dtype, low_cpu_mem_usage=True, trust_remote_code=remote)
    if torch.cuda.is_available():
        kwargs["device_map"] = "auto"
    else:
        kwargs["device_map"] = {"": "cpu"}
    model = AutoModelForCausalLM.from_pretrained(str(model_path), **kwargs)
    if (adapter / "adapter_config.json").is_file():
        status(job_dir, phase="MERGING", state="RUNNING", message="Merging adapter into base model")
        model = PeftModel.from_pretrained(model, str(adapter))
        model = model.merge_and_unload()
    status(job_dir, phase="SAVING", state="RUNNING", message="Saving merged model")
    model.save_pretrained(merged, safe_serialization=True)
    tokenizer.save_pretrained(merged)
    atomic_json(job_dir / "export.json", {
        "adapterPath": str(adapter) if (adapter / "adapter_config.json").is_file() else "",
        "mergedPath": str(merged),
        "exportedAt": now_ms(),
        "note": "GGUF conversion is performed by the Java export/deployment layer using llama.cpp.",
    })
    finished(job_dir, state="COMPLETED", message="Export complete",
             adapterPath=str(adapter) if (adapter / "adapter_config.json").is_file() else "",
             mergedPath=str(merged))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--job-dir", required=True)
    ap.add_argument("--operation", required=True)
    ap.add_argument("--request", required=True)
    args = ap.parse_args()
    job_dir = Path(args.job_dir).resolve()
    job_dir.mkdir(parents=True, exist_ok=True)
    os.environ["EVO_JOB_DIR"] = str(job_dir)
    req = read_json(Path(args.request), {}) or {}
    try:
        op = args.operation.lower()
        if op == "capabilities":
            caps = capability_report()
            atomic_json(job_dir / "capabilities.json", caps)
            atomic_json(job_dir / "result.json", {"state": "COMPLETED", "capabilities": caps})
            return 0
        if op == "inspect":
            atomic_json(job_dir / "inspection.json", inspect_model(req, job_dir))
            finished(job_dir, state="COMPLETED", message="Inspection complete")
            return 0
        if op in ("train", "resume"):
            train(req, job_dir, op)
            return 0
        if op == "evaluate":
            evaluate(req, job_dir)
            return 0
        if op == "export":
            export(req, job_dir)
            return 0
        raise RuntimeError("Unknown operation: " + op)
    except Exception as e:
        append_event(job_dir, {"type": "error", "message": str(e), "trace": traceback.format_exc()[-6000:]})
        finished(job_dir, state="FAILED", message=str(e), errors=[str(e)])
        return 2


if __name__ == "__main__":
    sys.exit(main())
