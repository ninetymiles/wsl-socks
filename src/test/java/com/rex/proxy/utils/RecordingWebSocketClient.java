package com.rex.proxy.utils;

import com.google.gson.Gson;
import com.rex.proxy.websocket.control.ControlMessage;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertNotNull;

/**
 * Records control messages and binary frames received from a WebSocket in arrival order.
 *
 * <p>Only frames on the wire are observed, so tests can assert the protocol contract without
 * depending on production pipeline handlers or channel attributes.</p>
 */
public final class RecordingWebSocketClient extends WebSocketListener {

    private final Gson mGson = new Gson();
    private final BlockingQueue<ControlMessage> mResponses = new LinkedBlockingQueue<>();
    private final BlockingQueue<ControlMessage> mEvents = new LinkedBlockingQueue<>();
    private final BlockingQueue<ByteString> mBinaries = new LinkedBlockingQueue<>();
    private final BlockingQueue<Object> mFrames = new LinkedBlockingQueue<>();
    private final CountDownLatch mOpen = new CountDownLatch(1);
    private final CountDownLatch mClosed = new CountDownLatch(1);
    private volatile WebSocket mWebSocket;

    @Override
    public void onOpen(@NotNull WebSocket webSocket, @NotNull Response response) {
        mWebSocket = webSocket;
        mOpen.countDown();
    }

    @Override
    public void onMessage(@NotNull WebSocket webSocket, @NotNull String text) {
        ControlMessage msg = mGson.fromJson(text, ControlMessage.class);
        if (msg == null) {
            return;
        }
        if ("response".equals(msg.type)) {
            mResponses.add(msg);
            mFrames.add(msg);
        } else if ("event".equals(msg.type)) {
            mEvents.add(msg);
            mFrames.add(msg);
        }
    }

    @Override
    public void onMessage(@NotNull WebSocket webSocket, @NotNull ByteString bytes) {
        mBinaries.add(bytes);
        mFrames.add(bytes);
    }

    @Override
    public void onClosing(@NotNull WebSocket webSocket, int code, String reason) {
        webSocket.close(1000, null);
        mClosed.countDown();
    }

    @Override
    public void onClosed(@NotNull WebSocket webSocket, int code, String reason) {
        mClosed.countDown();
    }

    @Override
    public void onFailure(@NotNull WebSocket webSocket, @NotNull Throwable t, Response response) {
        mClosed.countDown();
    }

    public boolean awaitOpen(long timeout, TimeUnit unit) throws InterruptedException {
        return mOpen.await(timeout, unit);
    }

    public boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
        return mClosed.await(timeout, unit);
    }

    public void send(ControlMessage msg) {
        mWebSocket.send(mGson.toJson(msg));
    }

    public void sendText(String text) {
        mWebSocket.send(text);
    }

    public void sendBinary(ByteString bytes) {
        mWebSocket.send(bytes);
    }

    public void close(int code, String reason) {
        mWebSocket.close(code, reason);
    }

    public ControlMessage awaitResponse() throws InterruptedException {
        ControlMessage msg = mResponses.poll(5, TimeUnit.SECONDS);
        assertNotNull("Should receive a control response", msg);
        return msg;
    }

    public ControlMessage awaitEvent() throws InterruptedException {
        ControlMessage msg = mEvents.poll(5, TimeUnit.SECONDS);
        assertNotNull("Should receive a control event", msg);
        return msg;
    }

    public ByteString awaitBinary() throws InterruptedException {
        ByteString bytes = mBinaries.poll(5, TimeUnit.SECONDS);
        assertNotNull("Should receive binary data", bytes);
        return bytes;
    }

    /**
     * Next control response, event or binary frame in arrival order, hello frames excluded
     */
    public Object awaitFrame() throws InterruptedException {
        Object frame = mFrames.poll(5, TimeUnit.SECONDS);
        assertNotNull("Should receive a frame", frame);
        return frame;
    }

    public ControlMessage pollResponse(long millis) throws InterruptedException {
        return mResponses.poll(millis, TimeUnit.MILLISECONDS);
    }

    public ControlMessage pollEvent(long millis) throws InterruptedException {
        return mEvents.poll(millis, TimeUnit.MILLISECONDS);
    }

    public ByteString pollBinary(long millis) throws InterruptedException {
        return mBinaries.poll(millis, TimeUnit.MILLISECONDS);
    }
}
