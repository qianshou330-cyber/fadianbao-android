package org.telegram.ui.Components.Paint;

import android.graphics.Bitmap;
import android.graphics.PointF;

import org.telegram.ui.Components.Size;

/**
 * FaDianBao: Google Vision FaceDetector purged; pure-Java stub preserves Paint API compatibility.
 */
public class PhotoFace {

    private float width;
    private float angle;

    private PointF foreheadPoint;
    private PointF eyesCenterPoint;
    private float eyesDistance;
    private PointF mouthPoint;
    private PointF chinPoint;

    public PhotoFace() {
    }

    public boolean isSufficient() {
        return eyesCenterPoint != null;
    }

    private PointF transposePoint(PointF point, Bitmap sourceBitmap, Size targetSize, boolean sideward) {
        float bitmapW = sideward ? sourceBitmap.getHeight() : sourceBitmap.getWidth();
        float bitmapH = sideward ? sourceBitmap.getWidth() : sourceBitmap.getHeight();
        float x = targetSize.width * point.x / bitmapW;
        float y = targetSize.height * point.y / bitmapH;
        return new PointF(x, y);
    }

    public PointF getPointForAnchor(int anchor) {
        switch (anchor) {
            case 0:
                return foreheadPoint;
            case 1:
                return eyesCenterPoint;
            case 2:
                return mouthPoint;
            case 3:
                return chinPoint;
            default:
                return null;
        }
    }

    public float getWidthForAnchor(int anchor) {
        if (anchor == 1) {
            return eyesDistance;
        }
        return width;
    }

    public float getAngle() {
        return angle;
    }
}
