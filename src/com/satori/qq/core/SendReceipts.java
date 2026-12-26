package com.satori.qq.core;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/** Unified SendReceipt / RetryClass / error mapping shared by send paths and the HTTP layer. */
final class SendReceipts {
    private static final AtomicLong SEQ = new AtomicLong();
    private static final AtomicLong OK = new AtomicLong();
    private static final AtomicLong PARTIAL = new AtomicLong();
    private static final AtomicLong FAILED = new AtomicLong();
    private static final AtomicLong REJECTED = new AtomicLong();
    private static final AtomicLong UNKNOWN = new AtomicLong();
    private static final AtomicLong LAST_AT = new AtomicLong();
    private static volatile String LAST_ERROR = "";

    private SendReceipts() {}

    static String category(ApiError e) {
        String c = (e.slug == null ? "" : e.slug).toLowerCase(Locale.ROOT);
        if (c.equals("unsupported_method") || c.equals("unknown_action") || c.equals("removed_action")
                || c.equals("method_not_allowed") || c.equals("unsupported_media_type")
                || c.equals("backend_not_implemented") || c.equals("proxy_not_implemented")) return "unsupported";
        if (c.equals("send_unknown") || c.contains("outcome_unknown")) return "outcome_unknown";
        if (c.contains("rate_limit")) return "rate_limited";
        if (c.equals("send_rejected") || c.equals("internal_error") || c.equals("upload_failed")
                || c.equals("out_of_memory")) return "platform_error";
        if (c.equals("permission_denied") || c.equals("invalid_token") || c.equals("missing_token")
                || c.equals("login_not_found") || c.equals("forbidden") || e.http() == 401 || e.http() == 403)
            return "permission_denied";
        if (c.equals("session_stabilizing") || c.equals("kernel_offline") || c.equals("media_transfer_failed")
                || c.startsWith("outbound_") || c.equals("kernel_search_unavailable")
                || c.equals("overloaded") || c.equals("unavailable") || e.http() == 429 || e.http() == 503)
            return "temporarily_unavailable";
        if (c.contains("target") || c.equals("invalid_channel") || c.equals("payload_too_large")
                || c.equals("invalid_request") || c.equals("bad_request") || c.equals("not_found")
                || c.equals("range_not_satisfiable") || c.equals("login_changed")
                || e.http() == 400 || e.http() == 404 || e.http() == 413 || e.http() == 416)
            return "invalid_target";
        return e.http() == 429 ? "rate_limited" : "platform_error";
    }

    static String retryClass(ApiError e, String category) {
        String code = (e.slug == null ? "" : e.slug).toLowerCase(Locale.ROOT);
        if ("outcome_unknown".equals(category)) return "unknown_outcome";
        if ("rate_limited".equals(category)) return "safe_after_delay";
        if ("temporarily_unavailable".equals(category)) {
            if (code.equals("session_stabilizing") || code.equals("media_transfer_failed")
                    || code.startsWith("outbound_") || code.equals("kernel_offline")
                    || code.equals("overloaded") || code.equals("unavailable"))
                return "safe_after_delay";
            return "safe";
        }
        return "never";
    }

    static long retryAfterMs(ApiError e, String category, String retry) {
        if (!"safe_after_delay".equals(retry)) return 0;
        if (e.retryAfter > 0) return Math.max(1L, e.retryAfter * 1000L);
        return "rate_limited".equals(category) ? 3000L : 1000L;
    }

    static String diagnostic(ApiError e, String category) {
        if (!"platform_error".equals(category) && !"outcome_unknown".equals(category)) return null;
        String code = e.slug == null || e.slug.isEmpty() ? "error" : e.slug;
        return "diag://satori-qq/send/" + code;
    }

    static JSONObject contractError(ApiError e) {
        String category = category(e);
        String retry = retryClass(e, category);
        String slug = e.slug == null || e.slug.isEmpty() ? "send_failed" : e.slug;
        JSONObject error = new JSONObject();
        try {
            error.put("contract", "satori-link/v1");
            error.put("code", slug);
            error.put("message", e.getMessage() == null || e.getMessage().isEmpty() ? slug : e.getMessage());
            error.put("category", category);
            error.put("retry_class", retry);
            if ("safe_after_delay".equals(retry)) error.put("retry_after_ms", retryAfterMs(e, category, retry));
            String diag = diagnostic(e, category);
            if (diag != null) error.put("diagnostic_ref", diag);
        } catch (Exception ignore) {}
        return error;
    }

