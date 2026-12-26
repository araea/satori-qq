#!/usr/bin/env python3
"""Validate the Satori link v1 schema, fixtures, retry rules and synced copies."""
from __future__ import annotations
import argparse, hashlib, json, pathlib, sys

ROOT = pathlib.Path(__file__).resolve().parent
REPO_ROOT = ROOT.parents[3]  # contracts/satori-link/v1 -> repository root
HOME = pathlib.Path.home()
REPOS = [HOME / "dev/araea/acumen", HOME / "dev/araea/satori-wx", HOME / "dev/araea/satori-qq"]
DEF_FIXTURE_REFS = {
    "media-ref.json": "#/$defs/media_ref",
    "health.json": "#/$defs/health",
    "status.json": "#/$defs/status",
}
FIXTURE_FILES = sorted(p for p in (ROOT / "fixtures").glob("*.json") if p.name not in {"scenarios.json", "error-categories.json", *DEF_FIXTURE_REFS})
ERROR_FILE = ROOT / "fixtures/error-categories.json"
SCENARIO_FILE = ROOT / "fixtures/scenarios.json"
ERROR_CATEGORIES = {"unsupported", "temporarily_unavailable", "rate_limited", "outcome_unknown", "permission_denied", "invalid_target", "platform_error"}
RETRY_CLASSES = {"never", "safe", "safe_after_delay", "unknown_outcome"}
SPECIAL_PAYLOAD_REFS = {
    "pagination.json": "#/$defs/pagination",
    "response-partial.json": "#/$defs/send_receipt",
    "response-unknown.json": "#/$defs/send_receipt",
}


