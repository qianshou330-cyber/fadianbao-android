package org.telegram.messenger;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;
import static org.telegram.messenger.AndroidUtilities.lerp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.WebView;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedFloat;
import org.telegram.ui.Components.ButtonBounce;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.Text;
import org.telegram.ui.GradientClip;

public class BotFullscreenButtons extends View {

    private final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dividerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path backgroundPath = new Path();
    private final Paint downloadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path downloadPath = new Path();

    private final RectF insets = new RectF();

    private final RectF leftMenu = new RectF();
    private final ButtonBounce nullBounce = new ButtonBounce(null);
    private final RectF backRect = new RectF();
    private final RectF backClickRect = new RectF();
    private final ButtonBounce backBounce = new ButtonBounce(this);

    private final RectF rightMenu = new RectF();
    private final RectF menuRect = new RectF();
    private final RectF menuClickRect = new RectF();
    private final ButtonBounce menuBounce = new ButtonBounce(this);
    private final RectF collapseRect = new RectF();
    private final RectF collapseClickRect = new RectF();
    private final ButtonBounce collapseBounce = new ButtonBounce(this);
    private final RectF closeRect = new RectF();
    private final RectF closeClickRect = new RectF();
    private final ButtonBounce closeBounce = new ButtonBounce(this);

    private final long start;
    private boolean back;
    private final AnimatedFloat animatedBack = new AnimatedFloat(this, 0, 260, CubicBezierInterpolator.EASE_OUT_QUINT);
    private boolean preview = true;
    private final AnimatedFloat animatedPreview = new AnimatedFloat(this, 0, 420, CubicBezierInterpolator.EASE_OUT_QUINT);
    private boolean downloading = false;
    private final AnimatedFloat animatedDownloading = new AnimatedFloat(this, 0, 420, CubicBezierInterpolator.EASE_OUT_QUINT);

    private final Text backText;
    private Text previewText;
    private Drawable verifiedBackground;
    private Drawable verifiedForeground;

