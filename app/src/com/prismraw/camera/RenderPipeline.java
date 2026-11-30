package com.prismraw.camera;

import android.net.Uri;

/** Stable integration boundary. No decoder or substitute color effect is included.
 * Implementations must preserve the DNG, use a declared decoder/profile version,
 * process in signed float linear ProPhoto and embed an sRGB ICC in JPEG output.
 * Preview and export must share the same graph and recipe. */
interface RenderPipeline {
    interface PreviewCallback {void complete(android.graphics.Bitmap bitmap,String detail);void unavailable(String reason);}
    default void preview(Uri immutableDng,EditRecipe recipe,PreviewCallback callback){callback.unavailable("显影引擎尚未接入");}
    default void close(){}
    boolean isAvailable();
    void renderPreview(Uri immutableDng,EditRecipe recipe,Callback callback);
    void exportJpeg(Uri immutableDng,EditRecipe recipe,Callback callback);
    interface Callback {void complete(Uri result);void unavailable(String reason);}
    final class Unavailable implements RenderPipeline {
        public boolean isAvailable(){return false;}
        public void renderPreview(Uri source,EditRecipe recipe,Callback callback){callback.unavailable("显影引擎尚未接入");}
        public void exportJpeg(Uri source,EditRecipe recipe,Callback callback){callback.unavailable("显影引擎尚未接入，未生成 JPEG");}
    }
}
