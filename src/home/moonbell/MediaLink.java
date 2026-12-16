package home.moonbell;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.*;
import android.os.Handler;
import android.util.Log;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.*;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

final class MediaLink {
    static final int PORT = 42368;
    static final int VOICE = 1, VIEW = 2, FRAME = 3;
    static final int DENIED = 0, READY = 1, BUSY = 2, FAILED = 3;
    static final int SAMPLE_RATE = 16000, VOICE_LIMIT = SAMPLE_RATE * 2 * 6;
    static final int FRAME_LIMIT = 256 * 1024;
    static final long VIEW_LIMIT = 45000, FRAME_TIMEOUT = 4000;
    private static final String VIDEO_LOG = "MoonBellVideo";
    private static final int STREAM_VERSION = 1;
    private static final int VIDEO_READ_TIMEOUT = 6500;
    private static final long STREAM_BYTES_PER_SECOND = 48_000;
    private static final long STREAM_MIN_INTERVAL = 325;
    private final Bell bell;
    final LiveAudio liveAudio;
    private final ExecutorService workers = Executors.newFixedThreadPool(3);
    private final AtomicInteger peers = new AtomicInteger();
    private final AtomicBoolean viewing = new AtomicBoolean();
    private final Object outputLock = new Object();
    private final Handler main;
    volatile String roomCode = Wire.code();
    private volatile String remoteCode = "";
    volatile String voiceStatus = "", videoStatus = "";
    volatile boolean voiceAllowed, watching;
    volatile boolean hosting;
    volatile long cameraUntil;
    volatile Bitmap bitmap;
    private volatile ServerSocket server;
    private volatile Socket viewerSocket;
    private volatile Socket voiceSocket;
    private volatile TalkCapture capture;
    private AudioTrack speaker;
    private Preview camera;
    private Socket cameraOwner;
    private long lastFrameRequest;
    private long cameraStarted;
    private boolean streamingCamera;
    private volatile long clientViewGeneration;
    private volatile long suppressAudioUntil;

    MediaLink(Bell bell) {
        this.bell = bell;
        main = bell.main;
        liveAudio = new LiveAudio(bell);
    }

    void host() {
        new Thread(() -> {
            try (ServerSocket listener = new ServerSocket()) {
                server = listener;
                if (!bell.running) return;
                listener.setReuseAddress(true);
                listener.bind(new InetSocketAddress(PORT), 3);
                hosting = true;
                while (bell.running) {
                    Socket socket = listener.accept();
                    if (!bell.running || !Wire.allowed(socket.getInetAddress())) {
                        socket.close();
                        continue;
                    }
                    if (peers.incrementAndGet() > 3) {
                        peers.decrementAndGet();
                        socket.close();
                        continue;
                    }
                    bell.sockets.add(socket);
                    if (!bell.running) {
                        bell.sockets.remove(socket);
                        peers.decrementAndGet();
                        socket.close();
                        continue;
                    }
                    try { workers.execute(() -> handle(socket)); }
                    catch (RejectedExecutionException e) {
                        bell.sockets.remove(socket);
                        peers.decrementAndGet();
                        socket.close();
                    }
                }
            } catch (IOException e) {
                if (bell.running) main.post(() -> bell.log("喊话与视频端口不可用"));
            } finally {
                hosting = false;
            }
        }, "moonbell-media-listener").start();
    }

    private void handle(Socket socket) {
        try (Socket ignored = socket) {
            String credential = roomCode;
            Wire wire = new Wire(socket, credential, true, "moonbell:media:1");
            long[] request = wire.receive();
            if (request[0] == VOICE) receiveSpeech(wire, credential, request[1]);
            if (request[0] == VIEW) serveVideo(wire, socket, credential, request[1] == STREAM_VERSION);
            if (request[0] == LiveAudio.REQUEST) liveAudio.serve(wire, socket, request[1]);
        } catch (Exception ignored) {
            // An interrupted media connection does not change the alert connection.
        } finally {
            bell.sockets.remove(socket);
            peers.decrementAndGet();
        }
    }
    void handlePrivate(Socket socket,Wire wire)throws Exception{
        long[] request=wire.receive();
        if(request[0]==VOICE)receiveSpeech(wire,roomCode,request[1]);
        if(request[0]==VIEW)serveVideo(wire,socket,roomCode,request[1]==STREAM_VERSION);
        if(request[0]==LiveAudio.REQUEST)liveAudio.serve(wire,socket,request[1]);
    }

