package com.prismraw.camera;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import org.json.JSONObject;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Bounded per-run evidence. Published to Download/JCam so it can be pulled without root. */
final class InstantDiag {
    static final String FOLDER="Download/JCam/";

    static JSONObject device() {
        JSONObject o = new JSONObject();
        try {
            long page = 4096;
            try { page = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE); } catch (Throwable ignored) {}
            o.put("model", Build.MODEL).put("device", Build.DEVICE).put("hardware", Build.HARDWARE)
                .put("sdk", Build.VERSION.SDK_INT).put("pageSize", page)
                .put("soc", Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL : "")
                .put("cores", Runtime.getRuntime().availableProcessors());
        } catch (Exception ignored) {}
        return o;
    }

    static void publish(Context c, String name, JSONObject value) {
        String text;
        try { text = value.toString(2); } catch (Exception e) { return; }
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, name);
            v.put(MediaStore.Downloads.MIME_TYPE, "application/json");
            v.put(MediaStore.Downloads.RELATIVE_PATH, FOLDER);
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IllegalStateException("no uri");
            boolean done = false;
            try {
                try (OutputStream out = c.getContentResolver().openOutputStream(uri)) {
                    if (out == null) throw new IllegalStateException("no stream");
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
                ContentValues ready = new ContentValues();
                ready.put(MediaStore.Downloads.IS_PENDING, 0);
                c.getContentResolver().update(uri, ready, null, null);
                done = true;
            } finally {
                if (!done) c.getContentResolver().delete(uri, null, null);
            }
        } catch (Exception unavailable) {
            try {
                File dir = new File(c.getExternalFilesDir(null), "diagnostics");
                dir.mkdirs();
                Files.write(new File(dir, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
    }

    static String stamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(new Date());
    }
}