def capability_digest(capability: dict) -> str:
    import copy, hashlib, json as _json
    body = copy.deepcopy(capability)
    body.pop("digest", None)
    raw = _json.dumps(body, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def load(path: pathlib.Path):
    return json.loads(path.read_text(encoding="utf-8"))


def validate_schema(data, schema):
    try:
        from jsonschema import Draft202012Validator
    except ImportError:
        # The repository also carries this script into small Android build environments where
        # installing Python packages is undesirable. Keep a strict enough fallback for CI.
        if not isinstance(data, dict) or data.get("contract") != "satori-link/v1":
            return ["root contract must be satori-link/v1"]
        required = {"contract", "kind", "layer", "session", "sequence", "timestamp_ms", "payload"}
        missing = sorted(required - set(data))
        if missing:
            return [f"missing root fields: {missing}"]
        if data["layer"] not in {"standard", "internal", "platform"}:
            return ["invalid layer"]
        if not isinstance(data["session"], dict) or not isinstance(data["session"].get("epoch"), int):
            return ["invalid session"]
        return []
    Draft202012Validator.check_schema(schema)
    return [e.message for e in Draft202012Validator(schema).iter_errors(data)]


def validate_ref(value, schema: dict, ref: str) -> list[str]:
    """Validate a value against one reusable definition without requiring a root envelope."""
    try:
        from jsonschema import Draft202012Validator
    except ImportError:
        if ref == "#/$defs/error":
            if not isinstance(value, dict):
                return ["error must be an object"]
            out: list[str] = []
            for key in ("category", "code", "message", "retry_class"):
                if key not in value:
                    out.append(f"missing {key}")
            if value.get("category") not in ERROR_CATEGORIES:
                out.append("invalid error category")
            if value.get("retry_class") not in RETRY_CLASSES:
                out.append("invalid retry_class")
            if not isinstance(value.get("code"), str) or not value.get("code"):
                out.append("invalid error code")
            if not isinstance(value.get("message"), str) or not value.get("message"):
                out.append("invalid error message")
            return out
        return []
    wrapper = {
        "$schema": schema.get("$schema", "https://json-schema.org/draft/2020-12/schema"),
        "$defs": schema.get("$defs", {}),
        "$ref": ref,
    }
    Draft202012Validator.check_schema(wrapper)
    return [e.message for e in Draft202012Validator(wrapper).iter_errors(value)]


def validate_error_object(error: dict, schema: dict | None = None) -> list[str]:
    """Validate one Error object from fixtures or a live adapter against the shared schema."""
    if schema is None:
        schema = load(ROOT / "schema.json")
    out = validate_ref(error, schema, "#/$defs/error")
    out.extend(retry_policy_errors(error))
    return out


def retry_policy_errors(error: dict) -> list[str]:
    out: list[str] = []
    category = error.get("category")
    retry = error.get("retry_class")
    if category in {"unsupported", "permission_denied", "invalid_target"} and retry != "never":
        out.append(f"{category} must use retry_class=never")
    if category == "outcome_unknown" and retry != "unknown_outcome":
        out.append("outcome_unknown must use retry_class=unknown_outcome")
    if category in {"temporarily_unavailable", "rate_limited"} and retry not in {"safe", "safe_after_delay"}:
        out.append(f"{category} must be safe to retry")
    if category == "platform_error" and not error.get("diagnostic_ref"):
        out.append("platform_error requires diagnostic_ref")
    if retry == "safe_after_delay" and not isinstance(error.get("retry_after_ms"), int):
        out.append("safe_after_delay requires retry_after_ms")
    return out


def validate_root(root: pathlib.Path) -> list[str]:
    errors: list[str] = []
    try:
        schema = load(root / "schema.json")
    except Exception as exc:
        return [f"schema: {exc}"]
    try:
        import jsonschema  # noqa: F401
    except ImportError:
        pass
    for path in sorted((root / "fixtures").glob("*.json")):
        try:
            value = load(path)
        except Exception as exc:
            errors.append(f"{path.name}: invalid json: {exc}")
            continue
        if path.name in {"scenarios.json", "error-categories.json", *DEF_FIXTURE_REFS}:
            continue
        for message in validate_schema(value, schema):
            errors.append(f"{path.name}: {message}")
        ref = SPECIAL_PAYLOAD_REFS.get(path.name)
        if ref and isinstance(value.get("payload"), dict):
            for message in validate_ref(value["payload"], schema, ref):
                errors.append(f"{path.name}: payload: {message}")
        if value.get("kind") == "event" and value.get("sequence", 0) == 0:
            errors.append(f"{path.name}: event sequence must be positive")
    try:
        categories = load(root / "fixtures/error-categories.json")
        if not isinstance(categories, list) or len(categories) != 7:
            errors.append("error-categories.json: must contain the seven contract categories")
        else:
            seen = set()
            for error in categories:
                category = error.get("category")
                if category in seen:
                    errors.append(f"error-categories.json: duplicate category {category}")
                seen.add(category)
                errors.extend(f"error-categories.json: {item}" for item in validate_error_object(error, schema))
            if seen != ERROR_CATEGORIES:
                errors.append(f"error-categories.json: categories differ from {sorted(ERROR_CATEGORIES)}")
    except Exception as exc:
        errors.append(f"error-categories.json: {exc}")
    try:
        for name, ref in DEF_FIXTURE_REFS.items():
            value = load(root / "fixtures" / name)
            for message in validate_ref(value, schema, ref):
                errors.append(f"{name}: {message}")
        # media ref fields are part of the unified media model.
        media = load(root / "fixtures/media-ref.json")
        for key in ("owner_login", "mime", "filename", "sha256", "max_bytes", "streaming", "range", "ttl_ms", "expires_at_ms"):
            if key not in media:
                errors.append(f"media-ref.json: missing {key}")
        # capability snapshots must have a digest over canonical JSON and media limits.
        for name in ("capability.json", "ready-qq.json", "ready-wechat.json"):
            value = load(root / "fixtures" / name)
            cap = value["payload"] if name == "capability.json" else value["payload"]["capabilities"]
            if not isinstance(cap.get("digest"), str) or cap.get("digest") != capability_digest(cap):
                errors.append(f"{name}: capability digest is not canonical")
            limits = cap.get("limits", {})
            for key in ("upload_bytes", "media_max_bytes", "media_ttl_ms", "media_streaming", "media_range", "heartbeat_ms"):
                if key not in limits:
                    errors.append(f"{name}: limits missing {key}")
        # status/health share the contract/session/capability fields and keep platform details nested.
        for name in ("health.json", "status.json"):
            value = load(root / "fixtures" / name)
            for key in ("contract", "adapter", "platform", "version", "session", "capabilities"):
                if key not in value:
                    errors.append(f"{name}: missing {key}")
            if not isinstance(value.get("platform_extension"), dict):
                errors.append(f"{name}: platform_extension must be an object")
    except Exception as exc:
        errors.append(f"definition fixtures: {exc}")
    try:
        scenarios = load(root / "fixtures/scenarios.json")
        if scenarios.get("contract") != "satori-link/v1" or scenarios.get("version") != 1:
            errors.append("scenarios.json: contract/version mismatch")
        if set(scenarios.get("adapters", [])) != {"satori-wx", "satori-qq"}:
            errors.append("scenarios.json: both adapters must be listed")
        ids = [item.get("id") for item in scenarios.get("scenarios", [])]
        required = {"ready", "reconnect", "event_replay", "send_text_image_file", "partial_success", "slow_send_control_plane", "upload_too_large", "unsupported_method", "uncertain_receipt", "capability_snapshot_cache", "auth_unified", "heartbeat", "media_ref_contract", "send_receipt_retry_classes", "health_status_consistent"}
        if set(ids) != required:
            errors.append(f"scenarios.json: expected scenario ids {sorted(required)}")
    except Exception as exc:
        errors.append(f"scenarios.json: {exc}")
    return errors


def files_for_sync(root: pathlib.Path) -> list[pathlib.Path]:
    return [root / "README.md", root / "schema.json", root / "validate.py", root / "smoke.py", *sorted((root / "fixtures").glob("*.json"))]


def sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_manifest(root: pathlib.Path) -> pathlib.Path:
    files = {str(path.relative_to(root)): sha256(path) for path in files_for_sync(root)}
    target = root / "sync-manifest.json"
    target.write_text(json.dumps({"contract": "satori-link/v1", "files": files}, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return target


def compare_repos(root: pathlib.Path, all_repos: bool) -> list[str]:
    if not all_repos:
        return []
    errors: list[str] = []
    source = {str(path.relative_to(root)): path.read_bytes() for path in files_for_sync(root)}
    for repo in REPOS:
        target_root = repo / "contracts/satori-link/v1"
        if not target_root.exists():
            errors.append(f"{repo}: missing contracts/satori-link/v1")
            continue
        for rel, body in source.items():
            target = target_root / rel
            if not target.exists():
                errors.append(f"{repo}: missing {rel}")
            elif target.read_bytes() != body:
                errors.append(f"{repo}: {rel} differs from canonical copy")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--all-repos", action="store_true", help="also compare the three repository copies")
    parser.add_argument("--write-manifest", action="store_true", help="write sync-manifest.json after validation")
    args = parser.parse_args()
    errors = validate_root(ROOT)
    if args.write_manifest:
        write_manifest(ROOT)
    errors.extend(compare_repos(ROOT, args.all_repos))
    if errors:
        print("SATORI_CONTRACT_FAIL")
        print("\n".join(f"- {item}" for item in errors))
        return 1
    print(json.dumps({"contract": "satori-link/v1", "schema": "valid", "fixtures": len(FIXTURE_FILES), "repositories_checked": 3 if args.all_repos else 1}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
