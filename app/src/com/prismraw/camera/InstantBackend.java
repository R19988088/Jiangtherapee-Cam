package com.prismraw.camera;
import android.content.Context;
import android.os.Build;
import java.util.Locale;

final class InstantBackend {
    static String requested(Context c){String value=InstantService.prefs(c).getString("backendChoice","auto");return "cpu".equals(value)?"cpu":"gpu";}
    private static String platform() {
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL : "";
        return (Build.HARDWARE + " " + Build.BOARD + " " + soc).toLowerCase(Locale.ROOT);
    }
    static boolean qualcomm() {
        String platform = platform();
        return platform.contains("qcom") || platform.contains("qualcomm") || platform.contains("qti");
    }
    static boolean mediaTek() {
        String platform = platform();
        return platform.contains("mediatek") || platform.matches(".*\\bmt[0-9].*");
    }
}
