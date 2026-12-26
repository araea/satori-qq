package com.satori.qq.net;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One WebSocket connection; server->client frames are unmasked.
 *
 * <p>写帧不在事件线程上做。QQ 内核回调、Monitor 心跳都可能同时给同一条连接发帧；在回调线程里
 * 直接 {@code write()+flush()} 时，一个不读数据的本机客户端就能把全局事件锁和 QQ 的 kernel
 * 回调线程一起堵住。这里给每条连接一条有界发送队列和一个写线程：入队是内存操作，网络慢只影响
 * 它自己；队列超过上限说明对方已经不读了，直接断开，绝不无限攒内存。
 */
public final class WsConn {
    private static final int MAX_QUEUED_FRAMES = 512;
    private static final AtomicInteger WRITERS = new AtomicInteger();

    private static final class Frame {
        final int opcode;
        final byte[] payload;
        Frame(int opcode, byte[] payload) { this.opcode = opcode; this.payload = payload; }
    }

    private final Socket socket;
    private final OutputStream out;
    /** 可超时获取：对端不读时写线程可能卡在 write()，关闭路径不能被它拖住。 */
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ArrayDeque<Frame> outbox = new ArrayDeque<>();
    private volatile boolean closed;
    private volatile boolean closing;
    // Liveness for the server-side heartbeat: any inbound frame (data or pong) proves the peer is
    // still there, so the reaper can drop half-open sockets that TCP alone will not report.
    private volatile long lastInboundMs = System.currentTimeMillis();
    private volatile long lastPingMs;
    private long enqueuedFrames;
    private long writtenFrames;

    WsConn(Socket socket, OutputStream out) {
        this.socket = socket;
        this.out = out;
        Thread writer = new Thread(this::writeLoop,
                "pool-6-thread-" + (WRITERS.incrementAndGet() % 100));
        writer.setDaemon(true);
        writer.start();
    }

    /** Called by the frame reader for every inbound frame, cheap and lock-free. */
    void noteInbound() { lastInboundMs = System.currentTimeMillis(); }

    public long lastInboundMs() { return lastInboundMs; }

    public long lastPingMs() { return lastPingMs; }

    /** Server-initiated WebSocket ping. Clients answer with a pong, which is what marks them live. */
    public void sendPing() {
        lastPingMs = System.currentTimeMillis();
        enqueue(0x9, new byte[0]);
    }

    /** Mark an application-level Satori PING; any inbound frame (OP_PONG) proves liveness. */
    public void markPing() {
        lastPingMs = System.currentTimeMillis();
    }

    public void send(String text) {
        try {
            enqueue(0x1, text.getBytes("UTF-8"));
        } catch (Throwable t) {
            close();
        }
    }

    /** Send an already UTF-8-encoded JSON payload as a text frame. */
    public void sendJsonBytes(byte[] json) {
        if (json == null) return;
        enqueue(0x1, json);
    }

    void sendPong(byte[] payload) { enqueue(0xA, payload); }

    private void enqueue(int opcode, byte[] payload) {
        if (closed || closing) return;
        synchronized (outbox) {
            if (closed || closing) return;
            if (outbox.size() >= MAX_QUEUED_FRAMES) {
                // The peer stopped reading. Closing is better than growing without bound.
                closed = true;
                outbox.clear();
                outbox.notifyAll();
                try { socket.close(); } catch (Throwable ignore) {}
                return;
            }
            outbox.addLast(new Frame(opcode, payload));
            enqueuedFrames++;
            outbox.notifyAll();
        }
    }

    private void writeLoop() {
        try {
            while (true) {
                ArrayList<Frame> batch = new ArrayList<>();
                int bytes = 0;
                synchronized (outbox) {
                    while (!closed && outbox.isEmpty()) outbox.wait();
                    if (closed) return;
                    while (!outbox.isEmpty() && batch.size() < 256 && bytes < 512 * 1024) {
                        Frame frame = outbox.pollFirst();
                        if (frame == null) break;
                        batch.add(frame);
                        bytes += frame.payload.length + 10;
                    }
                }
                if (batch.isEmpty()) continue;
                writeLock.lock();
                try {
                    if (closed) return;
                    // 一次 flush 写出这一批：高流量群里的 100 条事件不再对应 100 次 write/flush
                    // 系统调用，也避免每帧一个小包把本机回环打碎。
                    ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(256, bytes));
                    for (Frame frame : batch) writeFrame(buffer, frame.opcode, frame.payload);
                    out.write(buffer.toByteArray());
                    out.flush();
                } finally {
                    writeLock.unlock();
                }
                synchronized (outbox) {
                    writtenFrames += batch.size();
                    outbox.notifyAll();
                }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            close();
        }
    }

    /**
     * 协议层关闭帧要赶在 socket 关闭前写出去。先把队列封口，再拿到写锁同步写一帧，之后 close。
     * 入队中的事件帧在封口前已经排好，写线程会先写它们，顺序不乱。
     */
    public void sendClose() { closeWithOpcode(0x8, new byte[0]); }

    /** 带关闭码的关闭帧（协议里 4004 是令牌不对），随后断开。 */
    public void closeWith(int code) {
        closeWithOpcode(0x8, new byte[]{(byte) (code >>> 8), (byte) code});
    }

    private void closeWithOpcode(int opcode, byte[] payload) {
        closing = true;
        boolean locked = false;
        try {
            locked = writeLock.tryLock(200, TimeUnit.MILLISECONDS);
            if (locked && !closed) {
                writeFrame(opcode, payload);
                out.flush();
            }
        } catch (Throwable ignore) {
        } finally {
            if (locked) writeLock.unlock();
            close();
        }
    }

    /** 等已入队的帧真正写到 socket（测试与受控关停用；事件路径不调用）。 */
    public boolean flush(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(1, timeoutMs);
        synchronized (outbox) {
            while (!closed && writtenFrames < enqueuedFrames) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) return false;
                try { outbox.wait(left); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return writtenFrames >= enqueuedFrames;
        }
    }

    public void close() {
        closed = true;
        synchronized (outbox) {
            outbox.notifyAll();
        }
        try { socket.close(); } catch (Throwable ignore) {}
    }

    /** 把一帧写进目标流；调用方决定是逐帧 flush 还是攒一批一次写。 */
    private static void writeFrame(ByteArrayOutputStream target, int opcode, byte[] payload) {
        int len = payload.length;
        target.write(0x80 | (opcode & 0x0F)); // FIN + opcode
        if (len < 126) {
            target.write(len);
        } else if (len < 65536) {
            target.write(126);
            target.write((len >>> 8) & 0xFF);
            target.write(len & 0xFF);
        } else {
            target.write(127);
            for (int i = 7; i >= 0; i--) target.write((byte) (((long) len >>> (8 * i)) & 0xFF));
        }
        target.write(payload, 0, payload.length);
    }

    /** 协议层关闭帧要立刻落到连接上，不经过攒批。 */
    private void writeFrame(int opcode, byte[] payload) throws Exception {
        ByteArrayOutputStream one = new ByteArrayOutputStream(payload.length + 10);
        writeFrame(one, opcode, payload);
        out.write(one.toByteArray());
    }
}