    private void receiveSpeech(Wire wire, String credential, long size) throws Exception {
        if (!voiceAllowed || !credential.equals(roomCode) || size < 320 || size > VOICE_LIMIT || size % 2 != 0) {
            reply(wire, DENIED, 0);
            return;
        }
        reply(wire, READY, 0);
        byte[] audio = wire.readPayload((int) size, VOICE_LIMIT);
        long deadline = Bell.now() + 1800;
        FutureTask<Integer> task = new FutureTask<>(() -> {
            try {
                if (!bell.running || Bell.now() >= deadline || !voiceAllowed || !credential.equals(roomCode))
                    return DENIED;
                if (speaker != null) return BUSY;
                return playSpeech(audio);
            } finally {
                Arrays.fill(audio, (byte) 0);
            }
        });
        main.post(task);
        reply(wire, task.get(2500, TimeUnit.MILLISECONDS), 0);
    }

    private int playSpeech(byte[] audio) {
        AudioManager manager = bell.getSystemService(AudioManager.class);
        if (manager != null && manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) return FAILED;
        try {
            AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(audio.length).build();
            speaker = track;
            if (track.write(audio, 0, audio.length) != audio.length) throw new IOException();
            synchronized (outputLock) { suppressAudioUntil = Bell.now() + audio.length / 32 + 600; }
            track.play();
            bell.log("正在播放远程喊话");
            main.postDelayed(() -> { if (speaker == track) stopSpeech(); }, audio.length / 32 + 140);
            return READY;
        } catch (Exception e) {
            stopSpeech();
            return FAILED;
        }
    }

    private void stopSpeech() {
        if (speaker == null) return;
        try { speaker.stop(); } catch (IllegalStateException ignored) {}
        speaker.release();
        speaker = null;
    }

    boolean suppressesDetection() {
        synchronized (outputLock) { return Bell.now() < suppressAudioUntil; }
    }

    private void serveVideo(Wire wire, Socket socket, String credential, boolean streaming) throws Exception {
        if (!viewing.compareAndSet(false, true)) {
            reply(wire, BUSY, 0);
            return;
        }
        try {
            FutureTask<Integer> open = new FutureTask<>(() -> startCamera(socket, credential, streaming));
            main.post(open);
            int answer;
            try { answer = open.get(2500, TimeUnit.MILLISECONDS); }
            catch (TimeoutException e) { open.cancel(false); throw e; }
            wire.send(answer, 0, streaming ? STREAM_VERSION : 0,
                answer == READY && streaming ? liveAudio.roomToken() : 0, 0, 0);
            if (answer != READY) return;
            if (streaming) {
                streamVideo(wire, socket, credential);
                return;
            }
            while (bell.running) {
                long[] request = wire.receive();
                if (request[0] != FRAME) return;
                FutureTask<byte[]> frame = new FutureTask<>(() -> readFrame(socket, credential));
                main.post(frame);
                byte[] data = frame.get(2500, TimeUnit.MILLISECONDS);
                if (data == null) {
                    reply(wire, DENIED, 0);
                    return;
                }
                reply(wire, READY, data.length);
                if (data.length > 0) {
                    try { wire.sendPayload(data, FRAME_LIMIT); }
                    finally { Arrays.fill(data, (byte) 0); }
                }
            }
        } catch (Exception failure) {
            Log.i(VIDEO_LOG, "room transport ended: " + failure.getClass().getSimpleName());
            throw failure;
        } finally {
            main.post(() -> {
                if (cameraOwner == socket) closeCamera("视频查看已结束");
                viewing.set(false);
            });
        }
    }

