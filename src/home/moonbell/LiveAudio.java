package home.moonbell;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;
import java.io.IOException;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Audio is scoped to a single authenticated video session and never stored. */
final class LiveAudio {
    static final int REQUEST = 4;
    private static final int PACKET = SpeechCodec.FRAME * 3;
    private static final String TAG = "MoonBellAudio";
    private final Bell bell;
    private volatile Source source;
    private volatile Listener listener;
    private volatile long roomVideoToken, remoteVideoToken;
    private volatile long roomVideoUntil;
    private volatile boolean roomAllowed;
    volatile String status = "";

    LiveAudio(Bell bell) { this.bell = bell; }

    private static final class Source {
        final Socket socket;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(6);
        boolean closed;

        Source(Socket socket) { this.socket = socket; }

        synchronized void offer(byte[] frame) {
            if (closed) { Arrays.fill(frame, (byte) 0); return; }
            if (queue.offer(frame)) return;
            byte[] old = queue.poll();
            if (old != null) Arrays.fill(old, (byte) 0);
            if (!queue.offer(frame)) Arrays.fill(frame, (byte) 0);
        }

        synchronized void close() {
            closed = true;
            closeSocket(socket);
            byte[] frame;
            while ((frame = queue.poll()) != null) Arrays.fill(frame, (byte) 0);
        }
    }

    private static final class Listener {
        final Socket socket = new Socket();
        final long token;
        Listener(long token) { this.token = token; }
    }

    boolean allowed() { return roomAllowed; }
    boolean sending() { return source != null; }
    boolean listening() { return listener != null; }
    boolean canListen() { return remoteVideoToken != 0; }
    long roomToken() { return roomVideoToken; }

    synchronized void setRoomAllowed(boolean enabled) {
        roomAllowed = enabled;
        if (!enabled) stopSource();
    }

    synchronized void setRoomVideo(long token, long until) {
        if (roomVideoToken != token) stopSource();
        roomVideoUntil = until;
        roomVideoToken = token;
    }

    private void stopSource() {
        Source old = source;
        source = null;
        if (old != null) old.close();
    }

    void offer(short[] pcm) {
        Source current = source;
        if (current != null) current.offer(SpeechCodec.encode(pcm));
    }

    private synchronized Source admit(long token, Socket socket) {
        if (!roomAllowed || token == 0 || token != roomVideoToken
                || Bell.now() >= roomVideoUntil || !bell.running || bell.mic != Bell.ON || source != null)
            return null;
        source = new Source(socket);
        return source;
    }

    void serve(Wire wire, Socket socket, long token) throws Exception {
        Source current = admit(token, socket);
        if (current == null) {
            wire.send(MediaLink.DENIED, 0, 0, 0, 0, 0);
            return;
        }
        bell.main.post(() -> bell.log("实时声音传输已开始"));
        byte[] packet = new byte[PACKET];
        int packets = 0;
        try {
            socket.setSendBufferSize(4096);
            wire.send(MediaLink.READY, 0, 0, 0, 0, 0);
            while (source == current && bell.running && Bell.now() < roomVideoUntil) {
                byte[] frame = current.queue.poll(200, TimeUnit.MILLISECONDS);
                int length = 0;
                while (frame != null) {
                    System.arraycopy(frame, 0, packet, length, frame.length);
                    length += frame.length;
                    Arrays.fill(frame, (byte) 0);
                    if (length == PACKET) break;
                    frame = current.queue.poll(25, TimeUnit.MILLISECONDS);
                }
                if (source != current || !bell.running || Bell.now() >= roomVideoUntil) break;
                wire.send(MediaLink.READY, length, 0, 0, 0, 0);
                if (length > 0) {
                    byte[] payload = Arrays.copyOf(packet, length);
                    try { wire.sendPayload(payload, PACKET); }
                    finally { Arrays.fill(payload, (byte) 0); }
                    packets++;
                }
            }
        } finally {
            Arrays.fill(packet, (byte) 0);
            synchronized (this) { if (source == current) stopSource(); }
            int count = packets;
            bell.main.post(() -> bell.log("实时声音传输已结束"));
            Log.i(TAG, "room packets=" + count);
        }
    }

    synchronized void setRemoteVideo(long token) {
        if (remoteVideoToken != token) stopListening("");
        remoteVideoToken = token;
    }

    synchronized void toggle(String credential) {
        if (listener != null) {
            stopListening("卧室声音已静音");
            return;
        }
        if (remoteVideoToken == 0) return;
        Listener current = new Listener(remoteVideoToken);
        listener = current;
        status = "正在连接卧室声音…";
        new Thread(() -> receive(current, credential), "moonbell-listen").start();
    }

    synchronized void stopListening(String message) {
        Listener old = listener;
        listener = null;
        status = message;
        if (old != null) closeSocket(old.socket);
    }

    private void receive(Listener current, String credential) {
        AudioTrack output = null;
        String result = "卧室声音已结束";
        int packets = 0;
        short[] pcm = new short[PACKET];
        try (Socket raw = current.socket; Socket path = bell.dial(raw, "media", MediaLink.PORT)) {
            if (listener != current) return;
            Wire wire = bell.remoteWire(path, "media", credential, "moonbell:media:1");
            path.setSoTimeout(2500);
            wire.send(REQUEST, current.token, 0, 0, 0, 0);
            if (wire.receive()[0] != MediaLink.READY) {
                result = "请在卧室端开启声音检测并临时允许听音";
                return;
            }
            output = createPlayback();
            output.play();
            if (listener == current) status = "正在听卧室声音";
            while (listener == current) {
                long[] header = wire.receive();
                if (header[0] != MediaLink.READY) break;
                long size = header[1];
                if (size == 0) continue;
                if (size < 0 || size > PACKET || size % SpeechCodec.FRAME != 0)
                    throw new IOException("audio packet size");
                byte[] data = wire.readPayload((int) size, PACKET);
                try { SpeechCodec.decode(data, pcm); }
                finally { Arrays.fill(data, (byte) 0); }
                if (listener != current) break;
                if (output.write(pcm, 0, (int) size) != size) throw new IOException("audio playback");
                packets++;
            }
        } catch (Exception failure) {
            if (listener == current) {
                result = "卧室声音已中断";
                Log.i(TAG, "receiver end=" + failure.getClass().getSimpleName());
            }
        } finally {
            Arrays.fill(pcm, (short) 0);
            if (output != null) {
                try { output.pause(); output.flush(); } catch (IllegalStateException ignored) {}
                output.release();
            }
            synchronized (this) { if (listener == current) stopListening(result); }
            Log.i(TAG, "receiver packets=" + packets);
        }
    }

    private static AudioTrack createPlayback() throws IOException {
        int minimum = AudioTrack.getMinBufferSize(SpeechCodec.RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("audio output unavailable");
        AudioTrack track = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(SpeechCodec.RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(Math.max(minimum, PACKET * 2)).build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            track.release();
            throw new IOException("audio output unavailable");
        }
        return track;
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }
}
