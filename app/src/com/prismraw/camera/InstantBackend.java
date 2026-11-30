package com.prismraw.camera;
import android.content.Context;
import android.os.Build;

final class InstantBackend {
    static String requested(Context c){String value=InstantService.prefs(c).getString("backendChoice","auto");return "cpu".equals(value)?"cpu":"gpu";}
    static boolean knownFast(){return Build.VERSION.SDK_INT>=31&&"SM8850".equals(Build.SOC_MODEL);}
    static boolean cpu(String requested){return "cpu".equals(requested)||!knownFast();}
}
