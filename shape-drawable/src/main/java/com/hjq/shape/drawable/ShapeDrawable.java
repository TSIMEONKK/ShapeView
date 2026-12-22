package com.hjq.shape.drawable;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.support.annotation.ColorInt;
import android.support.annotation.NonNull;
import android.support.annotation.Nullable;
import android.view.Gravity;
import android.view.View;

/**
 *    author : Android 轮子哥
 *    github : https://github.com/getActivity/ShapeDrawable
 *    time   : 2021/08/14
 *    desc   : 在 {@link android.graphics.drawable.GradientDrawable} 的基础上改造
 */
public class ShapeDrawable extends Drawable {

    /** 调试开关：在硬件 Canvas 上模拟 API < 28 的能力边界。 */
    private static volatile boolean sForceBelowApi28ForDebug;

    /** 4x4 Bayer 有序抖动矩阵，值范围 0~15。 */
    private static final int[][] BAYER_MATRIX = {
            {0, 8, 2, 10},
            {12, 4, 14, 6},
            {3, 11, 1, 9},
            {15, 7, 13, 5}
    };
    /** 抖动纹理固定为 4 行，与 Bayer 矩阵行数及纵向 REPEAT 模式对应。 */
    private static final int DITHER_TEXTURE_HEIGHT = BAYER_MATRIX.length;
    /** 抖动纹理宽度防御上限：仅拦截异常大画布，远高于正常设备全屏渐变长度。 */
    private static final int MAX_DITHER_TEXTURE_WIDTH = 32768;

    private ShapeState mShapeState;