    private void streamVideo(Wire wire, Socket socket, String credential) throws Exception {
        socket.setSendBufferSize(32 * 1024);
        long nextFrameAt = 0;
        long lastPacketAt = Bell.now();
        long lastSequence = 0;
        long started = lastPacketAt;
        int sent = 0;
        long sentBytes = 0;
        try {
            while (bell.running) {
                long time = Bell.now();
                if (time < nextFrameAt) {
                    Thread.sleep(Math.min(125, nextFrameAt - time));
                    continue;
                }
                long sequence = lastSequence;
                FutureTask<VideoFrame> capture = new FutureTask<>(() -> {
                    if (!cameraAvailable(socket, credential)) return null;
                    return camera.sequence() == sequence ? VideoFrame.EMPTY
                        : new VideoFrame(camera.sequence(), camera.latest());
                });
                main.post(capture);
                VideoFrame frame = capture.get(2500, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    reply(wire, DENIED, 0);
                    return;
                }
                if (frame.data.length == 0) {
                    if (time - lastPacketAt >= 1000) {
                        reply(wire, READY, 0);
                        lastPacketAt = Bell.now();
                    }
                    Thread.sleep(100);
                    continue;
                }
                try {
                    reply(wire, READY, frame.data.length);
                    wire.sendPayload(frame.data, FRAME_LIMIT);
                    lastSequence = frame.sequence;
                    sent++;
                    sentBytes += frame.data.length;
                    lastPacketAt = Bell.now();
                    nextFrameAt = Math.max(lastPacketAt, time + Math.max(STREAM_MIN_INTERVAL,
                        (frame.data.length * 1000L + STREAM_BYTES_PER_SECOND - 1) / STREAM_BYTES_PER_SECOND));
                } finally {
                    Arrays.fill(frame.data, (byte) 0);
                }
            }
        } finally {
            Log.i(VIDEO_LOG, "room stream frames=" + sent + " bytes=" + sentBytes
                + " elapsedMs=" + (Bell.now() - started));
        }
    }

    private static final class VideoFrame {
        static final VideoFrame EMPTY = new VideoFrame(0, new byte[0]);
        final long sequence;
        final byte[] data;

        VideoFrame(long sequence, byte[] data) {
            this.sequence = sequence;
            this.data = data;
        }
    }

    private int startCamera(Socket owner, String credential, boolean streaming) {
        if (!bell.running || Bell.now() >= cameraUntil || !credential.equals(roomCode)) return DENIED;
        if (cameraOwner != null) return BUSY;
        cameraOwner = owner;
        streamingCamera = streaming;
        cameraStarted = lastFrameRequest = Bell.now();
        if (streaming) {
            long token;
            do { token = Wire.rng.nextLong(); } while (token == 0);
            liveAudio.setRoomVideo(token, Math.min(cameraUntil, cameraStarted + VIEW_LIMIT));
        }
        camera = new Preview(bell, main, reason -> {
            Log.w(VIDEO_LOG, reason);
            if (cameraOwner == owner) closeCamera("摄像头不可用，请检查卧室手机");
        });
        bell.foreground();
        bell.log("正在远程查看前置摄像头");
        camera.open();
        return cameraOwner == owner ? READY : FAILED;
    }

    private byte[] readFrame(Socket owner, String credential) {
        if (!cameraAvailable(owner, credential)) return null;
        lastFrameRequest = Bell.now();
        return camera.latest();
    }

    private boolean cameraAvailable(Socket owner, String credential) {
        long time = Bell.now();
        return cameraOwner == owner && credential.equals(roomCode) && time < cameraUntil
            && time - cameraStarted < VIEW_LIMIT && camera != null;
    }

