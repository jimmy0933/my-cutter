package com.jimmy.cutter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 自製時間軸：顯示關鍵幀刻度、已保留片段、目前選取範圍與播放位置，可點擊/拖曳跳轉，雙指縮放與平移。 */
public class TimelineView extends View {
    public interface OnSeek { void onSeek(int ms, boolean finished); }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final TimeWindow win = new TimeWindow();
    private final ScaleGestureDetector scaler;
    /** 這次觸控已變成雙指操作，手指全部離開前不再跳轉。 */
    private boolean pinching;
    private boolean dragging;
    /** 播放頭離開畫面時是否自動跟上；使用者把它移出畫面後暫停跟隨，直到播放頭再次出現或跳轉。 */
    private boolean follow = true;
    private float lastFocusX, touchX;
    private long positionUs;
    private long selStart, selEnd;
    private long[] keyframes = new long[0];
    private final List<long[]> segments = new ArrayList<>();
    private OnSeek listener;
    private boolean compact;

    private int colTrack = 0xFF2A2E36, colKey = 0xFF5F6673, colSeg = 0x6642D392,
            colSel = 0x55FF7043, colSelEdge = 0xFFFF7043, colHead = 0xFFFFFFFF;

    /** 放大後拖到邊緣時，自動往該方向捲動。 */
    private final Runnable edgeScroll = new Runnable() {
        @Override public void run() {
            if (!dragging) return;
            float f = rawFraction(touchX);
            double step = f < 0.04f ? -0.015 : f > 0.96f ? 0.015 : 0;
            if (step != 0 && win.pan(step)) seekToTouch(false);
            postDelayed(this, 30);
        }
    };

