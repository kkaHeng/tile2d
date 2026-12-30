/*
 * Copyright (c) 2026 阿恒
 *
 * SPDX-License-Identifier: LicenseRef-MITNC-1.0
 */

package com.ahheng.tile2d.widget.debug;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Debug;
import android.view.Choreographer;

import com.ahheng.tile2d.LayoutModel;

import java.util.Locale;
import java.util.Objects;

// 调试叠层
// 帧驱动采集性能与瓦片统计,以文本面板形式叠加绘制在视窗上
public class DebugLayer {

    private final Callback callback;
    private final Paint infoPaint;
    private final Paint boundPaint;
    private final float infoMargin;
    private final Choreographer choreographer;

    // 帧回调:每帧采集统计,每秒结算一次平均值并请求重绘
    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            frameCount++;
            long now = System.nanoTime();
            collectStats();
            if (now - lastFpsUpdateTime >= 1_000_000_000L) {
                actualFps = (int) frameCount;
                frameCount = 0;
                lastFpsUpdateTime = now;
                settleAverages();
                callback.postInvalidateOnAnimation();
            }
            choreographer.postFrameCallback(this);
        }
    };

    private long frameCount; // 帧计数(用于每秒帧率)
    private long lastFpsUpdateTime; // 上次帧率结算时间
    private int actualFps; // 实测帧率

    // 绘制耗时采样：startDraw 标记一帧绘制的开始，drawEnd 标记结束
    // 使用 drawSamplePending 防止同一帧的耗时被重复统计
    private long drawStart = -1;
    private long drawEnd = -1;
    private boolean drawSamplePending;

    // 累计采样值（每秒结算一次）
    private long sumDrawTime = 0;
    private long sumSyncTime = 0;
    private long sumBindTime = 0;
    private long sumLayoutTime = 0;
    private long drawSampleCount = 0;
    private long syncSampleCount = 0;
    private long bindSampleCount = 0;
    private long layoutSampleCount = 0;

    // 极值跟踪：结算时剔除，使平均更接近实际情况
    private long minDrawTime = Long.MAX_VALUE;
    private long maxDrawTime = Long.MIN_VALUE;
    private long minSyncTime = Long.MAX_VALUE;
    private long maxSyncTime = Long.MIN_VALUE;
    private long minBindTime = Long.MAX_VALUE;
    private long maxBindTime = Long.MIN_VALUE;
    private long minLayoutTime = Long.MAX_VALUE;
    private long maxLayoutTime = Long.MIN_VALUE;

    // 上次采样值，用于检测变化（避免重复累加同一帧的值）
    private long lastSyncTime = -1;
    private long lastBindTime = -1;
    private long lastLayoutTime = -1;

    // 面板文本(值变化时才重建,避免每帧字符串分配)
    private String fpsText = "实际帧率：0Hz";
    private String theoreticalFpsText = "理论帧率：0Hz";
    private String syncTimeText = "同步耗时：0ns";
    private String bindTimeText = "业务耗时：0ns";
    private String layoutTimeText = "布局耗时：0ns";
    private String activeTileText = "活跃瓦片：0";
    private String recycledTileText = "回收瓦片：0";
    private String dyingTileText = "濒死瓦片：0";
    private String prefetchTileText = "预取瓦片：0";
    private String prefetchPeakText = "预取峰值：0";
    private String layoutRangeText = "布局范围：0,0 0,0";
    private String offsetText = "当前位置：0,0";
    private String dimensionText = "内容尺寸：0/0";

    // 上次显示值缓存(变化检测)
    private int cachedActiveTileCount = -1;
    private int cachedRecycledTileCount = -1;
    private int cachedDyingTileCount = -1;
    private int cachedPrefetchTileCount = -1;
    private int cachedPrefetchQueuePeak = -1;
    private int cachedColStart;
    private int cachedRowStart;
    private int cachedColEnd;
    private int cachedRowEnd;
    private float cachedOffsetX;
    private float cachedOffsetY;
    private int cachedContentWidth;
    private int cachedContentHeight;

    // 便捷构造:使用默认画笔样式
    public DebugLayer(Context context, Callback callback) {
        this(new Paint(Paint.ANTI_ALIAS_FLAG) {
            {
                Resources r = context.getResources();
                setColor(0xff333333);
                setStyle(Style.STROKE);
                setStrokeWidth(dpToPx(r, 1));
                setShadowLayer(dpToPx(r, 2), 0, 0, 0xffefefef);
            }
        },
        new Paint(Paint.ANTI_ALIAS_FLAG) {
            {
                Resources r = context.getResources();
                setColor(0xffefefef);
                setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
                setTextSize(dpToPx(r, 12));
                setShadowLayer(dpToPx(r, 3), 0, 0, 0xff333333);
            }
        }, dpToPx(context.getResources(), 4), callback);
    }

    // 完整构造:自定义画笔与边距
    public DebugLayer(Paint boundPaint, Paint infoPaint, float infoMargin, Callback callback) {
        this.boundPaint = Objects.requireNonNull(boundPaint);
        this.infoPaint = Objects.requireNonNull(infoPaint);
        this.callback = Objects.requireNonNull(callback);
        this.infoMargin = infoMargin;
        this.choreographer = Choreographer.getInstance();
    }

    // 启动帧驱动采集
    public void start() {
        lastFpsUpdateTime = System.nanoTime();
        lastSyncTime = -1;
        lastBindTime = -1;
        lastLayoutTime = -1;
        drawStart = -1;
        drawEnd = -1;
        drawSamplePending = false;
        resetAccumulators();
        choreographer.postFrameCallback(frameCallback);
    }

    // 停止帧驱动采集
    public void end() {
        choreographer.removeFrameCallback(frameCallback);
    }

    // 标记一帧绘制的开始(由宿主在绘制前调用)
    public void startDraw() {
        drawStart = Debug.threadCpuTimeNanos();
        drawSamplePending = true;
    }

    // 采集一帧的统计数据:耗时采样与瓦片计数
    private void collectStats() {
        // 结算上一帧的绘制耗时（仅一次）
        if (drawSamplePending && drawEnd > drawStart) {
            long drawCost = drawEnd - drawStart;
            sumDrawTime += drawCost;
            drawSampleCount++;
            if (drawCost < minDrawTime) minDrawTime = drawCost;
            if (drawCost > maxDrawTime) maxDrawTime = drawCost;
            drawSamplePending = false;
        }

        LayoutModel model = callback.getLayoutModel();

        long sync = model.syncTime;
        if (sync != lastSyncTime) {
            sumSyncTime += sync;
            syncSampleCount++;
            if (sync < minSyncTime) minSyncTime = sync;
            if (sync > maxSyncTime) maxSyncTime = sync;
            lastSyncTime = sync;
        }

        long bind = callback.getBindTime();
        if (bind != lastBindTime) {
            sumBindTime += bind;
            bindSampleCount++;
            if (bind < minBindTime) minBindTime = bind;
            if (bind > maxBindTime) maxBindTime = bind;
            lastBindTime = bind;
        }

        long layout = callback.getLayoutTime();
        if (layout != lastLayoutTime) {
            sumLayoutTime += layout;
            layoutSampleCount++;
            if (layout < minLayoutTime) minLayoutTime = layout;
            if (layout > maxLayoutTime) maxLayoutTime = layout;
            lastLayoutTime = layout;
        }

        int activeTileCount = callback.getActiveTileCount();
        if (activeTileCount != cachedActiveTileCount) {
            cachedActiveTileCount = activeTileCount;
            activeTileText = "活跃瓦片：" + activeTileCount;
        }

        int recycledTileCount = callback.getRecycledTileCount();
        if (recycledTileCount != cachedRecycledTileCount) {
            cachedRecycledTileCount = recycledTileCount;
            recycledTileText = "回收瓦片：" + recycledTileCount;
        }

        int dyingTileCount = callback.getDyingTileCount();
        if (dyingTileCount != cachedDyingTileCount) {
            cachedDyingTileCount = dyingTileCount;
            dyingTileText = "濒死瓦片：" + dyingTileCount;
        }

        int prefetchTileCount = callback.getPrefetchTileCount();
        if (prefetchTileCount != cachedPrefetchTileCount) {
            cachedPrefetchTileCount = prefetchTileCount;
            prefetchTileText = "预取瓦片：" + prefetchTileCount;
        }

        // 只显示队列历史峰值（高水位，单调不减）：瞬时长度刷新过快既难以肉眼捕捉，
        // 又会导致每帧重建文本累积 GC。峰值只增不减，能稳定停在最大值上供观察，
        // 且极少变化，几乎不产生字符串分配。
        int prefetchQueuePeak = callback.getPrefetchQueuePeak();
        if (prefetchQueuePeak != cachedPrefetchQueuePeak) {
            cachedPrefetchQueuePeak = prefetchQueuePeak;
            prefetchPeakText = "预取峰值：" + prefetchQueuePeak;
        }

        if (model.colStart != cachedColStart || model.rowStart != cachedRowStart
                || model.colEnd != cachedColEnd || model.rowEnd != cachedRowEnd) {
            cachedColStart = model.colStart;
            cachedRowStart = model.rowStart;
            cachedColEnd = model.colEnd;
            cachedRowEnd = model.rowEnd;
            layoutRangeText = "布局范围：" + cachedColStart + "," + cachedRowStart + " " + cachedColEnd + "," + cachedRowEnd;
        }

        if (model.offsetX != cachedOffsetX || model.offsetY != cachedOffsetY) {
            cachedOffsetX = model.offsetX;
            cachedOffsetY = model.offsetY;
            offsetText = String.format(Locale.getDefault(), "当前位置：%.2f,%.2f", cachedOffsetX, cachedOffsetY);
        }

        if (model.contentWidth != cachedContentWidth || model.contentHeight != cachedContentHeight) {
            cachedContentWidth = model.contentWidth;
            cachedContentHeight = model.contentHeight;
            dimensionText = "内容尺寸：" + cachedContentWidth + "/" + cachedContentHeight;
        }
    }

    // 每秒结算:将累计采样转为平均耗时文本,随后重置累计器
    private void settleAverages() {
        fpsText = "实际帧率：" + actualFps + "Hz";

        // 绘制耗时不显示，仅用于反推理论帧率
        if (drawSampleCount > 0) {
            long avgDrawTime = trimmedAverage(sumDrawTime, drawSampleCount, minDrawTime, maxDrawTime);
            long avgTheoreticalFps = avgDrawTime > 0 ? 1_000_000_000L / avgDrawTime : 0;
            theoreticalFpsText = "理论帧率：" + avgTheoreticalFps + "Hz";
        } else {
            theoreticalFpsText = "理论帧率：0Hz";
        }

        if (syncSampleCount > 0) {
            syncTimeText = "同步耗时：" + trimmedAverage(sumSyncTime, syncSampleCount, minSyncTime, maxSyncTime) + "ns";
        } else {
            syncTimeText = "同步耗时：0ns";
        }

        if (bindSampleCount > 0) {
            bindTimeText = "业务耗时：" + trimmedAverage(sumBindTime, bindSampleCount, minBindTime, maxBindTime) + "ns";
        } else {
            bindTimeText = "业务耗时：0ns";
        }

        if (layoutSampleCount > 0) {
            layoutTimeText = "布局耗时：" + trimmedAverage(sumLayoutTime, layoutSampleCount, minLayoutTime, maxLayoutTime) + "ns";
        } else {
            layoutTimeText = "布局耗时：0ns";
        }

        // 重置所有累计器与极值
        resetAccumulators();
    }

    // 剔除一个最小值和一个最大值后求平均；样本不足 3 个时退化为普通算术平均
    private static long trimmedAverage(long sum, long count, long min, long max) {
        if (count >= 3) {
            return (sum - min - max) / (count - 2);
        }
        return count > 0 ? sum / count : 0;
    }

    // 重置全部累计器与极值
    private void resetAccumulators() {
        sumDrawTime = 0; drawSampleCount = 0; minDrawTime = Long.MAX_VALUE; maxDrawTime = Long.MIN_VALUE;
        sumSyncTime = 0; syncSampleCount = 0; minSyncTime = Long.MAX_VALUE; maxSyncTime = Long.MIN_VALUE;
        sumBindTime = 0; bindSampleCount = 0; minBindTime = Long.MAX_VALUE; maxBindTime = Long.MIN_VALUE;
        sumLayoutTime = 0; layoutSampleCount = 0; minLayoutTime = Long.MAX_VALUE; maxLayoutTime = Long.MIN_VALUE;
    }

    // 绘制调试面板
    public void draw(Canvas canvas) {
        // 在这里结束统计，确保结果仅包含非调试绘制时间
        drawEnd = Debug.threadCpuTimeNanos();

        Rect bounds = callback.getBounds();
        canvas.drawRect(bounds, boundPaint);

        // 绘制数据面板
        float lineHeight = infoPaint.getTextSize() * 1.25f;
        float ix = infoMargin;
        float iy = infoMargin + infoPaint.getTextSize();

        canvas.drawText(fpsText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(theoreticalFpsText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(syncTimeText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(bindTimeText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(layoutTimeText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(activeTileText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(recycledTileText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(dyingTileText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(prefetchTileText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(prefetchPeakText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(layoutRangeText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(offsetText, ix, iy, infoPaint);
        iy += lineHeight;
        canvas.drawText(dimensionText, ix, iy, infoPaint);
    }

    // 数据源回调(由宿主实现)
    public interface Callback {
        int getActiveTileCount(); // 活跃瓦片数
        int getRecycledTileCount(); // 回收瓦片数
        int getDyingTileCount(); // 濒死瓦片数
        int getPrefetchTileCount(); // 预取瓦片数
        int getPrefetchQueuePeak(); // 预取队列历史峰值
        Rect getBounds(); // 视窗边界
        LayoutModel getLayoutModel(); // 布局模型
        void postInvalidateOnAnimation(); // 请求下一帧重绘
        long getBindTime(); // 业务绑定耗时
        long getLayoutTime(); // 布局耗时
    }

    // dp 转 px
    private static float dpToPx(Resources res, float dp) {
        return res.getDisplayMetrics().density * dp;
    }
}