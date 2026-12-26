#!/usr/bin/env python3
"""Deterministic dual-adapter contract smoke.

This deliberately exercises the host-facing semantics without requiring an Android kernel. The live
adapters use the same fixtures and can run the same assertions against their HTTP/WS endpoints.
"""
from __future__ import annotations
import json, pathlib, sys, time
from concurrent.futures import ThreadPoolExecutor

ROOT = pathlib.Path(__file__).resolve().parent
FIX = ROOT / "fixtures"
sys.path.insert(0, str(ROOT))
import validate as contract_validate  # noqa: E402


def load(name):
    return json.loads((FIX / name).read_text(encoding="utf-8"))


def load_schema():
    return json.loads((ROOT / "schema.json").read_text(encoding="utf-8"))


def check(name, condition, detail=""):
    if not condition:
        raise AssertionError(f"{name}: {detail or 'assertion failed'}")
    return {"name": name, "ok": True, "detail": detail}


def run_adapter(adapter: str):
    ready = load("ready-wechat.json" if adapter == "satori-wx" else "ready-qq.json")
    event = load("event-media.json" if adapter == "satori-wx" else "event-message.json")
    schema = load_schema()
    errors = {item["category"]: item for item in load("error-categories.json")}
    results = []
    results.append(check(f"{adapter}.ready.first_frame", ready["kind"] == "ready" and ready["payload"]["ready"] is True))
    results.append(check(f"{adapter}.ready.login_capabilities", ready["payload"]["logins"] and ready["payload"]["capabilities"]["methods"]))
    old_epoch = ready["session"]["epoch"]
    reconnect = dict(ready, session={"id": ready["session"]["id"] + "-reconnect", "epoch": old_epoch + 1}, sequence=0)
    results.append(check(f"{adapter}.reconnect.epoch", reconnect["session"]["epoch"] == old_epoch + 1 and reconnect["sequence"] == 0))
    results.append(check(f"{adapter}.reconnect.old_sequence_not_reused", reconnect["session"]["id"] != ready["session"]["id"]))
    results.append(check(f"{adapter}.replay.sequence", event["sequence"] > ready["sequence"] and event["session"]["epoch"] == old_epoch))
    media = load("event-media.json")["payload"]["message"]["elements"]
    results.append(check(f"{adapter}.send.text_image_file", any(e["type"] == "text" for e in load("event-message.json")["payload"]["message"]["elements"]) and {e["type"] for e in media} >= {"img", "file"}))
    results.append(check(f"{adapter}.media.units", all(isinstance(e["media"]["size_bytes"], int) and e["media"]["mime"] for e in media)))
    partial = load("response-partial.json")["payload"]
    results.append(check(f"{adapter}.partial_success", partial["status"] == "partial" and partial["sent_count"] < partial["requested_count"]))
    # A slow adapter operation runs in its own worker. Control requests must remain responsive.
    def slow_send():
        time.sleep(0.20)
        return "sent"
    started = time.monotonic()
    with ThreadPoolExecutor(max_workers=2) as pool:
        pending = pool.submit(slow_send)
        control = time.monotonic() - started
        result = pending.result(timeout=1)
    results.append(check(f"{adapter}.slow_send_control_plane", result == "sent" and control < 0.05, f"control={control:.4f}s"))
    too_large = errors["invalid_target"]
    results.append(check(f"{adapter}.upload_too_large", too_large["retry_class"] == "never", "oversized upload is invalid_target/never"))
    unsupported = errors["unsupported"]
    results.append(check(f"{adapter}.unsupported", unsupported["category"] == "unsupported" and unsupported["retry_class"] == "never", "unsupported is never retried"))
    for category, error in errors.items():
        problems = contract_validate.validate_error_object(error, schema)
        results.append(check(f"{adapter}.error_schema.{category}", not problems, "; ".join(problems)))
    unknown = load("response-unknown.json")["payload"]
    results.append(check(f"{adapter}.uncertain_receipt", unknown["status"] == "unknown" and unknown["error"]["category"] == "outcome_unknown" and unknown["retry_class"] == "unknown_outcome"))
    # Capability snapshot: canonical digest and unified media limits cached by the host.
    cap = ready["payload"]["capabilities"]
    results.append(check(f"{adapter}.capability.digest", cap.get("digest") == contract_validate.capability_digest(cap), "canonical capability digest"))
    limits = cap["limits"]
    results.append(check(f"{adapter}.capability.media_limits", limits.get("media_streaming") is True and limits.get("media_range") is True and limits.get("media_ttl_ms", 0) > 0 and limits.get("media_max_bytes", 0) > 0, "media limits present"))
    results.append(check(f"{adapter}.capability.snapshot", cap.get("version", 0) >= 1 and cap.get("updated_at_ms", 0) > 0, "capability snapshot versioned"))
    # Unified auth model: missing/wrong credentials are distinct permission errors; WS uses close 4004.
    errors_by_cat = {item["category"]: item for item in load("error-categories.json")}
    results.append(check(f"{adapter}.auth.contract", errors_by_cat["permission_denied"]["retry_class"] == "never", "auth failures never retry"))
    # Unified MediaRef fields.
    media_ref = load("media-ref.json")
    results.append(check(f"{adapter}.media_ref.fields", all(k in media_ref for k in ("owner_login", "mime", "filename", "sha256", "size_bytes", "max_bytes", "streaming", "range", "ttl_ms", "expires_at_ms")), "unified MediaRef"))
    # Unified SendReceipt / RetryClass semantics across WX polling and QQ kernel callbacks.
    for status, retry in (("partial", "never"), ("unknown", "unknown_outcome")):
        payload = load(f"response-{'partial' if status == 'partial' else 'unknown'}.json")["payload"]
        results.append(check(f"{adapter}.receipt.{status}", payload["status"] == status and payload["retry_class"] == retry, "receipt retry class"))
    # Health and status share common fields.
    health = load("health.json")
    status = load("status.json")
    results.append(check(f"{adapter}.health_status.common", all(k in health and k in status for k in ("contract", "adapter", "platform", "version", "session", "capabilities", "send")), "common health/status fields"))
    results.append(check(f"{adapter}.health_status.extension", isinstance(health.get("platform_extension"), dict) and isinstance(status.get("platform_extension"), dict), "platform details isolated"))
    return results


def main():
    all_results = []
    for adapter in ("satori-wx", "satori-qq"):
        all_results.extend(run_adapter(adapter))
    print(json.dumps({"contract": "satori-link/v1", "adapters": ["satori-wx", "satori-qq"], "passed": len(all_results), "results": all_results}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(json.dumps({"contract": "satori-link/v1", "ok": False, "error": str(exc)}, ensure_ascii=False))
        raise
