package home.moonbell;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.util.Size;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** A low-bandwidth front camera preview. Calls run on the same handler. */
final class Preview {
    private final CameraManager manager;
    private final Handler handler;
    private final java.util.function.Consumer<String> failed;
    private ImageReader images;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CaptureRequest request;
    private byte[] jpeg = new byte[0];
    private long lastImage;
    private long sequence;
    private boolean closed;

    Preview(Context context, Handler handler, java.util.function.Consumer<String> failed) {
        this.manager = context.getSystemService(CameraManager.class);
        this.handler = handler;
        this.failed = failed;
    }

    @SuppressLint("MissingPermission")
    void open() {
        try {
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics camera = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT).equals(camera.get(CameraCharacteristics.LENS_FACING)))
                    continue;
                StreamConfigurationMap config = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                Size size = config == null ? null : select(config.getOutputSizes(ImageFormat.JPEG));
                if (size == null) continue;
                Integer orientation = camera.get(CameraCharacteristics.SENSOR_ORIENTATION);
                images = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 2);
                images.setOnImageAvailableListener(this::imageReady, handler);
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice cameraDevice) {
                        if (closed) { cameraDevice.close(); return; }
                        device = cameraDevice;
                        start(orientation == null ? 0 : orientation);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        device.close();
                        if (!closed) failed.accept("camera-disconnected");
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        device.close();
                        if (!closed) failed.accept("camera-error-" + error);
                    }
                }, handler);
                return;
            }
        } catch (Exception failure) {
            failed.accept("camera-open-" + failure.getClass().getSimpleName());
            return;
        }
        failed.accept("front-camera-unavailable");
    }

    private Size select(Size[] sizes) {
        if (sizes == null) return null;
        Size best = null;
        for (Size size : sizes) {
            if (size.getWidth() > 960 || size.getHeight() > 960) continue;
            int distance = Math.abs(size.getWidth()*size.getHeight()-320*240);
            if (best == null || distance < Math.abs(best.getWidth()*best.getHeight()-320*240)) best = size;
        }
        return best;
    }

    private void start(int orientation) {
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(images.getSurface());
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            CameraCharacteristics characteristics=manager.getCameraCharacteristics(device.getId());
            int[] focusModes=characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if(focusModes!=null)for(int focusMode:focusModes){
                if(focusMode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE){
                    builder.set(CaptureRequest.CONTROL_AF_MODE,focusMode);
                    break;
                }
            }
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            builder.set(CaptureRequest.JPEG_ORIENTATION, orientation);
            builder.set(CaptureRequest.JPEG_QUALITY, (byte) 50);
            request = builder.build();
            device.createCaptureSession(Arrays.asList(images.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (closed) { configured.close(); return; }
                    session = configured;
                    handler.post(capture);
                }
                @Override public void onConfigureFailed(CameraCaptureSession failedSession) {
                    failedSession.close();
                    if (!closed) failed.accept("camera-configuration");
                }
            }, handler);
        } catch (Exception e) { failed.accept("camera-start-" + e.getClass().getSimpleName()); }
    }

    private final Runnable capture = new Runnable() {
        @Override public void run() {
            if (closed || session == null) return;
            try {
                session.capture(request, null, handler);
                handler.postDelayed(this, 325);
            } catch (CameraAccessException | RuntimeException e) {
                failed.accept("camera-capture-" + e.getClass().getSimpleName());
            }
        }
    };

    private void imageReady(ImageReader reader) {
        if (closed) return;
        try (Image image = reader.acquireLatestImage()) {
            if (image == null) return;
            ByteBuffer data = image.getPlanes()[0].getBuffer();
            if (data.remaining() <= 0 || data.remaining() > MediaLink.FRAME_LIMIT) return;
            byte[] next = new byte[data.remaining()];
            data.get(next);
            Arrays.fill(jpeg, (byte) 0);
            jpeg = next;
            lastImage = Bell.now();
            sequence++;
        } catch (IllegalStateException ignored) {}
    }

    byte[] latest() {
        return Bell.now() - lastImage < 1800 ? jpeg.clone() : new byte[0];
    }

    long sequence() { return sequence; }

    void close() {
        closed = true;
        handler.removeCallbacks(capture);
        if (session != null) session.close();
        if (device != null) device.close();
        if (images != null) images.close();
        Arrays.fill(jpeg, (byte) 0);
    }
}