    static String receiptId() {
        return "rcpt-qq-" + Long.toUnsignedString(ThreadLocalRandomHolder.nextLong(), 16)
                + "-" + Long.toString(SEQ.incrementAndGet() & 0xffff, 16);
    }

    private static final class ThreadLocalRandomHolder {
        static long nextLong() { return ThreadLocalRandom.current().nextLong(); }
    }

    static JSONObject receipt(String idemKey, String status, int requested, int sent, List<String> ids,
                              JSONObject error, String retryClass, Events events) {
        JSONObject receipt = new JSONObject();
        try {
            JSONArray array = new JSONArray();
            if (ids != null) for (String id : ids) if (id != null && !id.isEmpty()) array.put(id);
            receipt.put("receipt_id", receiptId());
            receipt.put("idempotency_key", idemKey == null || idemKey.isEmpty()
                    ? "qq:auto:" + System.currentTimeMillis() + ":" + SEQ.incrementAndGet() : idemKey);
            receipt.put("status", status);
            receipt.put("requested_count", Math.max(1, requested));
            receipt.put("sent_count", Math.max(0, Math.min(sent, Math.max(1, requested))));
            receipt.put("message_ids", array);
            receipt.put("retry_class", retryClass == null ? "never" : retryClass);
            if (events != null) {
                receipt.put("session", new JSONObject().put("id", events.sessionId()).put("epoch", events.sessionEpoch()));
                receipt.put("sequence", events.currentSequence());
            }
            if (error != null) {
                receipt.put("error", error);
                if (error.has("diagnostic_ref")) receipt.put("diagnostic_ref", error.opt("diagnostic_ref"));
            }
        } catch (Exception ignore) {}
        return receipt;
    }

    static JSONObject envelope(Events events, String idemKey, JSONObject payload) {
        JSONObject root = new JSONObject();
        try {
            root.put("contract", "satori-link/v1");
            root.put("kind", "response");
            root.put("layer", "standard");
            if (events != null) {
                root.put("session", new JSONObject().put("id", events.sessionId()).put("epoch", events.sessionEpoch()));
                root.put("sequence", events.currentSequence());
            }
            root.put("timestamp_ms", System.currentTimeMillis());
            root.put("idempotency_key", payload.optString("idempotency_key", idemKey == null ? "" : idemKey));
            root.put("payload", payload);
        } catch (Exception ignore) {}
        return root;
    }

    static JSONObject errorEnvelope(Events events, String idemKey, ApiError e, int requested, int sent,
                                    List<String> ids) {
        String category = category(e);
        String retry = retryClass(e, category);
        String status = sent > 0 ? "partial" : ("outcome_unknown".equals(category) ? "unknown" : "failed");
        if ("outcome_unknown".equals(category) && sent == 0) retry = "unknown_outcome";
        JSONObject payload = receipt(idemKey, status, Math.max(requested, sent + 1), sent, ids,
                contractError(e), retry, events);
        record(status, retry, e.getMessage());
        return envelope(events, idemKey, payload);
    }

    static void record(String status, String retry, String detail) {
        LAST_AT.set(System.currentTimeMillis());
        if (detail != null && !detail.isEmpty()) LAST_ERROR = detail;
        switch (status == null ? "" : status) {
            case "sent" -> OK.incrementAndGet();
            case "partial" -> { PARTIAL.incrementAndGet(); FAILED.incrementAndGet(); }
            case "unknown" -> { UNKNOWN.incrementAndGet(); REJECTED.incrementAndGet(); }
            case "failed" -> {
                if ("safe_after_delay".equals(retry) || "safe".equals(retry)) REJECTED.incrementAndGet();
                else FAILED.incrementAndGet();
            }
            default -> {}
        }
    }

    static boolean shouldStore(String status, String retry) {
        if ("sent".equals(status) || "partial".equals(status) || "unknown".equals(status)) return true;
        return "failed".equals(status) && "never".equals(retry);
    }

    static JSONObject stats() {
        JSONObject out = new JSONObject();
        try {
            out.put("accepted", OK.get());
            out.put("sent", OK.get());
            out.put("partial", PARTIAL.get());
            out.put("failed", FAILED.get());
            out.put("rejected", REJECTED.get());
            out.put("unknown", UNKNOWN.get());
            out.put("outcome_unknown", UNKNOWN.get());
            out.put("last_at_ms", LAST_AT.get());
            out.put("last_error", LAST_ERROR);
        } catch (Exception ignore) {}
        return out;
    }
}
