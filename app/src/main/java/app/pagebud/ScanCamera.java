package app.pagebud;

import android.graphics.Rect;
import android.os.SystemClock;
import android.util.Size;

import androidx.camera.core.*;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import org.opencv.core.*;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** UI thread owns camera binding. The analysis worker owns its OpenCV buffers. */
final class ScanCamera {
    private final ScannerActivity host;
    private final Executor main;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private ScannerEngine.Detector detector;
    private ProcessCameraProvider provider;
    private Preview preview;
    private ImageAnalysis analysis;
    private ImageCapture capture;
    private Camera camera;
    private int generation;
    private boolean taking, torch;

    ScanCamera(ScannerActivity host) {
        this.host = host;
        main = ContextCompat.getMainExecutor(host);
    }

    void start(PreviewView view) {
        stop();
        int token = generation;
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(host);
        future.addListener(
                () -> {
                    if (token != generation || view.getViewPort() == null) return;
                    try {
                        provider = future.get();
                        bind(view, token);
                    } catch (Exception ex) {
                        stop();
                        host.cameraStatus("Camera unavailable. Choose Gallery to import.");
                    }
                },
                main);
    }

    private void bind(PreviewView view, int token) throws CameraInfoUnavailableException {
        int rotation = view.getDisplay().getRotation();
        preview = new Preview.Builder().setTargetRotation(rotation).build();
        preview.setSurfaceProvider(view.getSurfaceProvider());
        analysis =
                new ImageAnalysis.Builder()
                        .setTargetResolution(new Size(640, 480))
                        .setTargetRotation(rotation)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
        ScanTracker tracker = new ScanTracker();
        analysis.setAnalyzer(worker, analyzer(token, tracker));
        capture =
                new ImageCapture.Builder()
                        .setTargetRotation(rotation)
                        .setResolutionSelector(
                                new ResolutionSelector.Builder()
                                        .setResolutionStrategy(
                                                new ResolutionStrategy(
                                                        new Size(4000, 3000),
                                                        ResolutionStrategy
                                                                .FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                                        .build())
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build();
        UseCaseGroup group =
                new UseCaseGroup.Builder()
                        .setViewPort(view.getViewPort())
                        .addUseCase(preview)
                        .addUseCase(analysis)
                        .addUseCase(capture)
                        .build();
        CameraSelector lens =
                provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                        ? CameraSelector.DEFAULT_BACK_CAMERA
                        : CameraSelector.DEFAULT_FRONT_CAMERA;
        mirrored = lens == CameraSelector.DEFAULT_FRONT_CAMERA;
        camera = provider.bindToLifecycle(host, lens, group);
        host.cameraStatus("Frame the page");
    }

    private ImageAnalysis.Analyzer analyzer(int token, ScanTracker tracker) {
        return new ImageAnalysis.Analyzer() {
            private long previous;

            public void analyze(ImageProxy frame) {
                try {
                    long now = SystemClock.elapsedRealtime();
                    if (now - previous < 95) return;
                    previous = now;
                    ScannerEngine.Detection d = detect(frame);
                    float[] points =
                            d == null
                                    ? null
                                    : rotate(d.corners, frame.getImageInfo().getRotationDegrees());
                    boolean stable =
                            tracker.update(
                                    points,
                                    d == null ? 0 : d.score,
                                    d == null ? 0 : d.sharpness,
                                    now);
                    float[] shown = tracker.shown == null ? null : tracker.shown.clone();
                    main.execute(
                            () -> {
                                if (token == generation) host.outline(shown, stable);
                            });
                } catch (IOException | RuntimeException ex) {
                    main.execute(
                            () -> {
                                if (token == generation) {
                                    analysis.clearAnalyzer();
                                    host.cameraStatus("Framing unavailable. Use" + " Capture.");
                                }
                            });
                } finally {
                    frame.close();
                }
            }
        };
    }

    private volatile boolean mirrored;

    private float[] rotate(float[] q, int rotation) {
        float[] out = new float[8];
        for (int i = 0; i < 8; i += 2) {
            float x = q[i], y = q[i + 1];
            switch (rotation) {
                case 90:
                    out[i] = 1 - y;
                    out[i + 1] = x;
                    break;
                case 180:
                    out[i] = 1 - x;
                    out[i + 1] = 1 - y;
                    break;
                case 270:
                    out[i] = y;
                    out[i + 1] = 1 - x;
                    break;
                default:
                    out[i] = x;
                    out[i + 1] = y;
            }
            if (mirrored) out[i] = 1 - out[i];
        }
        return out;
    }

    private ScannerEngine.Detection detect(ImageProxy frame) throws IOException {
        if (detector == null) {
            ScannerEngine.initialize();
            detector = new ScannerEngine.Detector();
        }
        ImageProxy.PlaneProxy plane = frame.getPlanes()[0];
        ByteBuffer data = plane.getBuffer().slice();
        if (!data.isDirect() || plane.getPixelStride() != 1) return null;
        Mat full =
                new Mat(
                        frame.getHeight(),
                        frame.getWidth(),
                        CvType.CV_8UC1,
                        data,
                        plane.getRowStride());
        Mat crop = null;
        try {
            Rect r = frame.getCropRect();
            crop = full.submat(r.top, r.bottom, r.left, r.right);
            return detector.detect(crop, 480);
        } finally {
            if (crop != null) crop.release();
            full.release();
        }
    }

    boolean ready() {
        return camera != null && capture != null;
    }

    void take() {
        if (taking || capture == null || camera == null) return;
        taking = true;
        int token = generation;
        File file = host.temp(".jpg");
        capture.takePicture(
                new ImageCapture.OutputFileOptions.Builder(file).build(),
                main,
                new ImageCapture.OnImageSavedCallback() {
                    public void onImageSaved(ImageCapture.OutputFileResults result) {
                        if (token != generation) {
                            host.discard(file);
                            return;
                        }
                        taking = false;
                        host.received(file);
                    }

                    public void onError(ImageCaptureException error) {
                        host.discard(file);
                        if (token != generation) return;
                        taking = false;
                        host.cameraStatus("Capture failed. Try again.");
                    }
                });
    }

    void torch() {
        if (camera == null || !camera.getCameraInfo().hasFlashUnit()) {
            host.cameraStatus("Flashlight unavailable");
            return;
        }
        torch = !torch;
        int token = generation;
        boolean requested = torch;
        ListenableFuture<Void> change = camera.getCameraControl().enableTorch(requested);
        change.addListener(
                () -> {
                    if (token != generation || torch != requested) return;
                    try {
                        change.get();
                        host.cameraStatus(torch ? "Flashlight on" : "Flashlight off");
                    } catch (Exception ex) {
                        torch = !requested;
                        host.cameraStatus("Flashlight unavailable");
                    }
                },
                main);
    }

    void stop() {
        generation++;
        if (analysis != null) analysis.clearAnalyzer();
        if (provider != null && preview != null && analysis != null && capture != null)
            provider.unbind(preview, analysis, capture);
        preview = null;
        analysis = null;
        capture = null;
        camera = null;
        taking = false;
        torch = false;
    }

    void close() {
        stop();
        worker.execute(
                () -> {
                    if (detector != null) detector.close();
                });
        worker.shutdown();
    }
}