    private void closeCamera(String reason) {
        if (cameraOwner == null) return;
        liveAudio.setRoomVideo(0, 0);
        Socket owner = cameraOwner;
        cameraOwner = null;
        Preview old = camera;
        camera = null;
        if (old != null) old.close();
        closeSocket(owner);
        try { if (bell.running) bell.foreground(); } catch (RuntimeException ignored) {}
        bell.log(reason);
    }

    boolean cameraActive() { return cameraOwner != null; }

    void allowCamera(int minutes) {
        if ((!hosting && bell.privateLink==null) || !bell.running) return;
        cameraUntil = Bell.now() + minutes * 60000L;
        try {
            bell.foreground();
            bell.log("已临时允许视频查看 · " + minutes + " 分钟");
        } catch (RuntimeException e) {
            cameraUntil = 0;
            bell.log("系统拒绝开启视频权限");
        }
    }

    void revokeCamera() {
        cameraUntil = 0;
        liveAudio.setRoomAllowed(false);
        if (cameraActive()) closeCamera("卧室端已关闭视频");
        else if (bell.running) bell.foreground();
    }

    void allowVoice(boolean enabled) {
        voiceAllowed = enabled;
        if (!enabled) stopSpeech();
        bell.foreground();
    }

    void refreshRoom() {
        long time = Bell.now();
        if (cameraUntil != 0 && time >= cameraUntil) revokeCamera();
        if (cameraActive() && (time-cameraStarted >= VIEW_LIMIT
                || !streamingCamera && time-lastFrameRequest >= FRAME_TIMEOUT))
            closeCamera("视频超时，摄像头已关闭");
    }

    private static void reply(Wire wire, int status, int size) throws Exception {
        wire.send(status, size, 0, 0, 0, 0);
    }

    boolean hasRemoteCode() { return bell.privateLink!=null || !remoteCode.isEmpty(); }

    String remoteCode() { return remoteCode; }

    void toggleListening() { liveAudio.toggle(remoteCode); }

    void setRemoteCode(String code) {
        cancelSpeech();
        endWatching("");
        remoteCode = code;
        voiceStatus = "";
        bell.rememberDirectReceiver();
    }

    void toggleWatching() {
        if (watching) { endWatching("已停止查看"); return; }
        if (!bell.online || !hasRemoteCode()) return;
        watching = true;
        videoStatus = "正在连接卧室摄像头…";
        bitmap = null;
        final long time = ++clientViewGeneration;
        String code = remoteCode;
        long deadline = Bell.now() + VIEW_LIMIT;
        main.postDelayed(() -> {
            if (viewerActive(time)) endWatching("本次视频查看已结束");
        }, VIEW_LIMIT);
        workers.execute(() -> viewFromRoom(time, code, deadline));
    }

    private boolean viewerActive(long generation) {
        return watching && clientViewGeneration == generation;
    }

    private synchronized boolean registerViewer(long generation, Socket socket) {
        if (!viewerActive(generation)) return false;
        viewerSocket = socket;
        return true;
    }

    private synchronized void clearViewer(Socket socket) {
        if (viewerSocket == socket) viewerSocket = null;
    }

