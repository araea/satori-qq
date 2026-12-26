package com.satori.qq.core;

public final class SenderErrorTest {
    public static void main(String[] args) {
        ApiError unk = Sender.classifySendFailure(-2, "send outcome unknown; confirmation timeout; do not retry; message_id=123");
        check(unk.http() == 503 && "send_unknown".equals(unk.slug), "-2 maps to 503 send_unknown");

        ApiError media = Sender.classifySendFailure(-1, "rich media transfer failed");
        check(media.http() == 503 && "media_transfer_failed".equals(media.slug) && media.retryAfter == 2, "rich media failure -> 503 retryable");
        check(ApiError.isKernelNeutral(media), "media transfer failure kernel-neutral");

        ApiError mface = Sender.classifySendFailure(-13100, "");
        check(mface.http() == 400 && "send_rejected".equals(mface.slug) && mface.getMessage().contains("-13100"), "-13100 -> 400 send_rejected");
        check(ApiError.isKernelNeutral(mface), "send_rejected kernel-neutral (no circuit trip)");

        ApiError c120 = Sender.classifySendFailure(120, "");
        check(c120.http() == 400 && "send_rejected".equals(c120.slug) && c120.getMessage().contains("(code=120)"), "code 120 -> 400 send_rejected");

        ApiError c110 = Sender.classifySendFailure(110, "发送失败，你已被移出该群");
        check(c110.http() == 400 && c110.getMessage().contains("被移出该群"), "code 110 keeps kernel wording");

        // Media-transfer wording with a -2 timeout code must stay unknown (never blind-resend).
        ApiError unkMedia = Sender.classifySendFailure(-2, "rich media transfer failed");
        check(unkMedia.http() == 503 && "send_unknown".equals(unkMedia.slug), "-2 always unknown first");

        System.out.println("SenderErrorTest OK");
    }
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
}
