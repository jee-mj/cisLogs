// SPDX-License-Identifier: GPL-3.0-only
package local.couriertimes.cislogs;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import android.view.animation.LinearInterpolator;

final class ExportSpinner extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();
    private ValueAnimator spin;
    private float angle;

    ExportSpinner(Context context, int color) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        paint.setColor(color);
        paint.setStrokeWidth(2f);
        arrow.moveTo(20, 4);
        arrow.lineTo(20, 11);
        arrow.lineTo(13, 11);
        arrow.close();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        spin = ValueAnimator.ofFloat(0f, 360f);
        spin.setDuration(1050);
        spin.setInterpolator(new LinearInterpolator());
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.addUpdateListener(current -> {
            angle = (float) current.getAnimatedValue();
            invalidate();
        });
        spin.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (spin != null) {
            spin.cancel();
            spin = null;
        }
        angle = 0f;
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        // Draw at the final device resolution instead of enlarging a bitmap.
        final float unit = Math.min(getWidth(), getHeight()) / 24f;
        canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        canvas.rotate(angle);
        canvas.scale(unit, unit);
        canvas.translate(-12, -12);
        paint.setStyle(Paint.Style.STROKE);
        canvas.drawArc(5, 5, 19, 19, 16, 305, false, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawPath(arrow, paint);
        canvas.restore();
    }
}