    private void viewFromRoom(long generation, String code, long deadline) {
        String result = "本次视频查看已结束";
        for (int attempt = 0; attempt < 3 && viewerActive(generation) && Bell.now() < deadline; attempt++) {
            try {
                result = receiveVideo(generation, code, deadline);
                break;
            } catch (javax.crypto.AEADBadTagException e) {
                result = "控制码错误，或卧室端会话已重启";
                break;
            } catch (ProtocolException e) {
                result = "卧室端返回了无效的视频画面";
                break;
            } catch (IOException e) {
                result = "视频连接中断";
                if (attempt == 2 || !viewerActive(generation) || deadline - Bell.now() < 3000) break;
                publishVideo(generation, null, "视频连接中断，正在重连…");
                try { Thread.sleep(650L * (attempt + 1)); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); break; }
            } catch (Exception e) {
                result = "视频连接失败";
                break;
            }
        }
        String status = result;
        main.post(() -> { if (viewerActive(generation)) endWatching(status); });
    }

    private String receiveVideo(long generation, String code, long deadline) throws Exception {
        Socket socket = new Socket();
        String stage = "dial";
        int frames = 0;
        long bytes = 0;
        long started = Bell.now();
        String ending = "completed";
        try (Socket base = socket) {
            if (!registerViewer(generation, socket)) return "";
            try (Socket path = bell.dial(base, "media", PORT)) {
                if (!viewerActive(generation)) return "";
                stage = "secure-handshake";
                Wire wire = bell.remoteWire(path, "media", code, "moonbell:media:1");
                path.setSoTimeout(VIDEO_READ_TIMEOUT);
                stage = "authorize";
                wire.send(VIEW, STREAM_VERSION, 0, 0, 0, 0);
                long[] opening = wire.receive();
                if (opening[0] != READY) {
                    ending = "room-status-" + opening[0];
                    return opening[0] == BUSY ? "另有设备正在查看" : "卧室端未允许临时查看，或前置摄像头不可用";
                }
                boolean streaming = opening[2] == STREAM_VERSION;
                main.post(() -> {
                    if (viewerActive(generation)) liveAudio.setRemoteVideo(streaming ? opening[3] : 0);
                });
                long lastFrame = Bell.now();
                while (viewerActive(generation) && Bell.now() < deadline) {
                    stage = "frame-header";
                    if (!streaming) wire.send(FRAME, 0, 0, 0, 0, 0);
                    long[] header = wire.receive();
                    if (header[0] != READY) {
                        ending = "view-ended-by-room";
                        return "卧室端已关闭视频或查看已到期";
                    }
                    if (header[1] < 0 || header[1] > FRAME_LIMIT) throw new ProtocolException("video frame size");
                    int length = (int) header[1];
                    if (length == 0) {
                        long gap = Bell.now() - lastFrame;
                        if (gap > 7000) {
                            ending = "camera-no-frames";
                            return "持续未收到画面，请检查卧室端相机状态";
                        }
                        if (gap > 2200) publishVideo(generation, null, "正在等待新画面…");
                    } else {
                        stage = "frame-payload";
                        byte[] jpeg = wire.readPayload(length, FRAME_LIMIT);
                        bytes += length;
                        try {
                            stage = "frame-decode";
                            Bitmap frame = decodeFrame(jpeg);
                            frames++;
                            lastFrame = Bell.now();
                            publishVideo(generation, frame, "正在查看卧室画面");
                        } finally { Arrays.fill(jpeg, (byte) 0); }
                    }
                    if (!streaming) Thread.sleep(230);
                }
                return "本次视频查看已结束";
            }
        } catch (Exception failure) {
            ending = failure.getClass().getSimpleName();
            throw failure;
        } finally {
            clearViewer(socket);
            main.post(() -> {
                if (viewerActive(generation)) liveAudio.setRemoteVideo(0);
            });
            Log.i(VIDEO_LOG, "receiver stage=" + stage + " frames=" + frames + " bytes=" + bytes
                + " elapsedMs=" + (Bell.now() - started) + " end=" + ending);
        }
    }

    private static Bitmap decodeFrame(byte[] jpeg) throws IOException {
        BitmapFactory.Options limits = new BitmapFactory.Options();
        limits.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, limits);
        if (limits.outWidth <= 0 || limits.outHeight <= 0 || limits.outWidth > 960 || limits.outHeight > 960)
            throw new ProtocolException("video frame dimensions");
        Bitmap frame = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (frame == null) throw new ProtocolException("video decode");
        int orientation;
        try {
            orientation = new ExifInterface(new ByteArrayInputStream(jpeg)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException unsupportedMetadata) {
            return frame;
        }
        int degrees = orientation == ExifInterface.ORIENTATION_ROTATE_90 ? 90
            : orientation == ExifInterface.ORIENTATION_ROTATE_180 ? 180
            : orientation == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
        if (degrees == 0) return frame;
        android.graphics.Matrix rotation = new android.graphics.Matrix();
        rotation.setRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(frame, 0, 0, frame.getWidth(), frame.getHeight(), rotation, true);
        if (rotated != frame) frame.recycle();
        return rotated;
    }

    private void publishVideo(long generation, Bitmap frame, String status) {
        main.post(() -> {
            if (!viewerActive(generation)) return;
            bitmap = frame;
            videoStatus = status;
        });
    }

    synchronized void endWatching(String status) {
        watching = false;
        clientViewGeneration++;
        bitmap = null;
        videoStatus = status;
        liveAudio.setRemoteVideo(0);
        closeSocket(viewerSocket);
    }

    void startSpeaking() {
        if (!bell.online || !hasRemoteCode() || capture != null || voiceSocket != null) return;
        if (liveAudio.listening()) liveAudio.stopListening("喊话已静音卧室声音，可再次开启");
        TalkCapture task = new TalkCapture();
        capture = task;
        voiceStatus = "正在录音 · 松开发送";
        workers.execute(() -> takeSpeech(task));
    }

    void finishSpeaking() {
        if (capture != null) capture.release = true;
    }

    void cancelSpeech() {
        if (capture != null) capture.cancel = true;
        closeSocket(voiceSocket);
    }

    private void takeSpeech(TalkCapture task) {
        byte[] bytes = new byte[VOICE_LIMIT];
        try {
            int size = task.record(bytes);
            if (task.cancel || !bell.running) return;
            if (size < 320) { voiceStatus = "说话时间太短，请再试一次"; return; }
            voiceStatus = "正在发送喊话…";
            String code = remoteCode;
            Socket socket = new Socket();
            voiceSocket = socket;
            try (Socket ignored = socket;Socket path=bell.dial(socket,"media",PORT)) {
                if (task.cancel || !bell.running) return;
                Wire wire = bell.remoteWire(path,"media",code,"moonbell:media:1");
                wire.send(VOICE, size, 0, 0, 0, 0);
                if (wire.receive()[0] != READY) {
                    voiceStatus = "请在卧室端允许远程喊话";
                    return;
                }
                if (task.cancel || !bell.running) return;
                byte[] utterance = Arrays.copyOf(bytes, size);
                try { wire.sendPayload(utterance, VOICE_LIMIT); }
                finally { Arrays.fill(utterance, (byte) 0); }
                long answer = wire.receive()[0];
                voiceStatus = answer == READY ? "卧室手机已开始播放" : answer == BUSY
                    ? "卧室手机正在播放另一条喊话" : "卧室手机未播放，请检查媒体音量与权限";
            } finally {
                if (voiceSocket == socket) voiceSocket = null;
            }
        } catch (Exception e) {
            if (!task.cancel) voiceStatus = "喊话失败，请检查连接、控制码和麦克风权限";
        } finally {
            Arrays.fill(bytes, (byte) 0);
            if (task.cancel) voiceStatus = "已取消喊话";
            if (capture == task) capture = null;
        }
    }

    private static void closeSocket(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
    }

    void shutdown() {
        cancelSpeech();
        endWatching("");
        stopSpeech();
        closeCamera("已停止视频");
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        workers.shutdownNow();
    }

    private static final class TalkCapture {
        volatile boolean release, cancel;
        int record(byte[] buffer) throws IOException {
            if (cancel || release) return 0;
            int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IOException();
            AudioRecord microphone = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, 3200));
            try {
                microphone.startRecording();
                if (microphone.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException();
                int length = 0;
                while (!cancel && !release && length < buffer.length) {
                    int n = microphone.read(buffer, length, Math.min(buffer.length - length, 640));
                    if (n <= 0) throw new IOException();
                    length += n;
                }
                return length & ~1;
            } finally {
                try { microphone.stop(); } catch (IllegalStateException ignored) {}
                microphone.release();
            }
        }
    }
}
