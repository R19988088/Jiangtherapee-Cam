package com.prismraw.camera;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ConfigurationInfo;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Collects device capabilities using the same app permissions as reconstruction. */
final class N7Diagnostics {
    private N7Diagnostics() {}

    static void collect(Context context, Consumer<String> update) {
        String configuration = configuration(context);
        String pending = "探测中…";
        update.accept(format(configuration, pending, pending, pending));

        try {
            System.loadLibrary("JCamN7Diagnostics");
        } catch (RuntimeException | LinkageError error) {
            Log.w("JCamN7", "Device diagnostics failed", error);
            String unavailable = "探测失败（" + error.getClass().getSimpleName() + "）";
            update.accept(format(configuration, unavailable, unavailable, unavailable));
            return;
        }

        String[] results = {pending, pending, pending};
        java.util.function.BiConsumer<Integer, String> publish = (index, result) -> {
            synchronized (results) {
                results[index] = result;
                String report = format(configuration, results[0], results[1], results[2]);
                if (!Arrays.asList(results).contains(pending)) Log.i("JCamN7", report);
                update.accept(report);
            }
        };
        new Thread(() -> publish.accept(0, probe(N7Diagnostics::openClDevices)), "n7-probe-opencl").start();
        new Thread(() -> publish.accept(1, probe(N7Diagnostics::neuralDevices)), "n7-probe-nnapi").start();
        publish.accept(2, probe(N7Diagnostics::fastRpc));
    }

    private static String probe(Supplier<String> read) {
        try {
            return read.get();
        } catch (RuntimeException | LinkageError error) {
            Log.w("JCamN7", "Acceleration interface query failed", error);
            return "探测失败（" + error.getClass().getSimpleName() + "）";
        }
    }

    private static String format(String configuration, String openCl, String nnapi, String fastRpc) {
        return configuration + "\n\nOpenCL GPU\n" + openCl
                + "\n\nAndroid NNAPI\n" + nnapi + "\n\n高通 FastRPC\n" + fastRpc;
    }

    private static String configuration(Context context) {
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        StringBuilder info = new StringBuilder();
        info.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("\nAndroid ").append(Build.VERSION.RELEASE).append(" · API ").append(Build.VERSION.SDK_INT)
                .append("\n芯片 ");
        if (Build.VERSION.SDK_INT >= 31 && !Build.UNKNOWN.equals(Build.SOC_MODEL)) {
            info.append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL);
        } else {
            info.append(Build.HARDWARE);
        }
        info.append("\nCPU ").append(Runtime.getRuntime().availableProcessors()).append(" 核可用 · ")
                .append(String.join(", ", Build.SUPPORTED_ABIS));
        if (manager != null) {
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(memory);
            info.append(String.format(Locale.US, "\n内存 %.1f GiB 可用 / %.1f GiB 总计",
                    memory.availMem / (double)(1L << 30), memory.totalMem / (double)(1L << 30)));
        }
        File libraries = new File(context.getApplicationInfo().nativeLibraryDir);
        String[] htp = libraries.list((dir, name) -> name.matches("libQnnHtpV[0-9]+Skel\\.so"));
        info.append("\n包内 HTP 运行库 ");
        if (htp == null || htp.length == 0) {
            info.append("未查到");
        } else {
            Arrays.sort(htp);
            for (String name : htp) info.append(name.substring(9, name.length() - 7)).append(' ');
        }
        info.append("\nVulkan（系统声明） ").append(vulkanVersion(context.getPackageManager()));
        ConfigurationInfo graphics = manager == null ? null : manager.getDeviceConfigurationInfo();
        if (graphics != null) info.append("\nOpenGL ES（系统声明） ").append(graphics.getGlEsVersion());
        return info.toString();
    }

    private static String vulkanVersion(PackageManager packages) {
        for (FeatureInfo feature : packages.getSystemAvailableFeatures()) {
            if (PackageManager.FEATURE_VULKAN_HARDWARE_VERSION.equals(feature.name)) {
                int v = feature.version;
                return (v >>> 22 & 127) + "." + (v >>> 12 & 1023) + "." + (v & 4095);
            }
        }
        return "无";
    }

    private static native String openClDevices();
    private static native String neuralDevices();
    private static native String fastRpc();
}