    public BotFullscreenButtons(Context context) {
        super(context);
        this.start = System.currentTimeMillis();
        iconStrokePaint.setStyle(Paint.Style.STROKE);
        iconStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        iconStrokePaint.setStrokeJoin(Paint.Join.ROUND);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, dpf2(0.75f)));
        borderPaint.setColor(0x3DFFFFFF);

        dividerPaint.setStyle(Paint.Style.STROKE);
        dividerPaint.setStrokeWidth(Math.max(1f, dpf2(0.8f)));
        dividerPaint.setStrokeCap(Paint.Cap.ROUND);
        dividerPaint.setColor(0x47FFFFFF);

        backText = new Text(LocaleController.getString(R.string.BotFullscreenBack), 13, AndroidUtilities.bold());

        downloadPaint.setPathEffect(new CornerPathEffect(dp(1)));
        downloadPath.rewind();
        downloadPath.moveTo(-dpf2(1.33f), dpf2(0.16f));
        downloadPath.lineTo(-dpf2(1.33f), -dpf2(3.5f));
        downloadPath.lineTo(dpf2(1.33f), -dpf2(3.5f));
        downloadPath.lineTo(dpf2(1.33f), dpf2(0.16f));
        downloadPath.lineTo(dpf2(3.5f), dpf2(0.16f));
        downloadPath.lineTo(0, dpf2(3.5f));
        downloadPath.lineTo(-dpf2(3.5f), dpf2(0.16f));
        downloadPath.close();
    }

    public void setInsets(RectF rect) {
        insets.set(rect);
    }

    public void setInsets(Rect rect) {
        insets.set(rect);
    }

    private RenderNode blurNode;

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);

        iconPaint.setColor(0xFFFFFFFF);
        iconStrokePaint.setColor(0xFFFFFFFF);
        iconStrokePaint.setStrokeWidth(dp(1.9f));

        final float capsuleHeight = dp(32);
        final float capsuleRadius = capsuleHeight / 2f;
        final float capsuleWidth = dp(108);
        final float segWidth = capsuleWidth / 3f;
        final float top = insets.top + dp(8);

        // WeChat / Douyin top-right translucent capsule: [ ··· More | — Minimize | × Close ]
        rightMenu.set(getWidth() - insets.right - dp(10) - capsuleWidth, top, getWidth() - insets.right - dp(10), top + capsuleHeight);

        menuRect.set(rightMenu.left, rightMenu.top, rightMenu.left + segWidth, rightMenu.bottom);
        menuClickRect.set(menuRect.left - dp(6), menuRect.top - dp(8), menuRect.right, menuRect.bottom + dp(8));

        collapseRect.set(rightMenu.left + segWidth, rightMenu.top, rightMenu.left + segWidth * 2f, rightMenu.bottom);
        collapseClickRect.set(collapseRect.left, collapseRect.top - dp(8), collapseRect.right, collapseRect.bottom + dp(8));

        closeRect.set(rightMenu.left + segWidth * 2f, rightMenu.top, rightMenu.right, rightMenu.bottom);
        closeClickRect.set(closeRect.left, closeRect.top - dp(8), closeRect.right + dp(6), closeRect.bottom + dp(8));

        backgroundPath.rewind();
        backgroundPath.addRoundRect(rightMenu, capsuleRadius, capsuleRadius, Path.Direction.CW);

        // Top-left pill is hidden unless back navigation is active
        final float backAlpha = this.animatedBack.set(this.back);
        if (backAlpha > 0.01f) {
            final float leftPillWidth = dp(30) + backText.getCurrentWidth() + dp(12);
            leftMenu.set(insets.left + dp(10), top, insets.left + dp(10) + leftPillWidth, top + capsuleHeight);
            backRect.set(leftMenu.left, leftMenu.top, leftMenu.left + dp(30), leftMenu.bottom);
            backClickRect.set(leftMenu);
            backClickRect.inset(-dp(8), -dp(8));
            if (backAlpha >= 0.99f) {
                backgroundPath.addRoundRect(leftMenu, capsuleRadius, capsuleRadius, Path.Direction.CW);
            }
        } else {
            leftMenu.setEmpty();
            backRect.setEmpty();
            backClickRect.setEmpty();
        }

        // Draw blurred glass or translucent dark capsule background
        if (parentRenderNode != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && canvas.isHardwareAccelerated() && (webView == null || webView.getLayerType() == LAYER_TYPE_HARDWARE)) {
            if (blurNode == null) {
                blurNode = new RenderNode("bot_fullscreen_blur");
                blurNode.setRenderEffect(RenderEffect.createBlurEffect(dp(18), dp(18), Shader.TileMode.CLAMP));
            }
            RenderNode parentNode = (RenderNode) parentRenderNode;
            final int w = Math.max(1, parentNode.getWidth() - dp(16));
            final int h = Math.max(1, (int) Math.min(insets.top + dp(8 + 8 + 34), parentNode.getHeight()));

            blurNode.setPosition(0, 0, w, h);
            final Canvas blurCanvas = blurNode.beginRecording();
            blurCanvas.translate(-dp(8), 0);
            blurCanvas.drawRenderNode(parentNode);
            blurNode.endRecording();
            canvas.save();
            canvas.clipPath(backgroundPath);
            canvas.save();
            canvas.translate(dp(8), 0);
            canvas.drawRenderNode(blurNode);
            canvas.restore();
            backgroundPaint.setColor(Theme.multAlpha(0xFF000000, .34f));
            canvas.drawPaint(backgroundPaint);
            canvas.restore();
        } else {
            backgroundPaint.setColor(Theme.multAlpha(0xFF000000, .42f));
            canvas.drawPath(backgroundPath, backgroundPaint);
        }

        // Crisp translucent capsule rim & internal vertical dividers
        borderPaint.setColor(0x3DFFFFFF);
        canvas.drawRoundRect(rightMenu, capsuleRadius, capsuleRadius, borderPaint);

        final float divTop = rightMenu.top + dp(8);
        final float divBottom = rightMenu.bottom - dp(8);
        canvas.drawLine(rightMenu.left + segWidth, divTop, rightMenu.left + segWidth, divBottom, dividerPaint);
        canvas.drawLine(rightMenu.left + segWidth * 2f, divTop, rightMenu.left + segWidth * 2f, divBottom, dividerPaint);

        // Conditional top-left Back pill (only when back navigation is active)
        if (backAlpha > 0.01f && !leftMenu.isEmpty()) {
            if (backAlpha < 0.99f) {
                backgroundPaint.setColor(Theme.multAlpha(0xFF000000, .42f * backAlpha));
                canvas.drawRoundRect(leftMenu, capsuleRadius, capsuleRadius, backgroundPaint);
            }
            borderPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 0.24f * backAlpha));
            canvas.drawRoundRect(leftMenu, capsuleRadius, capsuleRadius, borderPaint);

            iconStrokePaint.setAlpha((int) (255 * backAlpha));
            canvas.save();
            float s = backBounce.getScale(0.1f);
            canvas.scale(s, s, leftMenu.centerX(), leftMenu.centerY());
            canvas.save();
            canvas.translate(backRect.centerX() - dp(3f), backRect.centerY());
            final float arrowR = dp(4.8f);
            canvas.drawLine(0, 0, arrowR, -arrowR, iconStrokePaint);
            canvas.drawLine(0, 0, arrowR, arrowR, iconStrokePaint);
            canvas.drawLine(0, 0, dp(10.5f), 0, iconStrokePaint);
            canvas.restore();
            backText.draw(canvas, leftMenu.left + dp(29), leftMenu.centerY(), 0xFFFFFFFF, backAlpha);
            canvas.restore();
            iconStrokePaint.setAlpha(255);
        }

        // Segment 1 (Left of right capsule): ··· More
        canvas.save();
        canvas.translate(menuRect.centerX() + dp(1), menuRect.centerY());
        float s = menuBounce.getScale(0.12f);
        canvas.scale(s, s);
        canvas.drawCircle(-dp(5.5f), 0, dp(1.55f), iconPaint);
        canvas.drawCircle(0, 0, dp(2.05f), iconPaint);
        canvas.drawCircle(+dp(5.5f), 0, dp(1.55f), iconPaint);
        final float downloadAlpha = this.animatedDownloading.set(downloading);
        if (downloadAlpha > 0) {
            canvas.translate(0, dpf2(7.5f));
            s = .5f + .5f * downloadAlpha;
            canvas.scale(s, s);
            downloadPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 0.4f));
            canvas.drawPath(downloadPath, downloadPaint);
            final float t = ((System.currentTimeMillis() - start) % 450 / 450.0f);
            float from = t, to = .5f + t;

            canvas.save();
            canvas.clipRect(-dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), from), dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), to));
            downloadPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 1.0f));
            canvas.drawPath(downloadPath, downloadPaint);
            canvas.restore();

            if (to > 1) {
                from = 0;
                to = to - 1;
                canvas.save();
                canvas.clipRect(-dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), from), dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), to));
                downloadPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 1.0f));
                canvas.drawPath(downloadPath, downloadPaint);
                canvas.restore();
            }
            invalidate();
        }
        canvas.restore();

        // Segment 2 (Center of right capsule): — Minimize to Floating Bubble
        canvas.save();
        canvas.translate(collapseRect.centerX(), collapseRect.centerY());
        s = collapseBounce.getScale(0.12f);
        canvas.scale(s, s);
        final float dashHalf = dp(5.5f);
        canvas.drawLine(-dashHalf, 0, dashHalf, 0, iconStrokePaint);
        canvas.restore();

        // Segment 3 (Right of right capsule): × Close
        canvas.save();
        canvas.translate(closeRect.centerX() - dp(1), closeRect.centerY());
        s = closeBounce.getScale(0.12f);
        canvas.scale(s, s);
        final float crossR = dp(4.6f);
        canvas.drawLine(-crossR, -crossR, crossR, crossR, iconStrokePaint);
        canvas.drawLine(-crossR, crossR, crossR, -crossR, iconStrokePaint);
        canvas.restore();
    }

    public void setDownloading(boolean downloading) {
        if (this.downloading == downloading) return;
        this.downloading = downloading;
        invalidate();
    }

    public void setName(String name, boolean verified) {
        previewText = new Text(name, 13, AndroidUtilities.bold());
        if (!verified) {
            verifiedBackground = null;
            verifiedForeground = null;
        } else {
            verifiedBackground = getContext().getResources().getDrawable(R.drawable.verified_area).mutate();
            verifiedForeground = getContext().getResources().getDrawable(R.drawable.verified_check).mutate();
        }
    }

    private final Runnable hidePreview = () -> setPreview(false, true);

    public void setPreview(boolean preview, boolean animated) {
        AndroidUtilities.cancelRunOnUIThread(hidePreview);
        this.preview = preview;
        if (!animated) {
            this.animatedPreview.set(preview, true);
        }
        invalidate();
        if (preview) {
            AndroidUtilities.runOnUIThread(hidePreview, 2500);
        }
    }

    public Runnable onBackClickListener;
    public Runnable onCloseClickListener;
    public Runnable onCollapseClickListener;
    public Runnable onMenuClickListener;
    public Object parentRenderNode;
    public WebView webView;

    public void setOnBackClickListener(Runnable listener) {
        onBackClickListener = listener;
    }
    public void setOnCloseClickListener(Runnable listener) {
        onCloseClickListener = listener;
    }
    public void setOnCollapseClickListener(Runnable listener) {
        onCollapseClickListener = listener;
    }
    public void setOnMenuClickListener(Runnable listener) {
        onMenuClickListener = listener;
    }

    public void setParentRenderNode(Object renderNode) {
        parentRenderNode = renderNode;
    }
    public void setWebView(WebView webView) {
        this.webView = webView;
    }

    int pressed;
    private int getButton(MotionEvent e) {
        if (back && !backClickRect.isEmpty() && backClickRect.contains(e.getX(), e.getY())) {
            return 1;
        } else if (collapseClickRect.contains(e.getX(), e.getY())) {
            return 2;
        } else if (menuClickRect.contains(e.getX(), e.getY())) {
            return 3;
        } else if (closeClickRect.contains(e.getX(), e.getY())) {
            return 4;
        } else {
            return 0;
        }
    }

    private ButtonBounce getBounce(int button) {
        switch (button) {
            case 1: return backBounce;
            case 2: return collapseBounce;
            case 3: return menuBounce;
            case 4: return closeBounce;
            default: return nullBounce;
        }
    }

    public void setBack(boolean enable) {
        setBack(enable, true);
    }
    public void setBack(boolean enable, boolean animated) {
        this.back = enable;
        if (!animated) {
            this.animatedBack.set(enable, true);
        }
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            getBounce(pressed).setPressed(false);
            pressed = getButton(event);
            getBounce(pressed).setPressed(true);
        } else if (event.getAction() == MotionEvent.ACTION_MOVE) {
            if (getButton(event) != pressed) {
                getBounce(pressed).setPressed(false);
                pressed = 0;
            }
        } else if (event.getAction() == MotionEvent.ACTION_UP) {
            if (pressed == 1) {
                if (onBackClickListener != null) {
                    onBackClickListener.run();
                } else if (onCloseClickListener != null) {
                    onCloseClickListener.run();
                }
            } else if (pressed == 2 && onCollapseClickListener != null) {
                onCollapseClickListener.run();
            } else if (pressed == 3 && onMenuClickListener != null) {
                onMenuClickListener.run();
            } else if (pressed == 4 && onCloseClickListener != null) {
                onCloseClickListener.run();
            }
            getBounce(pressed).setPressed(false);
            pressed = 0;
        } else if (event.getAction() == MotionEvent.ACTION_CANCEL) {
            getBounce(pressed).setPressed(false);
            pressed = 0;
        }
        return pressed != 0;
    }

    public static class OptionsIcon extends Drawable {

        private final long start;
        private final Drawable drawable;
        private final Paint downloadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path downloadPath = new Path();

        private boolean downloading = false;
        private final AnimatedFloat animatedDownloading = new AnimatedFloat(this::invalidateSelf, 0, 420, CubicBezierInterpolator.EASE_OUT_QUINT);

        public OptionsIcon(Context context) {
            start = System.currentTimeMillis();
            drawable = context.getResources().getDrawable(R.drawable.ic_ab_other).mutate();

            downloadPaint.setPathEffect(new CornerPathEffect(dp(1)));
            downloadPath.rewind();
            downloadPath.moveTo(-dpf2(1.33f), dpf2(0.16f));
            downloadPath.lineTo(-dpf2(1.33f), -dpf2(3.5f));
            downloadPath.lineTo(dpf2(1.33f), -dpf2(3.5f));
            downloadPath.lineTo(dpf2(1.33f), dpf2(0.16f));
            downloadPath.lineTo(dpf2(3.5f), dpf2(0.16f));
            downloadPath.lineTo(0, dpf2(3.5f));
            downloadPath.lineTo(-dpf2(3.5f), dpf2(0.16f));
            downloadPath.close();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            drawable.setBounds(getBounds());
            drawable.draw(canvas);

            final float downloadAlpha = this.animatedDownloading.set(downloading);
            if (downloadAlpha > 0) {
                canvas.save();
                canvas.translate(getBounds().centerX(), getBounds().centerY());

                canvas.translate(-dpf2(8.166f), dpf2(5f));
                float s = .5f + .5f * downloadAlpha;
                canvas.scale(s, s);
                downloadPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 0.4f));
                canvas.drawPath(downloadPath, downloadPaint);
                final float t = ((System.currentTimeMillis() - start) % 450 / 450.0f);

                float from = t, to = .5f + t;

                canvas.save();
                canvas.clipRect(-dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), from), dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), to));
                downloadPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 1.0f));
                canvas.drawPath(downloadPath, downloadPaint);
                canvas.restore();

                if (to > 1) {
                    from = 0;
                    to = to - 1;

                    canvas.save();
                    canvas.clipRect(-dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), from), dp(5), lerp(-dpf2(3.5f), dpf2(3.5f), to));
                    downloadPaint.setColor(Theme.multAlpha(0xFFFFFFFF, 1.0f));
                    canvas.drawPath(downloadPath, downloadPaint);
                    canvas.restore();
                }
                canvas.restore();

                invalidateSelf();
            }
        }

        public void setDownloading(boolean downloading) {
            if (this.downloading == downloading) return;
            this.downloading = downloading;
            invalidateSelf();
        }

        @Override
        public void setAlpha(int alpha) {
            drawable.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            downloadPaint.setColorFilter(colorFilter);
            drawable.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSPARENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return drawable.getIntrinsicWidth();
        }

        @Override
        public int getIntrinsicHeight() {
            return drawable.getIntrinsicHeight();
        }
    }
}