    public TimelineView(Context c) {
        super(c);
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector g) {
                win.zoom(g.getScaleFactor(), fraction(g.getFocusX()));
                invalidate();
                return true;
            }
        });
        scaler.setQuickScaleEnabled(false);
    }

    public void setOnSeek(OnSeek l) { listener = l; }

    public void setCompact(boolean c) { if (compact != c) { compact = c; requestLayout(); } }

    public void setData(long durationUs, long[] keyframes) {
        win.reset(durationUs);
        this.keyframes = keyframes == null ? new long[0] : keyframes;
        invalidate();
    }

    public void setPositionMs(int ms) {
        long us = ms * 1000L;
        if (us == positionUs) return; // 位置沒變就不捲動，才不會打斷使用者平移
        positionUs = us;
        if (visible(us)) {
            if (!pinching) follow = true;
        } else if (follow && !dragging && !pinching) {
            win.reveal(us);
        }
        invalidate();
    }

    /** 使用者主動跳轉：一定要讓播放頭出現在畫面內。 */
    public void jumpToMs(int ms) {
        positionUs = ms * 1000L;
        follow = true;
        if (!dragging && !pinching) win.reveal(positionUs);
        invalidate();
    }

    public void setSelection(long startUs, long endUs) { selStart = startUs; selEnd = endUs; invalidate(); }

    public void setSegments(List<long[]> segs) { segments.clear(); segments.addAll(segs); invalidate(); }

    private float x(long us, float left, float w) { return left + w * (float) Math.min(1, Math.max(0, win.fraction(us))); }

    private boolean visible(long us) { return us >= win.start && us <= win.start + win.len; }

    @Override protected void onMeasure(int w, int h) {
        float d = getResources().getDisplayMetrics().density;
        setMeasuredDimension(resolveSize(0, w), (int) ((compact ? 44 : 64) * d));
    }

    @Override protected void onDraw(Canvas c) {
        float d = getResources().getDisplayMetrics().density;
        float pad = 8 * d, left = pad, w = getWidth() - 2 * pad;
        float m = (compact ? 10 : 14) * d;
        float top = m, bottom = getHeight() - m;

        p.setStyle(Paint.Style.FILL);
        p.setColor(colTrack);
        r.set(left, top, left + w, bottom);
        c.drawRoundRect(r, 8 * d, 8 * d, p);

        p.setColor(colSeg);
        for (long[] s : segments) {
            r.set(x(s[0], left, w), top, x(s[1], left, w), bottom);
            c.drawRect(r, p);
        }
        if (selEnd > selStart) {
            p.setColor(colSel);
            r.set(x(selStart, left, w), top, x(selEnd, left, w), bottom);
            c.drawRect(r, p);
            p.setColor(colSelEdge);
            if (visible(selStart)) c.drawRect(r.left - 1.5f * d, top - 4 * d, r.left + 1.5f * d, bottom + 4 * d, p);
            if (visible(selEnd)) c.drawRect(r.right - 1.5f * d, top - 4 * d, r.right + 1.5f * d, bottom + 4 * d, p);
        }

        // 關鍵幀刻度（太密時抽樣，避免糊成一片）
        p.setColor(colKey);
        p.setStrokeWidth(Math.max(1f, d * 0.8f));
        float lastX = -100;
        int first = Arrays.binarySearch(keyframes, win.start);
        for (int i = first < 0 ? -first - 1 : first; i < keyframes.length; i++) {
            long k = keyframes[i];
            if (!visible(k)) break;
            float kx = x(k, left, w);
            if (kx - lastX < 3 * d) continue;
            lastX = kx;
            c.drawLine(kx, bottom - 12 * d, kx, bottom - 2 * d, p);
        }

        // 放大時，底部細線標出目前看的是整支影片的哪一段
        if (win.zoomed()) {
            float y = getHeight() - 2 * d;
            p.setColor(colTrack);
            c.drawRect(left, y - d, left + w, y + d, p);
            p.setColor(colSelEdge);
            float a = left + (float) (w * win.startRatio());
            c.drawRect(a, y - d, Math.max(a + 4 * d, a + (float) (w * win.lenRatio())), y + d, p);
        }

        // 播放頭
        if (!visible(positionUs)) return;
        float hx = x(positionUs, left, w);
        p.setColor(colHead);
        c.drawRect(hx - 1.5f * d, top - 8 * d, hx + 1.5f * d, bottom + 8 * d, p);
        c.drawCircle(hx, top - 8 * d, 5 * d, p);
    }

    /** 觸控點在時間軸上的比例，未限制範圍。 */
    private float rawFraction(float px) {
        float pad = 8 * getResources().getDisplayMetrics().density;
        return (px - pad) / Math.max(1f, getWidth() - 2 * pad);
    }

    private float fraction(float px) { return Math.min(1f, Math.max(0f, rawFraction(px))); }

    private void seekToTouch(boolean finished) {
        positionUs = win.timeAt(fraction(touchX));
        invalidate();
        if (listener != null) listener.onSeek((int) (positionUs / 1000), finished);
    }

    private void endDrag() {
        if (!dragging) return;
        dragging = false;
        removeCallbacks(edgeScroll);
        if (listener != null) listener.onSeek((int) (positionUs / 1000), true);
    }

    @Override protected void onDetachedFromWindow() {
        endDrag();
        pinching = false;
        super.onDetachedFromWindow();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        scaler.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                pinching = false;
                dragging = true;
                touchX = e.getX();
                seekToTouch(false);
                if (win.zoomed()) postDelayed(edgeScroll, 300);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                endDrag();
                pinching = true;
                lastFocusX = focusX(e, -1);
                break;
            case MotionEvent.ACTION_POINTER_UP: // 少一根手指，中心會跳動，重新起算
                lastFocusX = focusX(e, e.getActionIndex());
                break;
            case MotionEvent.ACTION_MOVE:
                if (pinching) {
                    if (e.getPointerCount() < 2) break;
                    float fx = focusX(e, -1);
                    win.pan(rawFraction(lastFocusX) - rawFraction(fx));
                    lastFocusX = fx;
                    invalidate();
                } else if (dragging) {
                    touchX = e.getX();
                    seekToTouch(false);
                }
                break;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    touchX = e.getX();
                    positionUs = win.timeAt(fraction(touchX));
                }
                // fall through
            case MotionEvent.ACTION_CANCEL: // 被系統手勢打斷：停在最後位置並結束拖曳
                endDrag();
                if (pinching) follow = visible(positionUs);
                pinching = false;
                invalidate();
                break;
            default: break;
        }
        return true;
    }

    private static float focusX(MotionEvent e, int skip) {
        float sum = 0;
        int n = 0;
        for (int i = 0; i < e.getPointerCount(); i++) {
            if (i == skip) continue;
            sum += e.getX(i);
            n++;
        }
        return n == 0 ? 0 : sum / n;
    }
}
