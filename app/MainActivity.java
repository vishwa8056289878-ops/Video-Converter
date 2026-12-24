package com.fastmedia.converter;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends ComponentActivity {

    private WebView webView;
    private HardwareTranscoder hwTranscoder;
    private FfmpegEngine ffmpegEngine;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean isCancelled = false;
    private String hwCapsJson = "{}";

    private final ActivityResultLauncher<String[]> videoPicker =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris == null || uris.isEmpty()) return;
                ioExecutor.execute(() -> {
                    JSONArray arr = new JSONArray();
                    for (Uri uri : uris) {
                        String name = queryDisplayName(uri);
                        try {
                            String probed = CodecInspector.probeMediaJson(this, uri, name);
                            arr.put(new JSONObject(probed));
                        } catch (Exception ignored) {}
                    }
                    sendEvent("onFilesSelected", arr.toString());
                });
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        hwCapsJson = CodecInspector.getHardwareCapabilitiesJson();
        hwTranscoder = new HardwareTranscoder(this);
        ffmpegEngine = new FfmpegEngine(this);

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        setContentView(webView);

        webView.loadUrl("file:///android_asset/index.html");
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        return "video_" + System.currentTimeMillis() + ".mp4";
    }

    private void sendEvent(String jsFunction, String jsonPayload) {
        String escaped = JSONObject.quote(jsonPayload);
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("window." + jsFunction + "(" + escaped + ");", null);
            }
        });
    }

    private String saveToMediaStore(File tempFile, String outputFileName, String mimeType) throws Exception {
        ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, outputFileName);
        values.put(MediaStore.Video.Media.MIME_TYPE, mimeType);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ConvertedVideos");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
        }

        Uri destUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (destUri == null) throw new Exception("MediaStore insert failed");

        boolean saved = false;
        try (FileInputStream in = new FileInputStream(tempFile);
             OutputStream out = resolver.openOutputStream(destUri, "w")) {
            if (out == null) throw new Exception("Cannot open MediaStore stream");
            byte[] buf = new byte[256 * 1024];
            int len;
            while ((len = in.read(buf)) != -1) {
                out.write(buf, 0, len);
            }
            out.flush();
            saved = true;
        } finally {
            if (!saved) resolver.delete(destUri, null, null);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            resolver.update(destUri, done, null, null);
        }
        // The final MediaStore file is now complete; release the temporary cache copy.
        //noinspection ResultOfMethodCallIgnored
        tempFile.delete();
        return "Movies/ConvertedVideos/" + outputFileName;
    }

    private JSONObject buildConversionPlan(String configJson, boolean forceSoftware, JSONObject sourceFile)
            throws Exception {
        int sourceHeight = sourceFile.optInt("height", 0);
        double sourceFps = 0.0;
        try {
            sourceFps = Double.parseDouble(sourceFile.optString("fps", "0"));
        } catch (NumberFormatException ignored) {}
        return ConversionPlanner.buildPlan(configJson, hwCapsJson, forceSoftware, sourceHeight, sourceFps);
    }

    private void runSingleConversion(JSONObject fileObj, String configJson, int index, int total, boolean forceSoftware, Runnable onNext) {
        if (isCancelled) return;
        try {
            JSONObject plan = buildConversionPlan(configJson, forceSoftware, fileObj);
            String engine = plan.getString("engine");
            String ext = plan.getString("extension");
            String mime = plan.getString("mimeType");
            String label = plan.getString("label");
            if ("unsupported".equals(engine)) {
                emitError(plan.optString("error", "This conversion is not supported in hardware-only mode."));
                return;
            }

            Uri inputUri = Uri.parse(fileObj.getString("uri"));
            String origName = fileObj.getString("name");
            long durationMs = fileObj.optLong("durationMs", 0L);

            String baseName = origName.contains(".") ? origName.substring(0, origName.lastIndexOf('.')) : origName;
            baseName = baseName.replaceAll("[\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
            if (baseName.isEmpty()) baseName = "video";
            String outName = baseName + "_converted_" + System.currentTimeMillis() + "." + ext;
            File tempOut = new File(getCacheDir(), outName);

            JSONObject status = new JSONObject();
            status.put("index", index);
            status.put("total", total);
            status.put("fileName", origName);
            status.put("engineLabel", label);
            sendEvent("onConversionStart", status.toString());

            JSONObject cfg = new JSONObject(configJson);
            boolean allowFallback = "auto".equalsIgnoreCase(cfg.optString("engine", "auto")) && !forceSoftware;

            if ("media3".equals(engine)) {
                hwTranscoder.start(
                        inputUri,
                        tempOut.getAbsolutePath(),
                        plan.getString("videoCodec"),
                        plan.getInt("targetHeight"),
                        plan.getInt("targetFps"),
                        plan.getInt("bitrateBps"),
                        durationMs,
                        new HardwareTranscoder.Callback() {
                            @Override
                            public void onProgress(int percent, double speed, long etaSeconds) {
                                emitProgress(index, total, percent, speed, etaSeconds);
                            }

                            @Override
                            public void onSuccess(String outputPath) {
                                finalizeAndContinue(tempOut, outName, mime, index, total, onNext);
                            }

                            @Override
                            public void onError(String message) {
                                tempOut.delete();
                                if (allowFallback && !isCancelled) {
                                    runSingleConversion(fileObj, configJson, index, total, true, onNext);
                                } else {
                                    emitError(origName + ": " + message);
                                }
                            }
                        }
                );
            } else {
                JSONArray argsArr = plan.getJSONArray("ffmpegArgs");
                List<String> args = new ArrayList<>();
                for (int i = 0; i < argsArr.length(); i++) args.add(argsArr.getString(i));

                ffmpegEngine.run(inputUri, tempOut.getAbsolutePath(), args, durationMs, new FfmpegEngine.Callback() {
                    @Override
                    public void onProgress(int percent, double speed, long etaSeconds) {
                        emitProgress(index, total, percent, speed, etaSeconds);
                    }

                    @Override
                    public void onSuccess(String outputPath) {
                        finalizeAndContinue(tempOut, outName, mime, index, total, onNext);
                    }

                    @Override
                    public void onError(String message, boolean wasCancelled) {
                        tempOut.delete();
                        if (wasCancelled || isCancelled) {
                            emitError("Conversion cancelled.");
                        } else {
                            emitError(origName + ": " + message);
                        }
                    }
                });
            }
        } catch (Exception e) {
            emitError(e.getMessage() != null ? e.getMessage() : "Planning error");
        }
    }

    private void finalizeAndContinue(File tempOut, String outName, String mime, int index, int total, Runnable onNext) {
        ioExecutor.execute(() -> {
            try {
                String savedPath = saveToMediaStore(tempOut, outName, mime);
                JSONObject done = new JSONObject();
                done.put("index", index);
                done.put("total", total);
                done.put("savedPath", savedPath);
                sendEvent("onFileComplete", done.toString());
                onNext.run();
            } catch (Exception e) {
                emitError("Save failed: " + e.getMessage());
            }
        });
    }

    private void emitProgress(int index, int total, int percent, double speed, long etaSeconds) {
        try {
            JSONObject p = new JSONObject();
            p.put("index", index);
            p.put("total", total);
            p.put("percent", percent);
            p.put("speed", speed);
            p.put("etaSeconds", etaSeconds);
            sendEvent("onConversionProgress", p.toString());
        } catch (Exception ignored) {}
    }

    private void emitError(String msg) {
        try {
            JSONObject err = new JSONObject();
            err.put("message", msg);
            sendEvent("onConversionError", err.toString());
        } catch (Exception ignored) {}
    }

    private class AndroidBridge {
        @JavascriptInterface
        public String getDeviceHardwareCaps() {
            return hwCapsJson;
        }

        @JavascriptInterface
        public void pickVideos() {
            runOnUiThread(() -> videoPicker.launch(new String[]{"video/*"}));
        }

        @JavascriptInterface
        public void startBatch(String filesJson, String configJson) {
            isCancelled = false;
            try {
                JSONArray files = new JSONArray(filesJson);
                if (files.length() == 0) return;
                processIndex(files, configJson, 0);
            } catch (Exception e) {
                emitError("Invalid batch data: " + e.getMessage());
            }
        }

        private void processIndex(JSONArray files, String configJson, int idx) {
            if (isCancelled) return;
            if (idx >= files.length()) {
                sendEvent("onBatchComplete", "{\"done\":true}");
                return;
            }
            try {
                JSONObject fileObj = files.getJSONObject(idx);
                runSingleConversion(fileObj, configJson, idx + 1, files.length(), false,
                        () -> processIndex(files, configJson, idx + 1));
            } catch (Exception e) {
                emitError(e.getMessage());
            }
        }

        @JavascriptInterface
        public void cancelConversion() {
            isCancelled = true;
            hwTranscoder.cancel();
            ffmpegEngine.cancel();
        }
    }

    @Override
    protected void onDestroy() {
        isCancelled = true;
        if (hwTranscoder != null) hwTranscoder.cancel();
        if (ffmpegEngine != null) ffmpegEngine.cancel();
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidBridge");
            webView.destroy();
            webView = null;
        }
        ioExecutor.shutdownNow();
        super.onDestroy();
    }
}