    private final Paint mSolidPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Rect mPadding;
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);   // optional, set by the caller
    private Paint mShadowPaint;
    private ColorFilter mColorFilter;   // optional, set by the caller
    private int mAlpha = 0xFF;  // modified by the caller
    private boolean mDither;

    /** 填充线性渐变的原生 Shader，用于软件 Canvas、非双色等场景回退。 */
    private Shader mSolidGradientShader;
    /** 填充线性渐变的起止点坐标与两端颜色，与 mSolidGradientShader 对应，同时作为抖动纹理缓存 key。 */
    private float mSolidGradientStartX;
    private float mSolidGradientStartY;
    private float mSolidGradientEndX;
    private float mSolidGradientEndY;
    private int mSolidGradientStartColor;
    private int mSolidGradientEndColor;
    /** 当前 Drawable 缓存的填充渐变抖动纹理，仅当渐变坐标或颜色变化时才重建。 */
    @Nullable
    private SolidDitherTexture mSolidDitherTexture;

    private final Path mPath = new Path();
    private final RectF mRect = new RectF();

    private final RectF mShadowRect = new RectF();
    private final Path mShadowPath = new Path();

    private Paint mLayerPaint;    // internal, used if we use saveLayer()
    private boolean mRectDirty;   // internal state
    private boolean mMutated;
    private Path mRingPath;
    private boolean mPathDirty = true;

    /** 当前布局方向 */
    private int mLayoutDirection;

    public ShapeDrawable() {
        this(new ShapeState());
    }

    public ShapeDrawable(ShapeState state) {
        mShapeState = state;
        initializeWithState(state);
        mRectDirty = true;
        mMutated = false;

        mStrokePaint.setStyle(Paint.Style.STROKE);
    }

    /**
     * 获取 Shape 状态对象
     */
    public ShapeState getShapeState() {
        return mShapeState;
    }

    /** 设置是否强制按 API < 28 的硬件能力处理，仅用于调试。 */
    public static void setForceBelowApi28ForDebug(boolean enabled) {
        sForceBelowApi28ForDebug = enabled;
    }

    public static boolean isForceBelowApi28ForDebug() {
        return sForceBelowApi28ForDebug;
    }

    /** 是否按 API < 28 的硬件能力处理。 */
    private static boolean isBelowApi28() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.P || sForceBelowApi28ForDebug;
    }

    /**
     * 硬件阴影模糊半径（混合映射）：无偏移时直传全量，所见即所得（4dp = 4dp 模糊）；
     * 有偏移时沿用旧 BlurMaskFilter 的 API 分档（28+ 取 1/2、< 28 取 1/3），保留边界安全余量。
     * draw() 挂载和 saveCanvasLayer() 扩张必须同源消费该方法，避免离屏 layer 裁切实际阴影。
     * ensureValidRect() 则使用 resolveShadowLayoutRadius()，保证 API 降级前后四侧留白稳定。
     */
    private float resolveShadowBlurRadius() {
        if (!mShapeState.shadowHardware) {
            // 旧模式保持既有映射（legacy 的 BlurMaskFilter 路径实际不消费此方法）
            return mShapeState.shadowSize / 2f;
        }
        // 无偏移：直传全量，所见即所得
        if (mShapeState.shadowOffsetX == 0 && mShapeState.shadowOffsetY == 0) {
            return mShapeState.shadowSize;
        }
        // 有偏移：完整继承旧逻辑分档；isBelowApi28() 含调试开关，便于在 28+ 测试机模拟低版本档位
        return isBelowApi28() ? mShapeState.shadowSize / 3f : mShapeState.shadowSize / 2f;
    }

    /**
     * 计算阴影占位所需的半径。
     *
     * 几何不能跟随 API 或调试开关切换，否则低版本仅降级阴影时会改变卡片内容区域。
     * 因此有偏移场景固定按新模式可达路径中的较大半径 S/2 预留；软件 Canvas 的 S/3
     * 绘制半径可安全落在这份留白中，硬件 Canvas API < 28 虽不画阴影也保持相同几何。
     */
    private float resolveShadowLayoutRadius() {
        if (!mShapeState.shadowHardware) {
            return mShapeState.shadowSize / 2f;
        }
        if (mShapeState.shadowOffsetX == 0 && mShapeState.shadowOffsetY == 0) {
            return mShapeState.shadowSize;
        }
        return mShapeState.shadowSize / 2f;
    }

    @Override
    public boolean getPadding(@NonNull Rect padding) {
        if (mPadding != null) {
            padding.set(mPadding);
            return true;
        }
        return super.getPadding(padding);
    }

    public ShapeDrawable setPadding(int paddingLeft, int paddingTop, int paddingRight, int paddingBottom) {
        return setPadding(new Rect(paddingLeft, paddingTop, paddingRight, paddingBottom));
    }

    public ShapeDrawable setPadding(Rect padding) {
        mPadding = padding;
        mPathDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置 Shape 形状
     *
     * @param shape         Shape 形状类型
     */
    public ShapeDrawable setType(@ShapeTypeLimit int shape) {
        mRingPath = null;
        mShapeState.setType(shape);
        if (shape == ShapeType.LINE) {
            // 线条只绘制描边：若填充画笔仍持有抖动 Shader，先恢复原生 Shader 真正解除 Bitmap 引用
            // （不主动 recycle，避免历史 DisplayList 仍引用时异常）。
            if (mSolidDitherTexture != null && mSolidPaint.getShader() == mSolidDitherTexture.shader) {
                mSolidPaint.setShader(mSolidGradientShader);
            }
            mSolidDitherTexture = null;
        }
        mPathDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置 Shape 宽度
     */
    public ShapeDrawable setWidth(int width) {
        mShapeState.width = width;
        mPathDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置 Shape 高度
     */
    public ShapeDrawable setHeight(int height) {
        mShapeState.height = height;
        mPathDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置矩形的圆角大小
     */
    public ShapeDrawable setRadius(float radius) {
        mShapeState.setCornerRadius(radius);
        mPathDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置矩形的圆角大小
     *
     * @param topLeftRadius         左上圆角大小
     * @param topRightRadius        右上圆角大小
     * @param bottomLeftRadius      左下圆角大小
     * @param bottomRightRadius     右下圆角大小
     */
    public ShapeDrawable setRadius(float topLeftRadius, float topRightRadius, float bottomLeftRadius, float bottomRightRadius) {
        if (topLeftRadius == topRightRadius && topLeftRadius == bottomLeftRadius && topLeftRadius == bottomRightRadius) {
            return setRadius(topLeftRadius);
        }
        // 为 4 个角中的每一个指定半径，对于每个角，该数组包含 2 个值 [X_radius, Y_radius]，角的顺序是左上角、右上角、右下角、左下角
        mShapeState.setCornerRadii(new float[] {
                topLeftRadius, topLeftRadius, topRightRadius, topRightRadius,
                bottomRightRadius, bottomRightRadius, bottomLeftRadius, bottomLeftRadius});
        mPathDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置填充色
     */

    public ShapeDrawable setSolidColor(@ColorInt int startColor, @ColorInt int endColor) {
        return setSolidColor(new int[] {startColor, endColor});
    }

    public ShapeDrawable setSolidColor(@ColorInt int startColor, @ColorInt int centerColor, @ColorInt int endColor) {
        return setSolidColor(new int[] {startColor, centerColor, endColor});
    }

    public ShapeDrawable setSolidColor(@ColorInt int... colors) {
        mShapeState.setSolidColor(colors);
        if (colors == null) {
            mSolidPaint.setColor(0);
        } else if (colors.length == 1) {
            mSolidPaint.setColor(colors[0]);
            mSolidPaint.clearShadowLayer();
        }
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置填充色渐变类型
     */
    public ShapeDrawable setSolidGradientType(@ShapeGradientTypeLimit int type) {
        mShapeState.setSolidGradientType(type);
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置填充色渐变方向
     */
    public ShapeDrawable setSolidGradientOrientation(ShapeGradientOrientation orientation) {
        // 动态传入 null 时沿用旧默认方向，避免绘制阶段 switch 抛空指针。
        mShapeState.solidGradientOrientation = orientation == null ?
                ShapeGradientOrientation.TOP_TO_BOTTOM : orientation;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置填充色渐变中心 X 点坐标的相对位置（默认值为 0.5）
     */
    public ShapeDrawable setSolidGradientCenterX(float centerX) {
        mShapeState.solidCenterX = centerX;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置填充色渐变中心 Y 点坐标的相对位置（默认值为 0.5）
     */
    public ShapeDrawable setSolidGradientCenterY(float centerY) {
        mShapeState.solidCenterY = centerY;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置填充色渐变半径大小
     */
    public ShapeDrawable setSolidGradientRadius(float radius) {
        mShapeState.gradientRadius = radius;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置边框色
     */

    public ShapeDrawable setStrokeColor(@ColorInt int startColor, @ColorInt int endColor) {
        return setStrokeColor(new int[] {startColor, endColor});
    }

    public ShapeDrawable setStrokeColor(@ColorInt int startColor, @ColorInt int centerColor, @ColorInt int endColor) {
        return setStrokeColor(new int[] {startColor, centerColor, endColor});
    }

    public ShapeDrawable setStrokeColor(@ColorInt int... colors) {
        mShapeState.setStrokeColor(colors);
        // 颜色数量变化后，旧停靠点可能不再匹配；不匹配时回退均分停靠点。
        if (!isGradientPositionsValid(mShapeState.strokeColors, mShapeState.strokePositions)) {
            mShapeState.strokePositions = null;
        }
        if (colors == null || colors.length == 0) {
            // 空数组和 null 都表示清除描边，避免残留旧 Shader 或颜色。
            mStrokePaint.setColor(0);
            mStrokePaint.clearShadowLayer();
        } else if (colors.length == 1) {
            mStrokePaint.setColor(colors[0]);
            mStrokePaint.clearShadowLayer();
        }
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置边框色渐变方向
     */
    public ShapeDrawable setStrokeGradientOrientation(ShapeGradientOrientation orientation) {
        // 动态传入 null 时沿用旧默认方向，避免绘制阶段 switch 抛空指针。
        mShapeState.strokeGradientOrientation = orientation == null ?
                ShapeGradientOrientation.TOP_TO_BOTTOM : orientation;
        mShapeState.strokeGradientAngle = Float.NaN;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置描边渐变停靠位置。数组长度必须和描边颜色数一致。
     */
    public ShapeDrawable setStrokeGradientPositions(float[] positions) {
        // 颜色可能稍后才设置，先保留格式合法的位置；颜色设置时会再次校验长度。
        // 配置不合法时使用系统默认均分停靠点，不向业务方抛出异常。
        mShapeState.strokePositions = isGradientPositionsRangeValid(positions) ?
                positions.clone() : null;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置描边渐变角度。0 度从左至右，90 度从上至下。
     */
    public ShapeDrawable setStrokeGradientAngle(float angle) {
        if (Float.isNaN(angle) || Float.isInfinite(angle)) {
            // 角度无效时继续使用离散方向。
            mShapeState.strokeGradientAngle = Float.NaN;
            mRectDirty = true;
            invalidateSelf();
            return this;
        }
        mShapeState.strokeGradientAngle = angle;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置边框大小
     */
    public ShapeDrawable setStrokeSize(int size) {
        mShapeState.setStrokeSize(size);
        mStrokePaint.setStrokeWidth(size);
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置边框每一节虚线宽度
     */
    public ShapeDrawable setStrokeDashSize(float dashSize) {
        mShapeState.strokeDashSize = dashSize;
        mStrokePaint.setPathEffect(dashSize > 0 ?
                new DashPathEffect(new float[] {dashSize, mShapeState.strokeDashGap}, 0) : null);
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置边框虚线每一节间隔
     */
    public ShapeDrawable setStrokeDashGap(float dashGap) {
        mShapeState.strokeDashGap = dashGap;
        mStrokePaint.setPathEffect(mShapeState.strokeDashSize > 0 ?
                new DashPathEffect(new float[] {mShapeState.strokeDashSize, dashGap}, 0) : null);
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * <p>Sets whether or not this drawable will honor its <code>level</code>
     * property.</p>
     * <p><strong>Note</strong>: changing this property will affect all instances
     * of a drawable loaded from a resource. It is recommended to invoke
     * {@link #mutate()} before changing this property.</p>
     *
     * @param useLevel True if this drawable should honor its level, false otherwise
     *
     * @see #mutate()
     * @see #setLevel(int)
     * @see #getLevel()
     */
    public ShapeDrawable setUseLevel(boolean useLevel) {
        mShapeState.useLevel = useLevel;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置阴影颜色
     */
    public ShapeDrawable setShadowColor(@ColorInt int color) {
        mShapeState.shadowColor = color;
        mPathDirty = true;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置阴影大小
     */
    public ShapeDrawable setShadowSize(int size) {
        mShapeState.shadowSize = size;
        mPathDirty = true;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /** 设置是否按当前 Canvas 能力绘制阴影。 */
    public ShapeDrawable setShadowHardware(boolean hardware) {
        if (mShapeState.shadowHardware != hardware) {
            mShapeState.shadowHardware = hardware;
            // 新模式的四侧阴影留白依赖该开关，直接使用 Drawable 时也必须重算几何。
            mPathDirty = true;
            mRectDirty = true;
            invalidateSelf();
        }
        return this;
    }

    /**
     * 设置阴影占位大小。该值只缩小形状绘制区域，不绘制阴影，也不会要求软件图层。
     */
    public ShapeDrawable setShadowInsetSize(int size) {
        mShapeState.setShadowInsetSize(size);
        mPathDirty = true;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置阴影水平偏移
     */
    public ShapeDrawable setShadowOffsetX(int offsetX) {
        mShapeState.shadowOffsetX = offsetX;
        mPathDirty = true;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置阴影垂直偏移
     */
    public ShapeDrawable setShadowOffsetY(int offsetY) {
        mShapeState.shadowOffsetY = offsetY;
        mPathDirty = true;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置内环的半径大小
     */
    public ShapeDrawable setRingInnerRadiusSize(int size) {
        mShapeState.ringInnerRadiusSize = size;
        mShapeState.ringInnerRadiusRatio = 0;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置内环的半径比率
     */
    public ShapeDrawable setRingInnerRadiusRatio(float ratio) {
        mShapeState.ringInnerRadiusRatio = ratio;
        mShapeState.ringInnerRadiusSize = -1;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置外环的厚度大小
     */
    public ShapeDrawable setRingThicknessSize(int size) {
        mShapeState.ringThicknessSize = size;
        mShapeState.ringThicknessRatio = 0;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置外环的厚度比率
     */
    public ShapeDrawable setRingThicknessRatio(float ratio) {
        mShapeState.ringThicknessRatio = ratio;
        mShapeState.ringThicknessSize = -1;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 设置线条重心
     */
    public ShapeDrawable setLineGravity(int lineGravity) {
        mShapeState.lineGravity = lineGravity;
        mRectDirty = true;
        invalidateSelf();
        return this;
    }

    /**
     * 将当前 Drawable 对象应用到 View 背景
     */
    public void intoBackground(View view) {
        if (mShapeState.shadowHardware) {
            // 新开关只解除软件层，保留宿主为属性动画等场景创建的硬件层。
            if (view.getLayerType() == View.LAYER_TYPE_SOFTWARE) {
                view.setLayerType(View.LAYER_TYPE_NONE, null);
            }
        } else if (mShapeState.strokeDashGap > 0 || mShapeState.shadowSize > 0) {
            // 需要关闭硬件加速，否则虚线或者阴影在某些手机上面无法生效
            view.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }
        view.setBackground(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            // 布局方向
            int layoutDirection = view.getLayoutDirection();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setLayoutDirection(layoutDirection);
            }
        }
    }

    @SuppressLint("WrongConstant")
    @Override
    public void draw(@NonNull Canvas canvas) {
        if (!ensureValidRect()) {
            // nothing to draw
            return;
        }

        // remember the alpha values, in case we temporarily overwrite them
        // when we modulate them with mAlpha
        final int prevFillAlpha = mSolidPaint.getAlpha();
        final int prevStrokeAlpha = mStrokePaint.getAlpha();
        // compute the modulate alpha values
        final int currFillAlpha = modulateAlpha(prevFillAlpha);
        final int currStrokeAlpha = modulateAlpha(prevStrokeAlpha);

        final ShapeState st = mShapeState;
        final boolean haveShadow = st.shadowSize > 0;
        final boolean haveStroke = currStrokeAlpha > 0 && mStrokePaint.getStrokeWidth() > 0;
        final boolean haveFill = currFillAlpha > 0;
        // 只有可见填充才需要选择 Shader；线条仅绘制描边，不生成填充纹理。
        final boolean canUseFillShader = haveFill && st.shapeType != ShapeType.LINE;
        if (canUseFillShader) {
            applySolidDitherShader(canvas);
        }

        // API < 28 的硬件 Canvas 不支持非文本阴影和线条 PathEffect；软件 Canvas 可正常绘制。
        final boolean hardwareBelow28 = st.shadowHardware && canvas.isHardwareAccelerated() && isBelowApi28();
        final boolean drawLegacyShadow = haveShadow && !st.shadowHardware;
        final boolean drawShadowLayer = haveShadow && st.shadowHardware && !hardwareBelow28;
        // DashPathEffect 仅在虚线段长度大于 0 时创建；gap 单独配置不能把实线误判为虚线。
        final boolean skipDashedStroke = hardwareBelow28 && st.strokeDashSize > 0;
        /*  we need a layer iff we're drawing both a fill and stroke, and the
            stroke is non-opaque, and our shape type actually supports
            fill+stroke. Otherwise we can just draw the stroke (if any) on top
            of the fill (if any) without worrying about blending artifacts.
         */
        final boolean useLayer = !skipDashedStroke && haveStroke && haveFill && st.shapeType != ShapeType.LINE &&
                 currStrokeAlpha < 255 && (mAlpha < 255 || mColorFilter != null);

        /*  Drawing with a layer is slower than direct drawing, but it
            allows us to apply paint effects like alpha and color filter to
            the result of multiple separate draws. In our case, if the user
            asks for a non-opaque alpha value (via setAlpha), and we're
            stroking, then we need to apply the alpha AFTER we've drawn
            both the fill and the stroke.
        */

        if (useLayer) {
            if (mLayerPaint == null) {
                mLayerPaint = new Paint();
            }
            mLayerPaint.setDither(mDither);
            mLayerPaint.setAlpha(mAlpha);
            mLayerPaint.setColorFilter(mColorFilter);

            float rad = mStrokePaint.getStrokeWidth();
            if (drawShadowLayer) {
                // 离屏 layer 必须包含阴影模糊半径和偏移，避免内部裁切；半径与挂载处同源。
                rad += resolveShadowBlurRadius() +
                        Math.max(Math.abs(mShapeState.shadowOffsetX),
                                Math.abs(mShapeState.shadowOffsetY));
            }
            ShapeDrawableUtils.saveCanvasLayer(canvas, mRect.left - rad, mRect.top - rad,
                    mRect.right + rad, mRect.bottom + rad, mLayerPaint);

            // don't perform the filter in our individual paints
            // since the layer will do it for us
            mSolidPaint.setColorFilter(null);
            mStrokePaint.setColorFilter(null);
        } else {
            /*  if we're not using a layer, apply the dither/filter to our
                individual paints
            */
            mSolidPaint.setAlpha(currFillAlpha);
            mSolidPaint.setDither(mDither);
            mSolidPaint.setColorFilter(mColorFilter);
            if (mColorFilter != null && !mShapeState.hasSolidColor) {
                mSolidPaint.setColor(mAlpha << 24);
            }
            if (haveStroke) {
                mStrokePaint.setAlpha(currStrokeAlpha);
                mStrokePaint.setDither(mDither);
                mStrokePaint.setColorFilter(mColorFilter);
            }
        }

        // ShadowLayer 会跨帧保留，先清理两个复用画笔，避免状态切换后出现双重阴影。
        mSolidPaint.clearShadowLayer();
        mStrokePaint.clearShadowLayer();

        if (drawShadowLayer) {
            // 混合映射：无偏移直传全量；有偏移按旧方案 API 分档（规则见 resolveShadowBlurRadius）
            float radius = resolveShadowBlurRadius();
            Paint shadowSource = st.shapeType == ShapeType.LINE ? mStrokePaint :
                    (haveFill ? mSolidPaint : (haveStroke ? mStrokePaint : null));
            if (shadowSource != null) {
                shadowSource.setShadowLayer(radius, mShapeState.shadowOffsetX,
                        mShapeState.shadowOffsetY, mShapeState.shadowColor);
            }
        } else if (drawLegacyShadow) {
            if (mShadowPaint == null) {
                mShadowPaint = new Paint();
                mShadowPaint.setColor(Color.TRANSPARENT);
                mShadowPaint.setStyle(Paint.Style.STROKE);
            }

            if (haveStroke) {
                mShadowPaint.setStrokeWidth(mStrokePaint.getStrokeWidth());
            } else {
                mShadowPaint.setStrokeWidth(mShapeState.shadowSize / 4f);
            }

            int shadowColor = mShapeState.shadowColor;
            // 如果阴影颜色是非透明的，则需要设置一点透明度进去，否则会显示不出来
            if (ShapeDrawableUtils.setColorAlphaComponent(mShapeState.shadowColor, 255) == mShapeState.shadowColor) {
                shadowColor = ShapeDrawableUtils.setColorAlphaComponent(mShapeState.shadowColor, 254);
            }

             mShadowPaint.setColor(shadowColor);

             float shadowRadius;
             // 这里解释一下为什么要阴影大小除以倍数，因为如果不这么做会导致阴影显示会超过 View 边界，从而导致出现阴影被截断的效果
             if (Build.VERSION.SDK_INT >= 28) {
                 shadowRadius = mShapeState.shadowSize / 2f;
             } else {
                 shadowRadius = mShapeState.shadowSize / 3f;
             }
             mShadowPaint.setMaskFilter(new BlurMaskFilter(shadowRadius, BlurMaskFilter.Blur.NORMAL));

        }

        switch (st.shapeType) {
            case ShapeType.RECTANGLE:
                if (st.radiusArray != null) {
                    if (mPathDirty || mRectDirty) {
                        mPath.reset();
                        mPath.addRoundRect(mRect, st.radiusArray, Path.Direction.CW);
                        mPathDirty = mRectDirty = false;
                    }
                    if (drawLegacyShadow) {
                        mShadowPath.reset();
                        mShadowPath.addRoundRect(mShadowRect, st.radiusArray, Path.Direction.CW);
                        canvas.drawPath(mShadowPath, mShadowPaint);
                    }
                    canvas.drawPath(mPath, mSolidPaint);
                    if (haveStroke && !skipDashedStroke) {
                        canvas.drawPath(mPath, mStrokePaint);
                    }
                } else if (st.radius > 0.0f) {
                    // since the caller is only giving us 1 value, we will force
                    // it to be square if the rect is too small in one dimension
                    // to show it. If we did nothing, Skia would clamp the rad
                    // independently along each axis, giving us a thin ellipse
                    // if the rect were very wide but not very tall
                    float rad = st.radius;
                    float r = Math.min(mRect.width(), mRect.height()) * 0.5f;
                    if (rad > r) {
                        rad = r;
                    }
                    if (drawLegacyShadow) {
                        canvas.drawRoundRect(mShadowRect, rad, rad, mShadowPaint);
                    }
                    canvas.drawRoundRect(mRect, rad, rad, mSolidPaint);
                    if (haveStroke && !skipDashedStroke) {
                        canvas.drawRoundRect(mRect, rad, rad, mStrokePaint);
                    }
                } else {
                    if (drawLegacyShadow) {
                        canvas.drawRect(mShadowRect, mShadowPaint);
                    }
                    if (mSolidPaint.getColor() != 0 || mColorFilter != null ||
                            mSolidPaint.getShader() != null) {
                        canvas.drawRect(mRect, mSolidPaint);
                    }
                    if (haveStroke && !skipDashedStroke) {
                        canvas.drawRect(mRect, mStrokePaint);
                    }
                }
                break;
            case ShapeType.OVAL:
                if (drawLegacyShadow) {
                    canvas.drawOval(mShadowRect, mShadowPaint);
                }
                canvas.drawOval(mRect, mSolidPaint);
                if (haveStroke && !skipDashedStroke) {
                    canvas.drawOval(mRect, mStrokePaint);
                }
                break;
            case ShapeType.LINE: {
                RectF r = mRect;
                float startX;
                float startY;
                float stopX;
                float stopY;
                int lineGravity;
                Callback callback = getCallback();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && callback instanceof View) {
                    int layoutDirection = ((View) callback).getContext().getResources().getConfiguration().getLayoutDirection();
                    lineGravity = Gravity.getAbsoluteGravity(st.lineGravity, layoutDirection);
                } else {
                    lineGravity = st.lineGravity;
                }

                switch (lineGravity) {
                    case Gravity.LEFT:
                        startX = 0;
                        startY = 0;
                        stopX = 0;
                        stopY = r.bottom;
                        break;
                    case Gravity.RIGHT:
                        startX = r.right;
                        startY = 0;
                        stopX = r.right;
                        stopY = r.bottom;
                        break;
                    case Gravity.TOP:
                        startX = 0;
                        startY = 0;
                        stopX = r.right;
                        stopY = 0;
                        break;
                    case Gravity.BOTTOM:
                        startX = 0;
                        startY = r.bottom;
                        stopX = r.right;
                        stopY = r.bottom;
                        break;
                    case Gravity.CENTER:
                    default:
                        float y = r.centerY();
                        startX = r.left;
                        startY = y;
                        stopX = r.right;
                        stopY = y;
                        break;
                }

                if (drawLegacyShadow) {
                    canvas.drawLine(startX, startY, stopX, stopY, mShadowPaint);
                }
                if (!skipDashedStroke) {
                    canvas.drawLine(startX, startY, stopX, stopY, mStrokePaint);
                }
                break;
            }
            case ShapeType.RING:
                Path path = buildRing(st);
                if (drawLegacyShadow) {
                    canvas.drawPath(path, mShadowPaint);
                }
                canvas.drawPath(path, mSolidPaint);
                if (haveStroke && !skipDashedStroke) {
                    canvas.drawPath(path, mStrokePaint);
                }
                break;
            default:
                break;
        }

        if (useLayer) {
            canvas.restore();
        } else {
            mSolidPaint.setAlpha(prevFillAlpha);
            if (haveStroke) {
                mStrokePaint.setAlpha(prevStrokeAlpha);
            }
        }
    }

    @Override
    public boolean onLayoutDirectionChanged(int layoutDirection) {
        if (mLayoutDirection == layoutDirection) {
            return false;
        }
        mLayoutDirection = layoutDirection;
        // 渐变方向、阴影留白与路径都可能依赖布局方向，必须强制重算并触发重绘。
        mRectDirty = true;
        mPathDirty = true;
        invalidateSelf();
        return true;
    }

    private int modulateAlpha(int alpha) {
        int scale = mAlpha + (mAlpha >> 7);
        return alpha * scale >> 8;
    }

    @Override
    public int getChangingConfigurations() {
        return super.getChangingConfigurations() | mShapeState.changingConfigurations;
    }

    @Override
    public void setAlpha(int alpha) {
        if (alpha != mAlpha) {
            mAlpha = alpha;
            invalidateSelf();
        }
    }

    @Override
    public int getAlpha() {
        return mAlpha;
    }

    @Override
    public void setDither(boolean dither) {
        if (dither != mDither) {
            mDither = dither;
            invalidateSelf();
        }
    }

    @Override
    public void setColorFilter(ColorFilter cf) {
        if (cf != mColorFilter) {
            mColorFilter = cf;
            invalidateSelf();
        }
    }

    @Override
    public int getOpacity() {
        return mShapeState.opaque ? PixelFormat.OPAQUE : PixelFormat.TRANSLUCENT;
    }

    @Override
    protected void onBoundsChange(Rect r) {
        super.onBoundsChange(r);
        mRingPath = null;
        mPathDirty = true;
        mRectDirty = true;
    }

    @Override
    protected boolean onLevelChange(int level) {
        super.onLevelChange(level);
        mRectDirty = true;
        mPathDirty = true;
        invalidateSelf();
        return true;
    }

    private Path buildRing(ShapeState shapeState) {
        if (mRingPath != null && (!shapeState.useLevelForShape || !mPathDirty)) {
            return mRingPath;
        }
        mPathDirty = false;

        float sweep = shapeState.useLevelForShape ? (360.0f * getLevel() / 10000f) : 360f;

        RectF bounds = new RectF(mRect);

        float x = bounds.width() / 2.0f;
        float y = bounds.height() / 2.0f;

        float thickness = shapeState.ringThicknessSize != -1 ?
                shapeState.ringThicknessSize : bounds.width() / shapeState.ringThicknessRatio;
        // inner radius
        float radius = shapeState.ringInnerRadiusSize != -1 ?
                shapeState.ringInnerRadiusSize : bounds.width() / shapeState.ringInnerRadiusRatio;

        RectF innerBounds = new RectF(bounds);
        innerBounds.inset(x - radius, y - radius);

        bounds = new RectF(innerBounds);
        bounds.inset(-thickness, -thickness);

        if (mRingPath == null) {
            mRingPath = new Path();
        } else {
            mRingPath.reset();
        }

        final Path ringPath = mRingPath;
        // arcTo treats the sweep angle mod 360, so check for that, since we
        // think 360 means draw the entire oval
        if (sweep < 360 && sweep > -360) {
            ringPath.setFillType(Path.FillType.EVEN_ODD);
            // inner top
            ringPath.moveTo(x + radius, y);
            // outer top
            ringPath.lineTo(x + radius + thickness, y);
            // outer arc
            ringPath.arcTo(bounds, 0.0f, sweep, false);
            // inner arc
            ringPath.arcTo(innerBounds, sweep, -sweep, false);
            ringPath.close();
        } else {
            // add the entire ovals
            ringPath.addOval(bounds, Path.Direction.CW);
            ringPath.addOval(innerBounds, Path.Direction.CCW);
        }

        return ringPath;
    }

    /**
     * This checks mRectIsDirty, and if it is true, recomputes both our drawing
     * rectangle (mRect) and the gradient itself, since it depends on our
     * rectangle too.
     * @return true if the resulting rectangle is not empty, false otherwise
     */
    private boolean ensureValidRect() {
        if (!mRectDirty) {
            return !mRect.isEmpty();
        }

        mRectDirty = false;

        // 几何重建时原生线性 Shader 会在下方重新创建；抖动纹理按参数 key 在绘制时复用。
        mSolidGradientShader = null;

        Rect bounds = getBounds();
        float inset = mStrokePaint.getStrokeWidth() * 0.5f;

        final ShapeState st = mShapeState;

        // 正常阴影和仅占位阴影都需要预留同一块绘制空间，避免卡片尺寸发生变化。
        int shadowInsetSize = Math.max(mShapeState.shadowSize, mShapeState.shadowInsetSize);
        float leftShadowInset = shadowInsetSize;
        float topShadowInset = shadowInsetSize;
        float rightShadowInset = shadowInsetSize;
        float bottomShadowInset = shadowInsetSize;
        if (mShapeState.shadowHardware && mShapeState.shadowSize > 0) {
            // ShadowLayer 的偏移由系统直接施加到阴影上。只有偏移超过原留白时，
            // 才按四边分别补足空间，避免阴影被 Drawable/View 边界裁剪。
            // 几何使用跨 API 稳定的占位半径，避免低版本仅降级阴影时内容区域发生变化。
            float radius = resolveShadowLayoutRadius();
            leftShadowInset = Math.max(leftShadowInset, (float) Math.ceil(radius - mShapeState.shadowOffsetX));
            topShadowInset = Math.max(topShadowInset, (float) Math.ceil(radius - mShapeState.shadowOffsetY));
            rightShadowInset = Math.max(rightShadowInset, (float) Math.ceil(radius + mShapeState.shadowOffsetX));
            bottomShadowInset = Math.max(bottomShadowInset, (float) Math.ceil(radius + mShapeState.shadowOffsetY));
        }
        float left = bounds.left + inset + leftShadowInset;
        float top = bounds.top + inset + topShadowInset;
        float right = bounds.right - inset - rightShadowInset;
        float bottom = bounds.bottom - inset - bottomShadowInset;

        mRect.set(left, top, right, bottom);

        float shadowLet;
        float shadowTop;
        float shadowRight;
        float shadowBottom;

        if (mShapeState.shadowOffsetX > 0) {
            shadowLet = left + mShapeState.shadowOffsetX;
            shadowRight = right;
        } else {
            shadowLet = left;
            shadowRight = right + mShapeState.shadowOffsetX;
        }

        if (mShapeState.shadowOffsetY > 0) {
            shadowTop = top + mShapeState.shadowOffsetY;
            shadowBottom = bottom;
        } else {
            shadowTop = top;
            shadowBottom = bottom + mShapeState.shadowOffsetY;
        }

        mShadowRect.set(shadowLet, shadowTop, shadowRight, shadowBottom);

        if (mRect.isEmpty()) {
            // 空尺寸控件不创建起止点重合的 LinearGradient，避免系统抛参数异常。
            mSolidPaint.setShader(null);
            mStrokePaint.setShader(null);
            mSolidDitherTexture = null;
            return false;
        }

        if (st.solidColors == null) {
            mSolidPaint.setShader(null);
            mSolidDitherTexture = null;
        }

        if (st.strokeColors == null) {
            mStrokePaint.setShader(null);
        }

        if (st.solidColors != null) {
            RectF rect = mRect;

            if (st.solidGradientType != ShapeGradientType.LINEAR_GRADIENT) {
                // 径向、扫描等非填充线性渐变的旧抖动纹理缓存直接释放（不主动 recycle）。
                mSolidDitherTexture = null;
                mSolidGradientStartColor = 0;
                mSolidGradientEndColor = 0;
            }

            switch (st.solidGradientType) {
                case ShapeGradientType.LINEAR_GRADIENT: {
                    final float level = st.useLevel ? getLevel() / 10000f : 1f;
                    float[] coordinate = ShapeDrawableUtils.computeLinearGradientCoordinate(
                        mLayoutDirection, mRect, level, st.solidGradientOrientation);
                    mSolidGradientStartX = coordinate[0];
                    mSolidGradientStartY = coordinate[1];
                    mSolidGradientEndX = coordinate[2];
                    mSolidGradientEndY = coordinate[3];
                    if (st.solidColors.length == 2 && st.positions == null) {
                        // 记录当前两端颜色，与坐标一起作为抖动纹理的缓存 key。
                        mSolidGradientStartColor = st.solidColors[0];
                        mSolidGradientEndColor = st.solidColors[1];
                    } else {
                        // 不满足抖动条件时释放旧缓存，避免无意义持有纹理。
                        mSolidDitherTexture = null;
                        mSolidGradientStartColor = 0;
                        mSolidGradientEndColor = 0;
                    }
                    LinearGradient shader = new LinearGradient(coordinate[0], coordinate[1], coordinate[2], coordinate[3],
                            st.solidColors, st.positions, Shader.TileMode.CLAMP);
                    mSolidGradientShader = shader;
                    mSolidPaint.setShader(shader);
                    break;
                }
                case ShapeGradientType.RADIAL_GRADIENT: {
                    float x0;
                    float y0;
                    x0 = rect.left + (rect.right - rect.left) * st.solidCenterX;
                    y0 = rect.top + (rect.bottom - rect.top) * st.solidCenterY;

                    final float level = st.useLevel ? getLevel() / 10000f : 1f;

                    mSolidPaint.setShader(new RadialGradient(x0, y0,
                            level * st.gradientRadius, st.solidColors, null,
                            Shader.TileMode.CLAMP));
                    break;
                }
                case ShapeGradientType.SWEEP_GRADIENT: {
                    float x0;
                    float y0;

                    x0 = rect.left + (rect.right - rect.left) * st.solidCenterX;
                    y0 = rect.top + (rect.bottom - rect.top) * st.solidCenterY;

                    int[] tempSolidColors = st.solidColors;
                    float[] tempSolidPositions = null;

                    if (st.useLevel) {
                        tempSolidColors = st.tempSolidColors;
                        final int length = st.solidColors.length;
                        if (tempSolidColors == null || tempSolidColors.length != length + 1) {
                            tempSolidColors = st.tempSolidColors = new int[length + 1];
                        }
                        System.arraycopy(st.solidColors, 0, tempSolidColors, 0, length);
                        tempSolidColors[length] = st.solidColors[length - 1];


                        tempSolidPositions = st.tempSolidPositions;
                        final float fraction = 1f / (length - 1);
                        if (tempSolidPositions == null || tempSolidPositions.length != length + 1) {
                            tempSolidPositions = st.tempSolidPositions = new float[length + 1];
                        }

                        final float level = getLevel() / 10000f;
                        for (int i = 0; i < length; i++) {
                            tempSolidPositions[i] = i * fraction * level;
                        }
                        tempSolidPositions[length] = 1f;
                    }

                    mSolidPaint.setShader(new SweepGradient(x0, y0, tempSolidColors, tempSolidPositions));
                    break;
                }
                default: {
                    // 非法渐变类型不保留上一次的 Shader 和纹理缓存，避免残旧内容继续显示。
                    mSolidPaint.setShader(null);
                    mSolidGradientShader = null;
                    mSolidDitherTexture = null;
                    mSolidGradientStartColor = 0;
                    mSolidGradientEndColor = 0;
                    break;
                }
            }

            // If we don't have a solid color, the alpha channel must be
            // maxed out so that alpha modulation works correctly.
            if (!st.hasSolidColor) {
                mSolidPaint.setColor(Color.BLACK);
            }
        }

        if (st.strokeColors != null) {
            final float level = st.useLevel ? getLevel() / 10000f : 1f;
            float[] coordinate = Float.isNaN(st.strokeGradientAngle) ?
                    ShapeDrawableUtils.computeLinearGradientCoordinate(
                            mLayoutDirection, mRect, level, st.strokeGradientOrientation) :
                    ShapeDrawableUtils.computeLinearGradientCoordinate(mRect, st.strokeGradientAngle);
            try {
                mStrokePaint.setShader(new LinearGradient(coordinate[0], coordinate[1], coordinate[2], coordinate[3],
                        st.strokeColors, st.strokePositions, Shader.TileMode.CLAMP));
            } catch (RuntimeException exception) {
                // 系统对异常颜色/停靠点做最后兜底：先尝试均分停靠点，仍失败则退回首个颜色。
                try {
                    mStrokePaint.setShader(new LinearGradient(coordinate[0], coordinate[1], coordinate[2], coordinate[3],
                            st.strokeColors, null, Shader.TileMode.CLAMP));
                } catch (RuntimeException ignored) {
                    mStrokePaint.setShader(null);
                    mStrokePaint.setColor(st.strokeColors.length > 0 ? st.strokeColors[0] : Color.TRANSPARENT);
                }
            }

            if (!st.hasStrokeColor && mStrokePaint.getShader() != null) {
                mStrokePaint.setColor(Color.BLACK);
            }
        }
        return !mRect.isEmpty();
    }

    /**
     * 根据当前 Canvas 能力选择填充渐变 Shader。
     * 只有硬件阴影、硬件加速 Canvas、双色且无自定义停靠点的线性渐变才自动使用抖动纹理，
     * 其他情况保持原生 Shader，确保软件绘制与兼容性。
     */
    private void applySolidDitherShader(@NonNull Canvas canvas) {
        final ShapeState st = mShapeState;
        if (st.solidGradientType != ShapeGradientType.LINEAR_GRADIENT || st.solidColors == null) {
            // 纯色、径向、扫描渐变不参与抖动。
            return;
        }
        if (!st.shadowHardware) {
            // 关闭硬件阴影时释放旧抖动纹理缓存（不主动 recycle），回退原生绘制。
            mSolidDitherTexture = null;
            mSolidPaint.setShader(mSolidGradientShader);
            return;
        }
        if (st.useLevel) {
            // level 驱动的渐变端点会逐帧变化，保持原生 Shader，避免每帧重建 Bitmap 和 GPU 纹理。
            mSolidDitherTexture = null;
            mSolidPaint.setShader(mSolidGradientShader);
            return;
        }
        // mSolidGradientShader 与缓存 key 同源生成；它为空说明当前没有有效的原生渐变快照，不复用旧纹理。
        if (mSolidGradientShader == null || !canvas.isHardwareAccelerated()
                || st.solidColors.length != 2 || st.positions != null) {
            // 软件 Canvas 回退原生并保留缓存供切回硬件复用；非双色和自定义停靠点已在重算时清理缓存。
            mSolidPaint.setShader(mSolidGradientShader);
            return;
        }
        final int startColor = mSolidGradientStartColor;
        final int endColor = mSolidGradientEndColor;
        if ((startColor >>> 24) == 0 && (endColor >>> 24) == 0) {
            // 两端颜色全透明时无需分配整张透明纹理，回退原生渐变即可。
            mSolidDitherTexture = null;
            mSolidPaint.setShader(mSolidGradientShader);
            return;
        }
        final int maxTextureWidth = Math.min(MAX_DITHER_TEXTURE_WIDTH, canvas.getMaximumBitmapWidth());
        if (maxTextureWidth <= 0) {
            mSolidPaint.setShader(mSolidGradientShader);
            return;
        }
        SolidDitherTexture dither = mSolidDitherTexture;
        if (dither == null || !dither.matches(mSolidGradientStartX, mSolidGradientStartY,
                mSolidGradientEndX, mSolidGradientEndY,
                startColor, endColor, maxTextureWidth)) {
            dither = createSolidDitherTexture(mSolidGradientStartX, mSolidGradientStartY,
                    mSolidGradientEndX, mSolidGradientEndY,
                    startColor, endColor, maxTextureWidth);
            mSolidDitherTexture = dither;
        }
        if (dither.shader != null) {
            // 抖动纹理必须关闭滤波，避免相邻 texel 被双线性平滑后重新形成色带。
            // mSolidPaint 为当前 Drawable 私有画笔，始终关闭滤波不会影响其他绘制。
            mSolidPaint.setFilterBitmap(false);
            mSolidPaint.setShader(dither.shader);
            return;
        }
        // 纹理创建失败（几何无效、超出硬件纹理上限或 OOM）时回退原生线性渐变。
        mSolidPaint.setShader(mSolidGradientShader);
    }

    /**
     * 按指定的渐变端点与颜色生成 4 行 Bayer 抖动纹理缓存。
     * 每个 ShapeDrawable 独立复用一张纹理；宽度补为 2 的幂以兼容旧版 GLES2 的 REPEAT 纹理要求。
     * 几何无效、超出硬件最大纹理尺寸或异常时返回 shader 为 null 的缓存。
     */
    @NonNull
    private static SolidDitherTexture createSolidDitherTexture(float startX, float startY,
                                                               float endX, float endY,
                                                               int startColor, int endColor,
                                                               int maxTextureWidth) {
        if (isNotFinite(startX) || isNotFinite(startY) || isNotFinite(endX) || isNotFinite(endY)) {
            return new SolidDitherTexture(null, 0, startX, startY, endX, endY,
                    startColor, endColor, maxTextureWidth);
        }
        final float deltaX = endX - startX;
        final float deltaY = endY - startY;
        final double length = Math.hypot(deltaX, deltaY);
        // !(length > 0.0) 同时拦截 0、负数和 NaN；Infinity 会命中宽度上限。
        if (!(length > 0.0) || length > MAX_DITHER_TEXTURE_WIDTH) {
            return new SolidDitherTexture(null, 0, startX, startY, endX, endY,
                    startColor, endColor, maxTextureWidth);
        }
        final int gradientPixelLength = (int) Math.ceil(length);
        final int textureWidth = nextPowerOfTwo(gradientPixelLength);
        // 宽度不超过 Canvas 硬件纹理上限，避免纹理上传失败导致页面填充或阴影异常。
        if (textureWidth <= 0 || textureWidth > maxTextureWidth) {
            return new SolidDitherTexture(null, 0, startX, startY, endX, endY,
                    startColor, endColor, maxTextureWidth);
        }
        final Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(textureWidth, DITHER_TEXTURE_HEIGHT, Bitmap.Config.ARGB_8888);
            bitmap.setPixels(createDitherPixels(startColor, endColor, textureWidth,
                            gradientPixelLength, (float) length),
                    0, textureWidth, 0, 0, textureWidth, DITHER_TEXTURE_HEIGHT);
        } catch (RuntimeException | OutOfMemoryError ignored) {
            // 极端尺寸或内存不足时回退原生 LinearGradient，不影响正常绘制。
            return new SolidDitherTexture(null, 0, startX, startY, endX, endY,
                    startColor, endColor, maxTextureWidth);
        }
        final BitmapShader shader = new BitmapShader(bitmap,
                Shader.TileMode.CLAMP, Shader.TileMode.REPEAT);
        // 纹理横向 1 texel 对应 1 像素渐变（宽度补为 2 的幂后仅绘制前 gradientPixelLength 列），
        // 纵向每 4 行重复，对应 4x4 Bayer 矩阵；局部矩阵负责旋转到渐变方向。
        final float unitX = deltaX / (float) length;
        final float unitY = deltaY / (float) length;
        Matrix matrix = new Matrix();
        matrix.setValues(new float[]{
                unitX, -unitY, startX,
                unitY, unitX, startY,
                0f, 0f, 1f
        });
        shader.setLocalMatrix(matrix);
        return new SolidDitherTexture(shader, textureWidth, startX, startY, endX, endY,
                startColor, endColor, maxTextureWidth);
    }

    /**
     * 生成 4 行抖动纹理像素：在预乘 alpha 空间线性插值，抖动预乘 RGB，alpha 保持线性插值，
     * 以与原生 LinearGradient 的混合结果保持一致并避免半透明渐变偏暗。
     */
    private static int[] createDitherPixels(int startColor, int endColor, int width,
                                            int gradientPixelLength, float gradientLength) {
        final int startAlpha = (startColor >>> 24) & 0xFF;
        final int endAlpha = (endColor >>> 24) & 0xFF;
        final float startRed = ((startColor >> 16) & 0xFF) * startAlpha / 255f;
        final float startGreen = ((startColor >> 8) & 0xFF) * startAlpha / 255f;
        final float startBlue = (startColor & 0xFF) * startAlpha / 255f;
        final float endRed = ((endColor >> 16) & 0xFF) * endAlpha / 255f;
        final float endGreen = ((endColor >> 8) & 0xFF) * endAlpha / 255f;
        final float endBlue = (endColor & 0xFF) * endAlpha / 255f;

        final int[] pixels = new int[width * DITHER_TEXTURE_HEIGHT];
        for (int x = 0; x < width; x++) {
            // 每列中心对应渐变像素位置 (x + 0.5) / 渐变像素长度；补齐尾部使用终点颜色。
            final float position = x < gradientPixelLength ?
                    (float) Math.min(1.0, (x + 0.5) / gradientLength) : 1f;
            final int alpha = Math.round(startAlpha + (endAlpha - startAlpha) * position);
            final float red = startRed + (endRed - startRed) * position;
            final float green = startGreen + (endGreen - startGreen) * position;
            final float blue = startBlue + (endBlue - startBlue) * position;
            for (int y = 0; y < DITHER_TEXTURE_HEIGHT; y++) {
                final float threshold = (BAYER_MATRIX[y][x & 3] + 0.5f) / 16f;
                final int ditheredRed = ditherPremultipliedComponent(red, alpha, threshold);
                final int ditheredGreen = ditherPremultipliedComponent(green, alpha, threshold);
                final int ditheredBlue = ditherPremultipliedComponent(blue, alpha, threshold);
                pixels[y * width + x] = Color.argb(alpha,
                        unpremultiplyComponent(ditheredRed, alpha),
                        unpremultiplyComponent(ditheredGreen, alpha),
                        unpremultiplyComponent(ditheredBlue, alpha));
            }
        }
        return pixels;
    }

    /** 返回不小于指定值的最小 2 的幂，用于满足旧版 GLES2 纹理对 2 的幂尺寸的要求。 */
    private static int nextPowerOfTwo(int value) {
        if (value <= 1) {
            return 1;
        }
        // 调用方已拦截超过 MAX_DITHER_TEXTURE_WIDTH 的长度，不会发生位移溢出。
        return 1 << (32 - Integer.numberOfLeadingZeros(value - 1));
    }

    /** 对预乘颜色分量做有序抖动，结果限制在 [0, alpha] 内，避免预乘值越界。 */
    private static int ditherPremultipliedComponent(float premultiplied, int alpha, float threshold) {
        int value = (int) Math.floor(premultiplied + threshold);
        if (value < 0) {
            return 0;
        }
        return Math.min(value, alpha);
    }

    /** 将抖动后的预乘分量还原为非预乘颜色，供 Bitmap 预乘存储和 Shader 采样使用。 */
    private static int unpremultiplyComponent(int premultiplied, int alpha) {
        if (alpha == 0 || premultiplied <= 0) {
            return 0;
        }
        return Math.min(255, (premultiplied * 255 + alpha / 2) / alpha);
    }

    /** 判断浮点数是否为 NaN 或无穷大，避免异常坐标导致纹理尺寸计算失败。 */
    private static boolean isNotFinite(float value) {
        return Float.isNaN(value) || Float.isInfinite(value);
    }

    /**
     * 填充渐变抖动纹理及其生成参数缓存。
     * 只有渐变起止坐标、两端颜色或所需纹理宽度变化时才重建纹理，避免阴影、描边等无关属性更新触发 Bitmap 分配。
     */
    private static final class SolidDitherTexture {

        @Nullable
        final Shader shader;
        final int textureWidth;
        final float startX;
        final float startY;
        final float endX;
        final float endY;
        final int startColor;
        final int endColor;
        final int maxTextureWidth;

        SolidDitherTexture(@Nullable Shader shader, int textureWidth, float startX, float startY,
                           float endX, float endY, int startColor, int endColor,
                           int maxTextureWidth) {
            this.shader = shader;
            this.textureWidth = textureWidth;
            this.startX = startX;
            this.startY = startY;
            this.endX = endX;
            this.endY = endY;
            this.startColor = startColor;
            this.endColor = endColor;
            this.maxTextureWidth = maxTextureWidth;
        }

        boolean matches(float startX, float startY, float endX, float endY,
                        int startColor, int endColor, int maxTextureWidth) {
            if (this.startColor != startColor || this.endColor != endColor
                    || Float.floatToIntBits(this.startX) != Float.floatToIntBits(startX)
                    || Float.floatToIntBits(this.startY) != Float.floatToIntBits(startY)
                    || Float.floatToIntBits(this.endX) != Float.floatToIntBits(endX)
                    || Float.floatToIntBits(this.endY) != Float.floatToIntBits(endY)) {
                return false;
            }
            if (shader != null) {
                // 已生成的纹理只要不超过当前 Canvas 上限即可复用，避免不同 Canvas 交替时反复重建。
                return textureWidth <= maxTextureWidth;
            }
            // 失败缓存仅在 Canvas 上限变化时重试，避免几何非法或 OOM 时每帧重复分配。
            return this.maxTextureWidth == maxTextureWidth;
        }
    }

    @Override
    public int getIntrinsicWidth() {
        return mShapeState.width;
    }

    @Override
    public int getIntrinsicHeight() {
        return mShapeState.height;
    }

    @Override
    public ConstantState getConstantState() {
        mShapeState.changingConfigurations = getChangingConfigurations();
        return mShapeState;
    }

    @NonNull
    @Override
    public Drawable mutate() {
        if (!mMutated && super.mutate() == this) {
            mShapeState = new ShapeState(mShapeState);
            initializeWithState(mShapeState);
            mMutated = true;
        }
        return this;
    }

    private void initializeWithState(ShapeState state) {
        if (state.hasSolidColor) {
            mSolidPaint.setColor(state.solidColor);
        } else if (state.solidColors == null) {
            // If we don't have a solid color and we don't have a gradient,
            // the app is stroking the shape, set the color to the default
            // value of state.solidColor
            mSolidPaint.setColor(0);
        } else {
            // Otherwise, make sure the fill alpha is maxed out.
            mSolidPaint.setColor(Color.BLACK);
        }
        mPadding = state.padding;
        if (state.strokeSize >= 0) {
            if (state.hasStrokeColor) {
                setStrokeColor(state.strokeColor);
            } else {
                setStrokeColor(state.strokeColors);
            }
            setStrokeSize(state.strokeSize);
            setStrokeDashSize(state.strokeDashSize);
            setStrokeDashGap(state.strokeDashGap);
        }
    }

    /** 校验 Android LinearGradient 所要求的停靠位置。 */
    private static boolean isGradientPositionsValid(int[] colors, float[] positions) {
        if (colors == null || colors.length < 2 || positions == null || colors.length != positions.length) {
            return false;
        }
        return isGradientPositionsRangeValid(positions);
    }

    /** 校验停靠位置本身，允许在颜色尚未设置时暂存。 */
    private static boolean isGradientPositionsRangeValid(float[] positions) {
        if (positions == null || positions.length == 0) {
            return false;
        }
        float previous = -1f;
        for (float position : positions) {
            if (Float.isNaN(position) || Float.isInfinite(position) || position < 0f || position > 1f || position < previous) {
                return false;
            }
            previous = position;
        }
        return true;
    }
}
