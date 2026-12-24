package io.github.hyperos.lefticons;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RecordingCanvas;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.AnimationDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewGroupOverlay;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

import io.github.hyperos.lefticons.ReflectHook.HookParam;
import io.github.hyperos.lefticons.ReflectHook.MethodHook;
import io.github.libxposed.api.XposedInterface;

/**
 * HyperOS 4 (SystemUI Compose / Dagger) left-side status bar icons hook.
 *
 * Implements:
 * 1. Dedicated HORIZONTAL MiuiStatusIconContainer (WRAP_CONTENT x MATCH_PARENT, setNeedLimitIcon=false,
 *    pre-populated mBlockList + ignoredSlots + findOrInsertSlot guard) so 2+ simultaneous icons
 *    display cleanly side-by-side.
 * 2. Native Super Island avoidance via RealContainerIslandMonitor.updateContainerSize mirror math
 *    without mutating right-side statusContainerSpace.
 * 3. Native Folme appear/disappear/move/island animations via animatorController + updateLayoutFrom(0),
 *    inverted-direction correctTranslationX fix, and batteryChanged=true on bounds-changed onLayout.
 * 4. Uniform clock-matched optical spacing (~4.0 dp / ~13 px inner, ~15 px visual) via
 *    OpticalTrimDrawable deferred safely outside measure/layout (main-thread, re-entrancy &
 *    blocked-slot guarded, zero padding-resolution recursion) with cached reflection handles
 *    and O(1) fast rejection.
 * 5. Optional roaming (R) split-out from MiuiCellularIconVM (getMobileRoamVisible /
 *    getSmallRoamVisible) into a sibling leftRoamingIcon view tinted via DarkIconDispatcher.
 */
public final class LeftIconsHook {

    private static final String LEFT_ICONS_TAG = "leftIconsContainer";
    private static final String LEFT_ROAMING_TAG = "leftRoamingIcon";

    /** Configurable left icon & clock-to-first-icon spacing stored in tenths of dp. */
    private static volatile int leftIconGapX10 = Prefs.DEFAULT_LEFT_ICON_GAP_X10;
    private static volatile int clockIconGapX10 = Prefs.DEFAULT_CLOCK_ICON_GAP_X10;
    private static volatile int leftIconOffsetYX10 = Prefs.DEFAULT_LEFT_ICON_OFFSET_Y_X10;
    /** Horizontal anti-aliasing guard retained on each side when optically trimming a Drawable. */
    private static final int TRIM_GUARD_PX = 1;
    /** Alpha threshold (0..255) for detecting visible glyph pixels inside an icon drawable. */
    private static final int OPTICAL_ALPHA_THRESHOLD = 24;
    /** Maximum cache entries for measured optical bounds: {trimLeft, tightW}. */
    private static final int OPTICAL_CACHE_LIMIT = 64;
    /** Maximum main-Looper re-posts when waiting for an active layout pass to finish. */
    private static final int MAX_LAYOUT_DEFERRALS = 8;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ConcurrentHashMap<String, int[]> OPTICAL_CACHE = new ConcurrentHashMap<String, int[]>();
    private static final Map<Drawable, Boolean> CHECKED_NO_TRIM = Collections.synchronizedMap(new WeakHashMap<Drawable, Boolean>());
    private static final Set<String> LOGGED_TRIM_KEYS = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<View> PENDING_NORMALIZE = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<View, Boolean>()));
    private static final Set<View> PENDING_SETUP = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<View, Boolean>()));
    private static final Set<LinearLayout> TRACKED_LEFT_CONTAINERS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<LinearLayout, Boolean>()));
    private static final Map<View, Integer> STATUS_BAR_GEN = Collections.synchronizedMap(new WeakHashMap<View, Integer>());
    private static final AtomicInteger NEXT_SETUP_GEN = new AtomicInteger(1);
    private static final ThreadLocal<Boolean> IS_NORMALIZING = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> IS_SETTING_UP = new ThreadLocal<Boolean>();

    private static volatile Field cachedIconSpacingField;
    private static volatile Field cachedBatteryChangedField;
    private static volatile Class<?> cachedStatusBarIconViewCls;
    private static volatile Field cachedIconViewBlockedField;
    private static volatile Method cachedIsIconBlockedMethod;
    private static volatile SharedPreferences cachedRemotePrefs;
    private static volatile Map<View, LeftIconsHolder> cachedHolderMap;
    private static volatile int lastLoggedGapX10 = Integer.MIN_VALUE;

    /** Cached resource ID for status_bar_island_padding (-1 = unresolved, 0 = missing). */
    private static volatile int islandPadResId = -1;
    private static final Object BLOCK_LIST_LOCK = new Object();
    private static final AtomicReference<ArrayList<String>> RIGHT_BLOCK_LIST_REF =
            new AtomicReference<ArrayList<String>>();
    private static boolean keyguardSnapshotTaken = false;

    private static boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    private static boolean isInLayoutHierarchy(View view) {
        View cur = view;
        while (cur != null) {
            if (cur.isInLayout()) {
                return true;
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    private static void postOutsideLayout(final View anchor, final Runnable action, final int retriesLeft) {
        postOutsideLayout(anchor, action, null, retriesLeft);
    }

    private static void postOutsideLayout(
            final View anchor,
            final Runnable action,
            final Runnable onDrop,
            final int retriesLeft
    ) {
        final WeakReference<View> ref = anchor != null ? new WeakReference<View>(anchor) : null;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                View v = ref != null ? ref.get() : null;
                if (ref != null && v == null) {
                    if (onDrop != null) onDrop.run();
                    return;
                }
                if (v != null && isInLayoutHierarchy(v)) {
                    if (retriesLeft > 0) {
                        postOutsideLayout(v, action, onDrop, retriesLeft - 1);
                    } else {
                        ReflectHook.logI("[exec] skipped deferred UI action: view stayed in layout");
                        if (onDrop != null) onDrop.run();
                    }
                    return;
                }
                try {
                    action.run();
                } catch (Throwable t) {
                    ReflectHook.logE("[exec] deferred UI action failed", t);
                }
            }
        });
    }

    private static boolean isSameOrDescendant(View ancestor, View target) {
        if (ancestor == null || target == null) return false;
        View cur = target;
        while (cur != null) {
            if (cur == ancestor) return true;
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        return false;
    }

    private static boolean sameSlotSet(List<String> a, List<String> b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.size() == 0 && b.size() == 0) return true;
        return new HashSet<String>(a).equals(new HashSet<String>(b));
    }

    /**
     * DrawableWrapper that reports optically trimmed intrinsic width while drawing the underlying
     * icon shifted by -trimLeft inside non-negative inner bounds (0, 0, scaledOrigW, bh).
     */
    private static final class OpticalTrimDrawable extends DrawableWrapper {
        private final int origW;
        private final int origH;
        private final int trimLeft;
        private final int tightW;
        private int drawDx;
        private int drawDy;

        OpticalTrimDrawable(Drawable dr, int origW, int origH, int trimLeft, int tightW) {
            super(dr);
            this.origW = origW;
            this.origH = origH;
            this.trimLeft = trimLeft;
            this.tightW = tightW;
            this.drawDx = -trimLeft;
            this.drawDy = 0;
            dr.setBounds(0, 0, Math.max(1, origW), Math.max(1, origH));
        }

        @Override
        public int getIntrinsicWidth() {
            return tightW;
        }

        @Override
        public int getIntrinsicHeight() {
            return origH;
        }

        @Override
        protected void onBoundsChange(Rect bounds) {
            int bw = Math.max(1, bounds.width());
            int bh = Math.max(1, bounds.height());
            float sx = (tightW > 0) ? ((float) bw / (float) tightW) : 1f;
            int scaledOrigW = Math.max(bw, Math.round(origW * sx));
            Drawable inner = getDrawable();
            if (inner != null) {
                inner.setBounds(0, 0, scaledOrigW, bh);
            }
            drawDx = bounds.left - Math.round(trimLeft * sx);
            drawDy = bounds.top;
        }

        @Override
        public void draw(Canvas canvas) {
            Drawable inner = getDrawable();
            if (inner == null) return;
            int save = canvas.save();
            try {
                if (drawDx != 0 || drawDy != 0) {
                    canvas.translate(drawDx, drawDy);
                }
                inner.draw(canvas);
            } finally {
                canvas.restoreToCount(save);
            }
        }
    }

    private static boolean isLeftContainer(View v) {
        return v != null && v.getTag() == LEFT_ICONS_TAG;
    }

    /**
     * Experimental-geometry-off switch (default false = full experimental mode, v1.0.0 behavior).
     * Only gates the island width-mirror hook and the translationX/onLayout fixes (sections 5/6).
     * Controller wiring (animator/island/limit) is ALWAYS applied: field-tested on Xiaomi 15 /
     * HyperOS 4.0.4.0, skipping it removes native appear/disappear animations.
     */
    private static volatile boolean nativeCompat = false;

    /** One-time runtime structure dump of the real MiuiStatusIconContainer class. */
    private static volatile boolean classDumped = false;

    private static final class LeftIconsHolder {
        final LinearLayout iconContainer;
        final Object darkIconManager;
        final Object iconController;
        final Object injector;
        final Object animatorController;
        volatile ImageView roamingView;
        volatile Object darkDispatcher;
        volatile Object darkReceiver;
        volatile boolean endSideHidden;
        volatile boolean roamingHiddenByIsland;
        volatile boolean lastIslandShowing;
        volatile Rect lastIslandRect;
        volatile int lastIslandPad;
        volatile int lastIslandTx;

        LeftIconsHolder(LinearLayout iconContainer, Object darkIconManager, Object iconController, Object injector, Object animatorController) {
            this.iconContainer = iconContainer;
            this.darkIconManager = darkIconManager;
            this.iconController = iconController;
            this.injector = injector;
            this.animatorController = animatorController;
        }
    }

    /**
     * Font-independent iOS-style roaming badge (SF Symbols r.square.fill aesthetic): a solid
     * rounded-square badge with a transparent bold geometric "R" knocked out via Path.Op.DIFFERENCE
     * so hardware-accelerated rendering and DarkIconDispatcher SRC_IN tinting both stay razor-sharp.
     */
    private static final class RoamingGlyphDrawable extends Drawable {
        private static final float BBOX_ORIGIN = 0.5f;
        private static final float BBOX_SIZE = 23.0f;
        private static final float CORNER_R = 5.6f;

        private final int intrinsicW;
        private final int intrinsicH;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path badgePath = new Path();
        private final Path drawPath = new Path();
        private final android.graphics.Matrix drawMatrix = new android.graphics.Matrix();

        RoamingGlyphDrawable(int intrinsicW, int intrinsicH) {
            this.intrinsicW = Math.max(4, intrinsicW);
            this.intrinsicH = Math.max(4, intrinsicH);
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.FILL);

            // Outer iOS rounded-square badge [0.5 .. 23.5]
            badgePath.addRoundRect(
                    BBOX_ORIGIN, BBOX_ORIGIN,
                    BBOX_ORIGIN + BBOX_SIZE, BBOX_ORIGIN + BBOX_SIZE,
                    CORNER_R, CORNER_R, Path.Direction.CW);

            // Inner SF-Pro-inspired bold uppercase "R"
            float sl = 7.0f;
            float sv = 2.65f;
            float t = 5.5f;
            float b = 18.5f;
            float sh = 2.35f;
            float cy = 9.45f;
            float orad = 3.95f;
            float irad = orad - sh;
            float cx = 12.95f;

            Path rPath = new Path();
            Path tmp = new Path();

            rPath.addRect(sl, t, sl + sv, b, Path.Direction.CW);

            tmp.addRect(sl, t, cx, t + sh, Path.Direction.CW);
            rPath.op(tmp, Path.Op.UNION);

            tmp.reset();
            tmp.addRect(sl, cy + orad - sh, cx, cy + orad, Path.Direction.CW);
            rPath.op(tmp, Path.Op.UNION);

            tmp.reset();
            tmp.addOval(cx - orad, cy - orad, cx + orad, cy + orad, Path.Direction.CW);
            rPath.op(tmp, Path.Op.UNION);

            // Cut out the inner counter of the R bowl
            Path hole = new Path();
            hole.addRect(sl + sv, t + sh, cx, cy + orad - sh, Path.Direction.CW);
            tmp.reset();
            tmp.addOval(cx - irad, cy - irad, cx + irad, cy + irad, Path.Direction.CW);
            hole.op(tmp, Path.Op.UNION);
            rPath.op(hole, Path.Op.DIFFERENCE);

            // Diagonal right leg
            tmp.reset();
            tmp.moveTo(11.15f, 12.4f);
            tmp.lineTo(13.85f, 12.4f);
            tmp.lineTo(17.3f, 18.5f);
            tmp.lineTo(14.3f, 18.5f);
            tmp.close();
            rPath.op(tmp, Path.Op.UNION);

            badgePath.op(rPath, Path.Op.DIFFERENCE);
        }

        @Override
        public int getIntrinsicWidth() {
            return intrinsicW;
        }

        @Override
        public int getIntrinsicHeight() {
            return intrinsicH;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            int bw = b.width();
            int bh = b.height();
            if (bw <= TRIM_GUARD_PX * 2 || bh <= 2) return;
            float availW = Math.max(1f, bw - TRIM_GUARD_PX * 2f);
            float scale = Math.min(availW / BBOX_SIZE, (float) bh / BBOX_SIZE);
            float drawSize = BBOX_SIZE * scale;
            float dx = b.left + (bw - drawSize) * 0.5f - BBOX_ORIGIN * scale;
            float dy = b.top + (bh - drawSize) * 0.5f - BBOX_ORIGIN * scale;

            drawMatrix.reset();
            drawMatrix.setScale(scale, scale);
            drawMatrix.postTranslate(dx, dy);
            drawPath.set(badgePath);
            drawPath.transform(drawMatrix);
            canvas.drawPath(drawPath, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * Splits HyperOS 4's embedded roaming (R) indicator out of MiuiCellularIconVM
     * (getMobileRoamVisible / getSmallRoamVisible) and mirrors active roaming state into
     * a sibling leftRoamingIcon ImageView inside leftContainer.
     */
    private static final class RoamingLeftController {
        private static final String VM_CLASS =
                "com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MiuiCellularIconVM";
        private static final String ICONS_VM_CLASS =
                "com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MobileIconsViewModel";
        private static final String ADAPTER_CLASS =
                "com.android.systemui.statusbar.pipeline.mobile.ui.MobileUiAdapter";
        private static final String JAVA_ADAPTER_CLASS =
                "com.android.systemui.util.kotlin.JavaAdapter";
        private static final String JAVA_ADAPTER_KT_CLASS =
                "com.android.systemui.util.kotlin.JavaAdapterKt";

        private final ClassLoader cl;
        private final Map<View, LeftIconsHolder> holderMap;
        private final Class<?> statusBarIconViewCls;
        private final Field fIconViewBlocked;
        private final Method mIsIconBlocked;

        private final Map<Object, Object> origMobileRoamFlows =
                Collections.synchronizedMap(new WeakHashMap<Object, Object>());
        private final Map<Object, Object> origSmallRoamFlows =
                Collections.synchronizedMap(new WeakHashMap<Object, Object>());
        private final HashMap<Integer, RoamSubState> subStates = new HashMap<Integer, RoamSubState>();

        private volatile Object falseFlow;
        private volatile boolean roamingActive = false;
        private volatile boolean loggedTypeMismatch = false;
        private volatile boolean loggedFirstEmit = false;
        private Method cachedCollectMethod;
        private Method cachedExtGetTint;
        private boolean extTintLookupDone = false;
        private Object subIdsJob;

        private static final class RoamSubState {
            final int gen;
            boolean hasVmFlow;
            boolean mobileRoam;
            boolean smallRoam;
            boolean fallbackRoam;
            final ArrayList<Object> jobs = new ArrayList<Object>();

            RoamSubState(int gen) {
                this.gen = gen;
            }

            boolean isRoaming() {
                return hasVmFlow ? (mobileRoam || smallRoam) : fallbackRoam;
            }
        }

        private final AtomicInteger nextSubGen = new AtomicInteger(1);

        RoamingLeftController(
                ClassLoader cl,
                Map<View, LeftIconsHolder> holderMap,
                Class<?> statusBarIconViewCls,
                Field fIconViewBlocked,
                Method mIsIconBlocked
        ) {
            this.cl = cl;
            this.holderMap = holderMap;
            this.statusBarIconViewCls = statusBarIconViewCls;
            this.fIconViewBlocked = fIconViewBlocked;
            this.mIsIconBlocked = mIsIconBlocked;
        }

        void install() {
            falseFlow = createHostFalseFlow(cl);
            if (falseFlow == null) {
                ReflectHook.logE("[roam] failed to create host false StateFlow; right-side R will remain visible", null);
            } else {
                ReflectHook.logI("[roam] host falseFlow created: " + falseFlow.getClass().getName());
            }

            Class<?> vmCls = ReflectHook.findClassIfExists(VM_CLASS, cl);
            if (vmCls == null) {
                ReflectHook.logE("[roam] MiuiCellularIconVM not found", null);
            } else {
                boolean hookedMobile = hookRoamGetter(vmCls, "getMobileRoamVisible", origMobileRoamFlows);
                boolean hookedSmall = hookRoamGetter(vmCls, "getSmallRoamVisible", origSmallRoamFlows);
                ReflectHook.logI("[roam] hooked MiuiCellularIconVM getters: mobile=" + hookedMobile + " small=" + hookedSmall);
            }

            boolean hookedCreate = ReflectHook.hookAllMethodsSilently(ICONS_VM_CLASS, cl, "createViewModel", new MethodHook() {
                @Override
                protected void after(HookParam param) {
                    Object[] args = param.getArgs();
                    if (args == null || args.length != 1 || !(args[0] instanceof Number)) return;
                    final Object triple = param.getResult();
                    if (triple == null) return;
                    final int subId = ((Number) args[0]).intValue();
                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                registerSubscription(subId, triple);
                            } catch (Throwable t) {
                                ReflectHook.logE("[roam] registerSubscription failed subId=" + subId, t);
                            }
                        }
                    });
                }
            });
            boolean hookedAdapter = ReflectHook.hookMethodSilently(ADAPTER_CLASS, cl, "start", new MethodHook() {
                @Override
                protected void after(HookParam param) {
                    final Object adapter = param.getThisObject();
                    if (adapter == null) return;
                    MAIN_HANDLER.post(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                observeSubscriptionIds(adapter);
                            } catch (Throwable t) {
                                ReflectHook.logE("[roam] observeSubscriptionIds failed", t);
                            }
                        }
                    });
                }
            });
            ReflectHook.logI("[roam] hooked createViewModel=" + hookedCreate + " adapterStart=" + hookedAdapter);
        }

        private boolean hookRoamGetter(Class<?> vmCls, final String name, final Map<Object, Object> origMap) {
            return ReflectHook.hookMethodSilently(vmCls, name, new MethodHook() {
                @Override
                protected void after(HookParam param) {
                    Object target = param.getThisObject();
                    Object orig = param.getResult();
                    if (target == null || orig == null) return;
                    Object mask = falseFlow;
                    if (orig != mask) {
                        origMap.put(target, orig);
                    }
                    if (mask == null) return;
                    Method m = (Method) param.getMember();
                    if (m.getReturnType().isInstance(mask)) {
                        param.setResult(mask);
                    } else if (!loggedTypeMismatch) {
                        loggedTypeMismatch = true;
                        ReflectHook.logE("[roam] getter return type mismatch on " + name
                                + ": want=" + m.getReturnType().getName()
                                + " got=" + mask.getClass().getName(), null);
                    }
                }
            });
        }

        private static Object createHostFalseFlow(ClassLoader loader) {
            try {
                Class<?> stateFlowKt = ReflectHook.findClassIfExists("kotlinx.coroutines.flow.StateFlowKt", loader);
                if (stateFlowKt == null) return null;
                Method factory = ReflectHook.resolveMethod(stateFlowKt, "MutableStateFlow", Object.class);
                if (factory == null) return null;
                Object mutable = factory.invoke(null, Boolean.FALSE);
                if (mutable == null) return null;
                Class<?> readonlyCls = ReflectHook.findClassIfExists("kotlinx.coroutines.flow.ReadonlyStateFlow", loader);
                Class<?> stateFlowCls = ReflectHook.findClassIfExists("kotlinx.coroutines.flow.StateFlow", loader);
                if (readonlyCls != null && stateFlowCls != null) {
                    try {
                        Constructor<?> ctor = readonlyCls.getConstructor(stateFlowCls);
                        return ctor.newInstance(mutable);
                    } catch (Throwable ignored) {
                        return mutable;
                    }
                }
                return mutable;
            } catch (Throwable t) {
                ReflectHook.logE("[roam] createHostFalseFlow failed", t);
                return null;
            }
        }

        private void registerSubscription(final int subId, Object triple) {
            Object scope = ReflectHook.callMethodQuietly(triple, "getSecond");
            Object vmObj = ReflectHook.callMethodQuietly(triple, "getThird");
            if (scope == null || vmObj == null) {
                ReflectHook.logI("[roam] registerSubscription skipped subId=" + subId
                        + " scope=" + (scope != null) + " vm=" + (vmObj != null));
                return;
            }

            // Verified on HyperOS 4 MiuiSystemUI (17.03.260226.r):
            // MobileIconsViewModel.createViewModel(subId) returns Triple(MobileIconViewModel, ContextScope, MiuiMobileIconVMImpl).
            // Unwrap MiuiCellularIconVM via getCellProvider() so we read its raw unmasked Flow fields instead of
            // collecting MiuiMobileIconVMImpl's flatMapLatest (which calls our hooked getter and self-masks to false).
            Object cellularVm = ReflectHook.callMethodQuietly(vmObj, "getCellProvider");
            if (cellularVm == null) {
                cellularVm = vmObj;
            }

            Object mobileFlow = ReflectHook.getObjectFieldSilently(cellularVm, "mobileRoamVisible");
            if (mobileFlow == null) {
                mobileFlow = origMobileRoamFlows.get(cellularVm);
            }
            if (mobileFlow == null) {
                Object res = ReflectHook.callMethodQuietly(cellularVm, "getMobileRoamVisible");
                mobileFlow = origMobileRoamFlows.get(cellularVm);
                if (mobileFlow == null && res != null && res != falseFlow) {
                    mobileFlow = res;
                }
            }
            Object smallFlow = ReflectHook.getObjectFieldSilently(cellularVm, "smallRoamVisible");
            if (smallFlow == null) {
                smallFlow = origSmallRoamFlows.get(cellularVm);
            }
            if (smallFlow == null) {
                Object res = ReflectHook.callMethodQuietly(cellularVm, "getSmallRoamVisible");
                smallFlow = origSmallRoamFlows.get(cellularVm);
                if (smallFlow == null && res != null && res != falseFlow) {
                    smallFlow = res;
                }
            }
            Object isRoamingFlow = ReflectHook.getObjectFieldSilently(cellularVm, "isRoaming");

            RoamSubState prev = subStates.remove(subId);
            if (prev != null) {
                cancelJobs(prev.jobs);
            }
            final RoamSubState state = new RoamSubState(nextSubGen.getAndIncrement());
            subStates.put(subId, state);

            if (mobileFlow != null || smallFlow != null) {
                state.hasVmFlow = true;
                if (isRoamingFlow != null) {
                    boolean initRoam = readBooleanFlowValue(isRoamingFlow);
                    state.mobileRoam = initRoam;
                    state.smallRoam = initRoam;
                }
                if (mobileFlow != null) {
                    Object job = collectFlow(scope, mobileFlow, new Consumer<Object>() {
                        @Override
                        public void accept(final Object value) {
                            boolean b = extractBoolean(value);
                            if (!loggedFirstEmit) {
                                loggedFirstEmit = true;
                                ReflectHook.logI("[roam] first emit mobileRoam=" + value + " -> " + b);
                            }
                            updateSubFlag(subId, state, 0, b);
                        }
                    });
                    if (job != null) state.jobs.add(job);
                }
                if (smallFlow != null) {
                    Object job = collectFlow(scope, smallFlow, new Consumer<Object>() {
                        @Override
                        public void accept(final Object value) {
                            boolean b = extractBoolean(value);
                            if (!loggedFirstEmit) {
                                loggedFirstEmit = true;
                                ReflectHook.logI("[roam] first emit smallRoam=" + value + " -> " + b);
                            }
                            updateSubFlag(subId, state, 1, b);
                        }
                    });
                    if (job != null) state.jobs.add(job);
                }
            } else {
                Object fallbackFlow = isRoamingFlow;
                if (fallbackFlow == null) {
                    Object originInteractor = ReflectHook.callMethodQuietly(cellularVm, "getOriginIconInteractor");
                    fallbackFlow = originInteractor != null
                            ? ReflectHook.callMethodQuietly(originInteractor, "isRoaming")
                            : null;
                }
                if (fallbackFlow == null) {
                    ReflectHook.logI("[roam] no roaming flow found for subId=" + subId
                            + " cellular=" + cellularVm.getClass().getSimpleName());
                    recomputeAndSync();
                    return;
                }
                state.fallbackRoam = readBooleanFlowValue(fallbackFlow);
                Object job = collectFlow(scope, fallbackFlow, new Consumer<Object>() {
                    @Override
                    public void accept(final Object value) {
                        updateSubFlag(subId, state, 2, extractBoolean(value));
                    }
                });
                if (job != null) state.jobs.add(job);
            }
            ReflectHook.logI("[roam] bound subId=" + subId
                    + " vm=" + vmObj.getClass().getSimpleName()
                    + " cellular=" + cellularVm.getClass().getSimpleName()
                    + " mobileFlow=" + (mobileFlow != null)
                    + " smallFlow=" + (smallFlow != null)
                    + " isRoamingFlow=" + (isRoamingFlow != null)
                    + " initial=" + state.isRoaming()
                    + " jobs=" + state.jobs.size());
            recomputeAndSync();
        }

        private void observeSubscriptionIds(Object adapter) {
            Object scope = ReflectHook.getObjectFieldSilently(adapter, "scope");
            Object iconsObj = ReflectHook.getObjectFieldSilently(adapter, "mobileIconsViewModel");
            if (iconsObj != null && ReflectHook.getObjectFieldSilently(iconsObj, "subscriptionIdsFlow") == null) {
                Object unwrapped = ReflectHook.callMethodQuietly(iconsObj, "get");
                if (unwrapped != null) {
                    iconsObj = unwrapped;
                }
            }
            Object subIdsFlow = iconsObj != null ? ReflectHook.getObjectFieldSilently(iconsObj, "subscriptionIdsFlow") : null;
            if (scope == null || subIdsFlow == null) return;
            if (subIdsJob != null) {
                cancelJob(subIdsJob);
                subIdsJob = null;
            }
            subIdsJob = collectFlow(scope, subIdsFlow, new Consumer<Object>() {
                @Override
                public void accept(final Object value) {
                    if (!(value instanceof Collection)) return;
                    final HashSet<Integer> active = new HashSet<Integer>();
                    for (Object item : (Collection<?>) value) {
                        if (item instanceof Number) {
                            active.add(((Number) item).intValue());
                        }
                    }
                    Runnable prune = new Runnable() {
                        @Override
                        public void run() {
                            boolean removed = false;
                            Iterator<Map.Entry<Integer, RoamSubState>> it = subStates.entrySet().iterator();
                            while (it.hasNext()) {
                                Map.Entry<Integer, RoamSubState> e = it.next();
                                if (!active.contains(e.getKey())) {
                                    cancelJobs(e.getValue().jobs);
                                    it.remove();
                                    removed = true;
                                }
                            }
                            if (removed) {
                                recomputeAndSync();
                            }
                        }
                    };
                    if (isMainThread()) {
                        prune.run();
                    } else {
                        MAIN_HANDLER.post(prune);
                    }
                }
            });
        }

        private void updateSubFlag(final int subId, final RoamSubState expected, final int kind, final boolean value) {
            Runnable apply = new Runnable() {
                @Override
                public void run() {
                    RoamSubState cur = subStates.get(subId);
                    if (cur != expected || cur.gen != expected.gen) return;
                    boolean changed = false;
                    if (kind == 0 && cur.mobileRoam != value) {
                        cur.mobileRoam = value;
                        changed = true;
                    } else if (kind == 1 && cur.smallRoam != value) {
                        cur.smallRoam = value;
                        changed = true;
                    } else if (kind == 2 && cur.fallbackRoam != value) {
                        cur.fallbackRoam = value;
                        changed = true;
                    }
                    if (changed) {
                        recomputeAndSync();
                    }
                }
            };
            if (isMainThread()) {
                apply.run();
            } else {
                MAIN_HANDLER.post(apply);
            }
        }

        private void recomputeAndSync() {
            boolean any = false;
            for (RoamSubState s : subStates.values()) {
                if (s != null && s.isRoaming()) {
                    any = true;
                    break;
                }
            }
            if (roamingActive != any) {
                roamingActive = any;
                ReflectHook.logI("[roam] active -> " + any);
            }
            syncAllRoamingViews();
        }

        void syncAllRoamingViews() {
            final ArrayList<LeftIconsHolder> holders;
            synchronized (holderMap) {
                holders = new ArrayList<LeftIconsHolder>(holderMap.values());
            }
            for (LeftIconsHolder h : holders) {
                syncRoamingView(h);
            }
        }

        boolean isRoamingActive() {
            return roamingActive;
        }

        void syncRoamingView(final LeftIconsHolder holder) {
            syncRoamingView(holder, false);
        }

        void syncRoamingView(final LeftIconsHolder holder, final boolean animateIsland) {
            if (holder == null || holder.roamingView == null) return;
            final ImageView rv = holder.roamingView;
            Runnable apply = new Runnable() {
                @Override
                public void run() {
                    if (rv.getParent() == null) return;
                    int wantVis = (!roamingActive || holder.roamingHiddenByIsland)
                            ? View.GONE
                            : (holder.endSideHidden ? View.INVISIBLE : View.VISIBLE);
                    boolean useIslandAnim = animateIsland && roamingActive && !holder.endSideHidden;
                    if (useIslandAnim && wantVis == View.GONE && rv.getVisibility() == View.VISIBLE) {
                        boolean rtl = isSystemLayoutRtl(holder.iconContainer);
                        ViewGroup host = (rv.getParent() instanceof ViewGroup) ? (ViewGroup) rv.getParent() : null;
                        animateIslandHideView(rv, host, rtl);
                    } else if (useIslandAnim && wantVis == View.VISIBLE && rv.getVisibility() != View.VISIBLE) {
                        syncRoamingStartPadding(rv, holder.iconContainer);
                        boolean rtl = isSystemLayoutRtl(holder.iconContainer);
                        Drawable dr = rv.getDrawable();
                        int expectedW = (dr != null && dr.getIntrinsicWidth() > 0 ? dr.getIntrinsicWidth() : dpToPx(rv, 13))
                                + rv.getPaddingLeft() + rv.getPaddingRight();
                        animateIslandShowView(rv, expectedW, rtl);
                    } else {
                        cancelIslandViewAnim(rv);
                        if (rv.getVisibility() != wantVis) {
                            rv.setVisibility(wantVis);
                        }
                        if (wantVis == View.VISIBLE) {
                            syncRoamingStartPadding(rv, holder.iconContainer);
                        }
                    }
                }
            };
            if (!isMainThread() || isInLayoutHierarchy(rv) || isInLayoutHierarchy(holder.iconContainer)) {
                postOutsideLayout(rv, apply, MAX_LAYOUT_DEFERRALS);
            } else {
                apply.run();
            }
        }

        void syncRoamingStartPadding(ImageView rv, LinearLayout iconContainer) {
            if (rv == null || iconContainer == null) return;
            syncLeftGapMargins(iconContainer, rv, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
        }

        Object attachDarkReceiver(Object dispatcher, final ImageView roamingView) {
            if (dispatcher == null || roamingView == null) return null;
            try {
                Class<?> receiverCls = ReflectHook.findClassIfExists(
                        "com.android.systemui.plugins.DarkIconDispatcher$DarkReceiver", cl);
                if (receiverCls == null) return null;
                Object proxy = Proxy.newProxyInstance(
                        cl,
                        new Class<?>[]{receiverCls},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object p, Method method, Object[] args) {
                                String name = method.getName();
                                if ("equals".equals(name)) {
                                    return args != null && args.length == 1 && p == args[0];
                                }
                                if ("hashCode".equals(name)) {
                                    return System.identityHashCode(p);
                                }
                                if ("toString".equals(name)) {
                                    return "LeftRoamingDarkReceiver";
                                }
                                if ("onDarkChanged".equals(name) && args != null && args.length >= 3
                                        && args[2] instanceof Number) {
                                    Collection<?> areas = args[0] instanceof Collection ? (Collection<?>) args[0] : null;
                                    int baseTint = ((Number) args[2]).intValue();
                                    applyTint(roamingView, areas, baseTint);
                                } else if ("onDarkChangedWithContrast".equals(name) && args != null && args.length >= 2
                                        && args[1] instanceof Number) {
                                    Collection<?> areas = args[0] instanceof Collection ? (Collection<?>) args[0] : null;
                                    int baseTint = ((Number) args[1]).intValue();
                                    applyTint(roamingView, areas, baseTint);
                                }
                                return null;
                            }
                        }
                );
                Method addM = ReflectHook.resolveMethod(dispatcher.getClass(), "addDarkReceiver", receiverCls);
                if (addM != null) {
                    addM.invoke(dispatcher, proxy);
                    return proxy;
                }
            } catch (Throwable t) {
                ReflectHook.logE("[roam] attachDarkReceiver failed", t);
            }
            return null;
        }

        void detachDarkReceiver(Object dispatcher, Object receiver) {
            if (dispatcher == null || receiver == null) return;
            try {
                Class<?> receiverCls = ReflectHook.findClassIfExists(
                        "com.android.systemui.plugins.DarkIconDispatcher$DarkReceiver", cl);
                if (receiverCls == null) return;
                Method removeM = ReflectHook.resolveMethod(dispatcher.getClass(), "removeDarkReceiver", receiverCls);
                if (removeM != null) {
                    removeM.invoke(dispatcher, receiver);
                }
            } catch (Throwable ignored) {
            }
        }

        private void applyTint(final ImageView roamingView, final Collection<?> areas, final int baseTint) {
            Runnable apply = new Runnable() {
                @Override
                public void run() {
                    int tint = resolveTint(roamingView, areas, baseTint);
                    roamingView.setColorFilter(tint, PorterDuff.Mode.SRC_IN);
                }
            };
            if (isMainThread()) {
                apply.run();
            } else {
                MAIN_HANDLER.post(apply);
            }
        }

        private int resolveTint(View view, Collection<?> areas, int baseTint) {
            if (areas == null || view == null) return baseTint;
            if (!extTintLookupDone) {
                extTintLookupDone = true;
                Class<?> extCls = ReflectHook.findClassIfExists("com.android.systemui.statusbar.DarkIconDispatcherExt", cl);
                if (extCls != null) {
                    for (Method m : extCls.getMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (Modifier.isStatic(m.getModifiers())
                                && "getTint".equals(m.getName())
                                && pts.length == 3
                                && pts[1].isAssignableFrom(view.getClass())
                                && pts[2] == int.class) {
                            m.setAccessible(true);
                            cachedExtGetTint = m;
                            break;
                        }
                    }
                }
            }
            if (cachedExtGetTint != null) {
                try {
                    Object res = cachedExtGetTint.invoke(null, areas, view, baseTint);
                    if (res instanceof Number) {
                        return ((Number) res).intValue();
                    }
                } catch (Throwable ignored) {
                }
            }
            return baseTint;
        }

        private Object collectFlow(Object scope, Object flow, Consumer<Object> consumer) {
            Method m = resolveCollectMethod(scope, flow);
            if (m == null) return null;
            try {
                return m.invoke(null, scope, flow, consumer);
            } catch (Throwable t) {
                ReflectHook.logE("[roam] JavaAdapter.alwaysCollectFlow failed", t);
                return null;
            }
        }

        private Method resolveCollectMethod(Object scope, Object flow) {
            if (cachedCollectMethod != null) return cachedCollectMethod;
            String[][] candidates = new String[][]{
                    {JAVA_ADAPTER_CLASS, "alwaysCollectFlow"},
                    {JAVA_ADAPTER_KT_CLASS, "collectFlow"}
            };
            for (String[] cand : candidates) {
                Class<?> adapterCls = ReflectHook.findClassIfExists(cand[0], cl);
                if (adapterCls == null) continue;
                for (Method m : adapterCls.getMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (Modifier.isStatic(m.getModifiers())
                            && cand[1].equals(m.getName())
                            && pts.length == 3
                            && pts[0].isAssignableFrom(scope.getClass())
                            && pts[1].isAssignableFrom(flow.getClass())
                            && pts[2] == Consumer.class) {
                        m.setAccessible(true);
                        cachedCollectMethod = m;
                        return m;
                    }
                }
            }
            ReflectHook.logE("[roam] collectFlow(scope, flow, Consumer) not found for scope="
                    + scope.getClass().getName() + " flow=" + flow.getClass().getName(), null);
            return null;
        }

        private static boolean readBooleanFlowValue(Object flow) {
            return extractBoolean(ReflectHook.callMethodQuietly(flow, "getValue"));
        }

        private static boolean extractBoolean(Object value) {
            if (value instanceof Boolean) return (Boolean) value;
            if (value != null && "kotlin.Pair".equals(value.getClass().getName())) {
                Object first = ReflectHook.callMethodQuietly(value, "getFirst");
                if (first instanceof Boolean) return (Boolean) first;
            }
            return false;
        }

        private static void cancelJobs(List<Object> jobs) {
            for (Object job : jobs) {
                cancelJob(job);
            }
            jobs.clear();
        }

        private static void cancelJob(Object job) {
            if (job == null) return;
            try {
                for (Method m : job.getClass().getMethods()) {
                    if (!"cancel".equals(m.getName())) continue;
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 0) {
                        m.setAccessible(true);
                        m.invoke(job);
                        return;
                    } else if (pts.length == 1) {
                        m.setAccessible(true);
                        m.invoke(job, new Object[]{null});
                        return;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean hasVisibleLeftIcon(
            LinearLayout iconContainer,
            Class<?> statusBarIconViewCls,
            Field fIconViewBlocked,
            Method mIsIconBlocked
    ) {
        if (iconContainer == null) return false;
        int count = iconContainer.getChildCount();
        for (int i = 0; i < count; i++) {
            View ch = iconContainer.getChildAt(i);
            if (ch == null || ch.getVisibility() != View.VISIBLE) continue;
            if (statusBarIconViewCls != null && !statusBarIconViewCls.isInstance(ch)) continue;
            if (!isChildBlocked(ch, fIconViewBlocked, mIsIconBlocked)) {
                return true;
            }
        }
        return false;
    }

    private static volatile RoamingLeftController activeRoamingController;
    private static volatile boolean islandHideBig5g = true;
    private static volatile boolean hotspotHideOnIsland = true;

    private static final String HOTSPOT_SLOT = "hotspot";
    private static final int MAX_LOGGED_ISLAND_EVENTS = 64;
    private static volatile boolean hotspotIslandShowing = false;
    private static volatile boolean hotspotSystemVisible = false;
    private static volatile WeakReference<Object> hotspotIconControllerRef = null;
    private static volatile Method mSetIconVisibility = null;
    private static volatile Method mHolderIsVisible = null;
    private static volatile Method mHolderSetVisible = null;
    private static volatile Field fIconControllerIconList = null;
    private static volatile Method mIconListGetIconHolder = null;
    private static final ThreadLocal<Boolean> SUPPRESS_HOTSPOT_RECORD = new ThreadLocal<Boolean>();
    private static final Set<String> ACTIVE_HOTSPOT_ISLANDS = Collections.synchronizedSet(new HashSet<String>());
    private static final Set<String> LOGGED_ISLAND_EVENTS = Collections.synchronizedSet(new HashSet<String>());

    private static boolean isHotspotIslandKey(String key) {
        if (key == null || key.isEmpty()) return false;
        String k = key.toLowerCase(Locale.ROOT);
        return k.contains("hotspot")
                || k.contains("softap")
                || k.contains("tether")
                || k.contains("wifi_ap")
                || k.contains("wifiap")
                || k.contains("wlan_ap");
    }

    private static Object resolveHotspotIconController(AtomicReferenceArray<Object> diRefs) {
        WeakReference<Object> ref = hotspotIconControllerRef;
        Object ctrl = ref != null ? ref.get() : null;
        if (ctrl != null) return ctrl;
        if (diRefs != null) {
            ctrl = diRefs.get(0);
            if (ctrl != null) {
                hotspotIconControllerRef = new WeakReference<Object>(ctrl);
                return ctrl;
            }
        }
        return null;
    }

    private static Boolean readHotspotHolderVisible(Object iconController) {
        if (iconController == null) return null;
        try {
            Field fList = fIconControllerIconList;
            if (fList == null) {
                fList = ReflectHook.resolveField(iconController.getClass(), "mStatusBarIconList");
                fIconControllerIconList = fList;
            }
            if (fList == null) return null;
            Object iconList = fList.get(iconController);
            if (iconList == null) return null;
            Method mGet = mIconListGetIconHolder;
            if (mGet == null) {
                mGet = ReflectHook.resolveMethod(iconList.getClass(), "getIconHolder", int.class, String.class);
                mIconListGetIconHolder = mGet;
            }
            if (mGet == null) return null;
            Object holder = mGet.invoke(iconList, 0, HOTSPOT_SLOT);
            if (holder == null) return null;
            Method mVis = mHolderIsVisible;
            if (mVis == null) {
                mVis = ReflectHook.resolveMethod(holder.getClass(), "isVisible");
                mHolderIsVisible = mVis;
            }
            if (mVis == null) return null;
            Object res = mVis.invoke(holder);
            return (res instanceof Boolean) ? (Boolean) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void applyHotspotIconVisibility(final boolean show, final AtomicReferenceArray<Object> diRefs) {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (hotspotIslandShowing != !show) return;
                Object ctrl = resolveHotspotIconController(diRefs);
                if (ctrl == null) return;
                if (!show) {
                    // Snapshot current visibility in case hotspot turned on before our hook observed it.
                    Boolean cur = readHotspotHolderVisible(ctrl);
                    if (Boolean.TRUE.equals(cur)) {
                        hotspotSystemVisible = true;
                    }
                } else if (!hotspotSystemVisible) {
                    return;
                }
                try {
                    Method mSetVis = mSetIconVisibility;
                    if (mSetVis == null) {
                        mSetVis = ReflectHook.resolveMethod(ctrl.getClass(), "setIconVisibility", String.class, boolean.class);
                        mSetIconVisibility = mSetVis;
                    }
                    if (mSetVis == null) return;
                    SUPPRESS_HOTSPOT_RECORD.set(Boolean.TRUE);
                    try {
                        mSetVis.invoke(ctrl, HOTSPOT_SLOT, show);
                        ReflectHook.logI("[hotspotIsland] setIconVisibility(hotspot, " + show + ")"
                                + " sysVis=" + hotspotSystemVisible);
                    } finally {
                        SUPPRESS_HOTSPOT_RECORD.remove();
                    }
                } catch (Throwable t) {
                    ReflectHook.logE("[hotspotIsland] setIconVisibility failed show=" + show, t);
                }
            }
        };
        if (isMainThread()) {
            task.run();
        } else {
            new Handler(Looper.getMainLooper()).post(task);
        }
    }

    private static void handleIslandBundleChanged(Bundle bundle, AtomicReferenceArray<Object> diRefs) {
        if (!hotspotHideOnIsland || bundle == null) return;
        String action = bundle.getString("action_key");
        boolean isAdd = "action_back_add_island".equals(action);
        boolean isRemove = !isAdd && "action_back_remove_island".equals(action);
        if (!isAdd && !isRemove) return;

        String pkg = bundle.getString("extra_back_add_island_pkg");
        String key = bundle.getString("extra_back_add_island_key");
        int prop = 1;
        try {
            prop = bundle.getInt("extra_back_add_island_prop", 1);
        } catch (Throwable ignored) {
        }
        boolean matched = isHotspotIslandKey(key);
        String eventSig = (isAdd ? "A" : "R") + "|" + pkg + "|" + key + "|" + prop;
        if (LOGGED_ISLAND_EVENTS.size() < MAX_LOGGED_ISLAND_EVENTS && LOGGED_ISLAND_EVENTS.add(eventSig)) {
            ReflectHook.logI("[hotspotIsland] " + (isAdd ? "add" : "remove")
                    + " pkg=" + pkg + " key=" + key + " prop=" + prop + " matched=" + matched);
        }
        if (!matched) return;

        String token = (pkg != null ? pkg : "") + "|" + key;
        if (isAdd) {
            ACTIVE_HOTSPOT_ISLANDS.add(token);
        } else {
            ACTIVE_HOTSPOT_ISLANDS.remove(token);
        }
        boolean nowShowing = !ACTIVE_HOTSPOT_ISLANDS.isEmpty();
        if (nowShowing != hotspotIslandShowing) {
            hotspotIslandShowing = nowShowing;
            ReflectHook.logI("[hotspotIsland] state showing=" + nowShowing
                    + " active=" + ACTIVE_HOTSPOT_ISLANDS.size()
                    + " sysVis=" + hotspotSystemVisible);
            applyHotspotIconVisibility(!nowShowing, diRefs);
        }
    }

    private static volatile int idMobileGroup = -1;
    private static volatile int idMobileTypeSingle = -1;
    private static volatile int idMobileSignalContainer = -1;
    private static final Set<View> HIDDEN_BIG5G_VIEWS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<View, Boolean>()));
    private static final Map<View, Integer> HIDDEN_BIG5G_WIDTHS =
            Collections.synchronizedMap(new WeakHashMap<View, Integer>());
    private static final Map<View, ValueAnimator> ISLAND_VIEW_ANIMATORS =
            Collections.synchronizedMap(new WeakHashMap<View, ValueAnimator>());
    private static final Map<View, ValueAnimator> ISLAND_SLIDE_ANIMATORS =
            Collections.synchronizedMap(new WeakHashMap<View, ValueAnimator>());
    private static final PathInterpolator ISLAND_HIDE_INTERPOLATOR = new PathInterpolator(0.35f, 0f, 0.25f, 1f);
    private static final PathInterpolator ISLAND_SHOW_INTERPOLATOR = new PathInterpolator(0.22f, 0.88f, 0.32f, 1f);
    private static final PathInterpolator ISLAND_SLIDE_INTERPOLATOR = new PathInterpolator(0.22f, 0.9f, 0.32f, 1f);
    private static final long ISLAND_HIDE_DURATION_MS = 260L;
    private static final long ISLAND_SHOW_DURATION_MS = 260L;
    private static final long SIGNAL_HIDE_GLIDE_DELAY_MS = 105L;
    private static final long SIGNAL_GLIDE_DURATION_MS = 240L;
    private static final long BIG5G_RESTORE_DELAY_MS = 75L;
    private static final float ISLAND_MIN_SCALE = 0.6f;
    private static final float ISLAND_MAX_BLUR_DP = 5.5f;
    private static volatile boolean loggedBig5gOrderSkip = false;

    /**
     * Hardware-accelerated overlay drawable using a RenderNode + RenderEffect Gaussian blur so
     * exiting status bar icons dissolve with HyperOS-style blur + scale + fade while the real view
     * is already GONE (zero view-tree mutations and zero per-frame requestLayout).
     */
    private static final class IslandGhostDrawable extends Drawable {
        private final Bitmap bitmap;
        private final int baseLeft;
        private final int baseTop;
        private final int baseW;
        private final int baseH;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private RenderNode renderNode;
        private float curAlpha = 1f;
        private float curScale = 1f;
        private float curDx = 0f;

        IslandGhostDrawable(Bitmap bitmap, int baseLeft, int baseTop, int baseW, int baseH, int padPx) {
            this.bitmap = bitmap;
            this.baseLeft = baseLeft;
            this.baseTop = baseTop;
            this.baseW = baseW;
            this.baseH = baseH;
            setBounds(baseLeft - padPx, baseTop - padPx, baseLeft + baseW + padPx, baseTop + baseH + padPx);
            try {
                RenderNode node = new RenderNode("IslandGhost");
                int nodeW = baseW + padPx * 2;
                int nodeH = baseH + padPx * 2;
                node.setPosition(baseLeft - padPx, baseTop - padPx, baseLeft + baseW + padPx, baseTop + baseH + padPx);
                node.setPivotX(nodeW * 0.5f);
                node.setPivotY(nodeH * 0.5f);
                node.setClipToBounds(false);
                RecordingCanvas rc = node.beginRecording(nodeW, nodeH);
                try {
                    rc.drawBitmap(bitmap, padPx, padPx, paint);
                } finally {
                    node.endRecording();
                }
                this.renderNode = node;
            } catch (Throwable ignored) {
                this.renderNode = null;
            }
        }

        void update(float alpha, float scale, float dx, float blurPx) {
            this.curAlpha = alpha;
            this.curScale = scale;
            this.curDx = dx;
            RenderNode node = this.renderNode;
            if (node != null) {
                try {
                    node.setAlpha(Math.max(0f, Math.min(1f, alpha)));
                    node.setScaleX(scale);
                    node.setScaleY(scale);
                    node.setTranslationX(dx);
                    if (blurPx >= 0.4f) {
                        node.setRenderEffect(RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.DECAL));
                    } else {
                        node.setRenderEffect(null);
                    }
                } catch (Throwable ignored) {
                    this.renderNode = null;
                }
            }
            invalidateSelf();
        }

        void release() {
            RenderNode node = this.renderNode;
            this.renderNode = null;
            if (node != null) {
                try {
                    node.setRenderEffect(null);
                    node.discardDisplayList();
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        public void draw(Canvas canvas) {
            if (bitmap == null || bitmap.isRecycled() || curAlpha <= 0.005f) return;
            RenderNode node = this.renderNode;
            if (node != null && canvas.isHardwareAccelerated()) {
                try {
                    canvas.drawRenderNode(node);
                    return;
                } catch (Throwable ignored) {
                    this.renderNode = null;
                }
            }
            int save = canvas.save();
            try {
                paint.setAlpha(Math.max(0, Math.min(255, Math.round(curAlpha * 255f))));
                float cx = baseLeft + baseW * 0.5f + curDx;
                float cy = baseTop + baseH * 0.5f;
                canvas.translate(cx, cy);
                canvas.scale(curScale, curScale);
                canvas.drawBitmap(bitmap, -baseW * 0.5f, -baseH * 0.5f, paint);
            } finally {
                canvas.restoreToCount(save);
            }
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static Bitmap captureViewBitmap(View view) {
        if (view == null) return null;
        int w = view.getWidth();
        int h = view.getHeight();
        if (w <= 0 || h <= 0 || w > 256 || h > 256) return null;
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            view.draw(canvas);
            return bmp;
        } catch (Throwable ignored) {
            if (bmp != null) {
                bmp.recycle();
            }
            // Hardware-bitmap fallback for ImageView children.
            if (view instanceof ImageView) {
                Drawable dr = ((ImageView) view).getDrawable();
                Drawable leaf = dr;
                for (int d = 0; d < 4 && (leaf instanceof DrawableWrapper); d++) {
                    Drawable inner = ((DrawableWrapper) leaf).getDrawable();
                    if (inner == null || inner == leaf) break;
                    leaf = inner;
                }
                if (leaf instanceof BitmapDrawable) {
                    Bitmap src = ((BitmapDrawable) leaf).getBitmap();
                    if (src != null && !src.isRecycled()) {
                        Bitmap copy = null;
                        Bitmap out = null;
                        try {
                            copy = src.copy(Bitmap.Config.ARGB_8888, false);
                            if (copy != null) {
                                out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                                Canvas c = new Canvas(out);
                                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                                ColorFilter cf = ((ImageView) view).getColorFilter();
                                if (cf != null) p.setColorFilter(cf);
                                int pl = view.getPaddingLeft();
                                int pt = view.getPaddingTop();
                                int pr = view.getPaddingRight();
                                int pb = view.getPaddingBottom();
                                int availW = Math.max(1, w - pl - pr);
                                int availH = Math.max(1, h - pt - pb);
                                int dw = dr.getIntrinsicWidth() > 0 ? dr.getIntrinsicWidth() : copy.getWidth();
                                int dh = dr.getIntrinsicHeight() > 0 ? dr.getIntrinsicHeight() : copy.getHeight();
                                float scale = Math.min(1f, Math.min((float) availW / Math.max(1, dw),
                                        (float) availH / Math.max(1, dh)));
                                int rw = Math.max(1, Math.round(dw * scale));
                                int rh = Math.max(1, Math.round(dh * scale));
                                int dl = pl + (availW - rw) / 2;
                                int dt = pt + (availH - rh) / 2;
                                c.drawBitmap(copy, null, new Rect(dl, dt, dl + rw, dt + rh), p);
                                return out;
                            }
                        } catch (Throwable ignored2) {
                            if (out != null) out.recycle();
                        } finally {
                            if (copy != null) copy.recycle();
                        }
                    }
                }
            }
            return null;
        }
    }

    private static void cancelIslandViewAnim(View view) {
        if (view == null) return;
        ValueAnimator prev = ISLAND_VIEW_ANIMATORS.remove(view);
        if (prev != null) {
            try {
                prev.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void cancelIslandSlideAnim(View view) {
        if (view == null) return;
        ValueAnimator prev = ISLAND_SLIDE_ANIMATORS.remove(view);
        if (prev != null) {
            try {
                prev.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void resetIslandViewTransform(View view) {
        if (view == null) return;
        view.setAlpha(1f);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setTranslationX(0f);
        view.resetPivot();
        try {
            view.setRenderEffect(null);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Smoothly glides {@code signal} from its pre-layout visual window X to its new laid-out X
     * using a one-shot OnPreDrawListener so {@code signal} never teleports on top of an exiting
     * Big 5G blur ghost (and clears the slot before Big 5G blurs back in on restore).
     */
    private static void scheduleSignalGlide(final View signal, final long startDelayMs, final long durationMs) {
        if (signal == null || !signal.isAttachedToWindow()) return;
        int[] loc = new int[2];
        signal.getLocationInWindow(loc);
        final int oldVisualWinX = loc[0];

        cancelIslandSlideAnim(signal);
        signal.setTranslationX(0f);

        final ViewTreeObserver vto = signal.getViewTreeObserver();
        if (!vto.isAlive()) return;
        final boolean[] handled = new boolean[1];
        final ViewTreeObserver.OnPreDrawListener listener = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (handled[0]) return true;
                handled[0] = true;
                ViewTreeObserver curVto = signal.getViewTreeObserver();
                if (curVto.isAlive()) {
                    curVto.removeOnPreDrawListener(this);
                }
                if (!signal.isAttachedToWindow()) return true;

                int[] newLoc = new int[2];
                signal.getLocationInWindow(newLoc);
                final float startTx = oldVisualWinX - newLoc[0];
                if (Math.abs(startTx) < 1f) {
                    return true;
                }

                signal.setTranslationX(startTx);
                final ValueAnimator slide = ValueAnimator.ofFloat(startTx, 0f);
                slide.setStartDelay(startDelayMs);
                slide.setDuration(durationMs);
                slide.setInterpolator(ISLAND_SLIDE_INTERPOLATOR);
                slide.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                    @Override
                    public void onAnimationUpdate(ValueAnimator animation) {
                        if (!signal.isAttachedToWindow()) {
                            animation.cancel();
                            return;
                        }
                        signal.setTranslationX((Float) animation.getAnimatedValue());
                    }
                });
                slide.addListener(new AnimatorListenerAdapter() {
                    private void finish() {
                        signal.setTranslationX(0f);
                        synchronized (ISLAND_SLIDE_ANIMATORS) {
                            if (ISLAND_SLIDE_ANIMATORS.get(signal) == slide) {
                                ISLAND_SLIDE_ANIMATORS.remove(signal);
                            }
                        }
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                        finish();
                    }

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        finish();
                    }
                });
                ISLAND_SLIDE_ANIMATORS.put(signal, slide);
                slide.start();
                return true;
            }
        };
        vto.addOnPreDrawListener(listener);
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (handled[0]) return;
                handled[0] = true;
                ViewTreeObserver curVto = signal.getViewTreeObserver();
                if (curVto.isAlive()) {
                    curVto.removeOnPreDrawListener(listener);
                }
            }
        }, 80L);
    }

    /**
     * Immediately hides {@code view} (View.GONE so layout space is freed on the very next frame)
     * while playing a HyperOS-style GPU Gaussian blur + scale + fade exit ghost in
     * {@code overlayHost.getOverlay()}.
     * Must only be called on the main thread outside layout passes.
     */
    private static void animateIslandHideView(final View view, final ViewGroup overlayHost, final boolean tuckRight) {
        if (view == null) return;
        final float startAlpha = Math.max(0f, Math.min(1f, view.getAlpha()));
        final float startScale = Math.max(ISLAND_MIN_SCALE, Math.min(1f, view.getScaleX()));
        cancelIslandViewAnim(view);

        Bitmap captured = null;
        int relLeft = 0;
        int relTop = 0;
        if (overlayHost != null && overlayHost.isAttachedToWindow() && startAlpha > 0.02f) {
            int[] locV = new int[2];
            int[] locH = new int[2];
            view.getLocationInWindow(locV);
            overlayHost.getLocationInWindow(locH);
            relLeft = locV[0] - locH[0];
            relTop = locV[1] - locH[1];
            captured = captureViewBitmap(view);
        }

        resetIslandViewTransform(view);
        if (view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
        }

        if (captured == null || overlayHost == null || !overlayHost.isAttachedToWindow()) {
            if (captured != null) captured.recycle();
            return;
        }

        final Bitmap bmp = captured;
        final float maxBlurPx = dpToPxF(overlayHost, ISLAND_MAX_BLUR_DP);
        final int padPx = dpToPx(overlayHost, 14);
        final IslandGhostDrawable ghost = new IslandGhostDrawable(bmp, relLeft, relTop, bmp.getWidth(), bmp.getHeight(), padPx);
        ghost.update(startAlpha, startScale, 0f, 0f);
        final ViewGroupOverlay overlay = overlayHost.getOverlay();
        overlay.add(ghost);

        final float endDx = tuckRight ? dpToPxF(overlayHost, 4f) : -dpToPxF(overlayHost, 4f);
        final boolean[] cleaned = new boolean[1];
        final ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(ISLAND_HIDE_DURATION_MS);
        anim.setInterpolator(ISLAND_HIDE_INTERPOLATOR);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (!overlayHost.isAttachedToWindow()) {
                    animation.cancel();
                    return;
                }
                float t = (Float) animation.getAnimatedValue();
                float a = startAlpha * Math.max(0f, 1f - t);
                float sc = startScale + (ISLAND_MIN_SCALE - startScale) * t;
                float blur = maxBlurPx * t;
                ghost.update(a, sc, endDx * t, blur);
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private void cleanup() {
                if (cleaned[0]) return;
                cleaned[0] = true;
                try {
                    overlay.remove(ghost);
                } catch (Throwable ignored) {
                }
                ghost.release();
                if (!bmp.isRecycled()) {
                    bmp.recycle();
                }
                synchronized (ISLAND_VIEW_ANIMATORS) {
                    if (ISLAND_VIEW_ANIMATORS.get(view) == anim) {
                        ISLAND_VIEW_ANIMATORS.remove(view);
                    }
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                cleanup();
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                cleanup();
            }
        });
        ISLAND_VIEW_ANIMATORS.put(view, anim);
        anim.start();
    }

    private static void animateIslandShowView(final View view, int expectedW, final boolean fromRight) {
        animateIslandShowView(view, expectedW, fromRight, 0L);
    }

    /**
     * Restores {@code view} (View.VISIBLE) with a smooth HyperOS-style GPU Gaussian unblur + scale
     * + fade reveal, optionally staggered by {@code startDelayMs} so a sliding neighbor clears the
     * slot first.
     * Must only be called on the main thread outside layout passes.
     */
    private static void animateIslandShowView(final View view, int expectedW, final boolean fromRight, long startDelayMs) {
        if (view == null) return;
        cancelIslandViewAnim(view);

        int initW = view.getWidth() > 0 ? view.getWidth() : (expectedW > 0 ? expectedW : dpToPx(view, 14));
        int initH = view.getHeight() > 0
                ? view.getHeight()
                : (view.getParent() instanceof View ? ((View) view.getParent()).getHeight() : dpToPx(view, 16));
        final float startDx = fromRight ? dpToPxF(view, 3f) : -dpToPxF(view, 3f);
        final float maxBlurPx = dpToPxF(view, ISLAND_MAX_BLUR_DP);

        view.setPivotX(initW * 0.5f);
        view.setPivotY(initH * 0.5f);
        view.setAlpha(0f);
        view.setScaleX(ISLAND_MIN_SCALE);
        view.setScaleY(ISLAND_MIN_SCALE);
        view.setTranslationX(startDx);
        try {
            if (maxBlurPx >= 0.4f) {
                view.setRenderEffect(RenderEffect.createBlurEffect(maxBlurPx, maxBlurPx, Shader.TileMode.DECAL));
            }
        } catch (Throwable ignored) {
        }
        if (view.getVisibility() != View.VISIBLE) {
            view.setVisibility(View.VISIBLE);
        }

        final ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setStartDelay(startDelayMs);
        anim.setDuration(ISLAND_SHOW_DURATION_MS);
        anim.setInterpolator(ISLAND_SHOW_INTERPOLATOR);
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (!view.isAttachedToWindow() || view.getVisibility() != View.VISIBLE) {
                    animation.cancel();
                    return;
                }
                int cw = view.getWidth();
                int ch = view.getHeight();
                if (cw > 0) view.setPivotX(cw * 0.5f);
                if (ch > 0) view.setPivotY(ch * 0.5f);
                float t = (Float) animation.getAnimatedValue();
                view.setAlpha(t);
                float sc = ISLAND_MIN_SCALE + (1f - ISLAND_MIN_SCALE) * t;
                view.setScaleX(sc);
                view.setScaleY(sc);
                view.setTranslationX(startDx * (1f - t));
                float blur = maxBlurPx * (1f - t);
                try {
                    if (blur >= 0.4f) {
                        view.setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.DECAL));
                    } else {
                        view.setRenderEffect(null);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private void finish() {
                resetIslandViewTransform(view);
                synchronized (ISLAND_VIEW_ANIMATORS) {
                    if (ISLAND_VIEW_ANIMATORS.get(view) == anim) {
                        ISLAND_VIEW_ANIMATORS.remove(view);
                    }
                }
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                finish();
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                finish();
            }
        });
        ISLAND_VIEW_ANIMATORS.put(view, anim);
        anim.start();
    }

    private static void ensureMobileResIds(View view) {
        if (idMobileGroup != -1 && idMobileTypeSingle != -1 && idMobileSignalContainer != -1) return;
        try {
            Resources res = view.getResources();
            String pkg = view.getContext().getPackageName();
            if (idMobileGroup == -1) {
                idMobileGroup = res.getIdentifier("mobile_group", "id", pkg);
            }
            if (idMobileTypeSingle == -1) {
                idMobileTypeSingle = res.getIdentifier("mobile_type_single", "id", pkg);
            }
            if (idMobileSignalContainer == -1) {
                idMobileSignalContainer = res.getIdentifier("mobile_signal_container", "id", pkg);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Reverses Super Island avoidance priority between signal bars (mobile_signal_container)
     * and standalone Big 5G/4G (mobile_type_single) inside right-side ModernStatusBarMobileView:
     * when the island overlaps the signal bars and big 5G sits on the far side, hide big 5G first
     * with a GPU Gaussian blur exit while smoothly gliding signal into the vacated slot so the two
     * never overlap.
     * Mutates visibility only via postOutsideLayout to stay safe outside traversal passes.
     */
    private static void applyRightMobileIslandOrder(
            final LinearLayout rightContainer,
            Class<?> modernMobileViewCls,
            Method mGetInjector,
            Field fInjIslandShowing,
            Field fInjIslandInWidth
    ) {
        if (!islandHideBig5g || rightContainer == null || isLeftContainer(rightContainer)) return;
        if (modernMobileViewCls == null || mGetInjector == null) return;
        // Match MiuiStatusIconContainer.onLayout coordinate convention (outer container direction).
        final boolean rtl = rightContainer.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        int count = rightContainer.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = rightContainer.getChildAt(i);
            if (child == null || !modernMobileViewCls.isInstance(child)) continue;
            ensureMobileResIds(child);
            if (idMobileGroup <= 0 || idMobileTypeSingle <= 0 || idMobileSignalContainer <= 0) return;

            View group = child.findViewById(idMobileGroup);
            final View big5g = group != null ? group.findViewById(idMobileTypeSingle) : null;
            final View signal = group != null ? group.findViewById(idMobileSignalContainer) : null;
            if (group == null || big5g == null || signal == null) continue;

            boolean showing = false;
            int islandInWidth = -1;
            try {
                Object inj = mGetInjector.invoke(child);
                if (inj == null) continue;
                showing = fInjIslandShowing != null
                        ? fInjIslandShowing.getBoolean(inj)
                        : Boolean.TRUE.equals(ReflectHook.getObjectFieldSilently(inj, "islandShowing"));
                islandInWidth = fInjIslandInWidth != null
                        ? fInjIslandInWidth.getInt(inj)
                        : ReflectHook.getIntFieldSilently(inj, "islandInWidth", -1);
            } catch (Throwable ignored) {
                continue;
            }

            boolean hiddenByUs = HIDDEN_BIG5G_VIEWS.contains(big5g);
            if (!showing) {
                if (hiddenByUs && HIDDEN_BIG5G_VIEWS.remove(big5g)) {
                    Integer savedWObj = HIDDEN_BIG5G_WIDTHS.remove(big5g);
                    final int restoreW = savedWObj != null && savedWObj > 0 ? savedWObj : dpToPx(group, 14);
                    postOutsideLayout(big5g, new Runnable() {
                        @Override
                        public void run() {
                            if (HIDDEN_BIG5G_VIEWS.contains(big5g)) return;
                            if (big5g.getParent() != null && big5g.getVisibility() != View.VISIBLE) {
                                scheduleSignalGlide(signal, 0L, SIGNAL_GLIDE_DURATION_MS);
                                animateIslandShowView(big5g, restoreW, !rtl, BIG5G_RESTORE_DELAY_MS);
                                ReflectHook.logD("[island5g] restored big5g with blur anim (island hidden)");
                            }
                        }
                    }, MAX_LAYOUT_DEFERRALS);
                }
                continue;
            }

            if (hiddenByUs) {
                Integer savedWObj = HIDDEN_BIG5G_WIDTHS.get(big5g);
                final int savedW = savedWObj != null && savedWObj > 0 ? savedWObj : dpToPx(group, 14);
                int hysteresis = dpToPx(group, 4);
                boolean canRestore = rtl
                        ? (islandInWidth - savedW - hysteresis) >= signal.getRight()
                        : (islandInWidth + savedW + hysteresis) <= signal.getLeft();
                if (canRestore && HIDDEN_BIG5G_VIEWS.remove(big5g)) {
                    HIDDEN_BIG5G_WIDTHS.remove(big5g);
                    postOutsideLayout(big5g, new Runnable() {
                        @Override
                        public void run() {
                            if (HIDDEN_BIG5G_VIEWS.contains(big5g)) return;
                            if (big5g.getParent() != null && big5g.getVisibility() != View.VISIBLE) {
                                scheduleSignalGlide(signal, 0L, SIGNAL_GLIDE_DURATION_MS);
                                animateIslandShowView(big5g, savedW, !rtl, BIG5G_RESTORE_DELAY_MS);
                                ReflectHook.logD("[island5g] restored big5g with blur anim (space cleared)");
                            }
                        }
                    }, MAX_LAYOUT_DEFERRALS);
                }
                continue;
            }

            if (big5g.getVisibility() != View.VISIBLE || signal.getVisibility() == View.GONE) {
                continue;
            }
            boolean signalCloserToIsland = rtl
                    ? signal.getRight() > big5g.getRight()
                    : signal.getLeft() < big5g.getLeft();
            if (!signalCloserToIsland) {
                if (!loggedBig5gOrderSkip) {
                    loggedBig5gOrderSkip = true;
                    ReflectHook.logI("[island5g] skipped: big5g already closer to island"
                            + " big5g=[" + big5g.getLeft() + ".." + big5g.getRight() + "]"
                            + " sig=[" + signal.getLeft() + ".." + signal.getRight() + "]"
                            + " rtl=" + rtl);
                }
                continue;
            }
            boolean overlapsSignal = rtl
                    ? islandInWidth < signal.getRight()
                    : islandInWidth > signal.getLeft();
            if (overlapsSignal) {
                int w = big5g.getWidth();
                if (w > 0) {
                    HIDDEN_BIG5G_WIDTHS.put(big5g, w);
                }
                HIDDEN_BIG5G_VIEWS.add(big5g);
                final int islandWLog = islandInWidth;
                final int sigEdge = rtl ? signal.getRight() : signal.getLeft();
                postOutsideLayout(big5g, new Runnable() {
                    @Override
                    public void run() {
                        if (!HIDDEN_BIG5G_VIEWS.contains(big5g)) return;
                        if (big5g.getParent() != null && big5g.getVisibility() == View.VISIBLE) {
                            scheduleSignalGlide(signal, SIGNAL_HIDE_GLIDE_DELAY_MS, SIGNAL_GLIDE_DURATION_MS);
                            animateIslandHideView(big5g, rightContainer, !rtl);
                            ReflectHook.logI("[island5g] hid big5g with blur anim to keep signal visible"
                                    + " islandInW=" + islandWLog + " sigEdge=" + sigEdge);
                        }
                    }
                }, MAX_LAYOUT_DEFERRALS);
            }
        }
    }

    private LeftIconsHook() {
    }

    private static Method findDarkIconManagerCreateMethod(Class<?> factoryClass, ClassLoader cl) {
        if (factoryClass == null) return null;
        Class<?> locationCls = ReflectHook.findClassIfExists("com.android.systemui.statusbar.phone.StatusBarLocation", cl);
        Class<?> darkDispatcherCls = ReflectHook.findClassIfExists("com.android.systemui.plugins.DarkIconDispatcher", cl);
        Class<?> darkManagerCls = ReflectHook.findClassIfExists("com.android.systemui.statusbar.phone.ui.DarkIconManager", cl);
        if (locationCls == null || darkDispatcherCls == null || darkManagerCls == null) return null;

        for (Method m : factoryClass.getDeclaredMethods()) {
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 3
                    && LinearLayout.class.isAssignableFrom(pts[0])
                    && pts[1] == locationCls
                    && pts[2] == darkDispatcherCls
                    && darkManagerCls.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    /**
     * Captures StatusBarIconController / DarkIconDispatcher / DarkIconManager factory from the
     * fields of a desugared Kotlin lambda (field names are unstable f$0/f$1..., so match by type name,
     * same strategy as the working pengeek implementation).
     */
    private static void captureDiFromFields(Object holderObj, AtomicReferenceArray<Object> diRefs, ClassLoader cl) {
        if (holderObj == null) return;
        Class<?> cls = holderObj.getClass();
        if (diRefs.get(0) == null) {
            java.lang.reflect.Field f = ReflectHook.findFieldByTypeName(cls, "StatusBarIconController");
            Object v = ReflectHook.getFieldValueSilently(f, holderObj);
            if (v != null && diRefs.compareAndSet(0, null, v)) {
                ReflectHook.logI("[exec] captured StatusBarIconController from " + cls.getName());
            }
        }
        if (diRefs.get(1) == null) {
            java.lang.reflect.Field f = ReflectHook.findFieldByTypeName(cls, "DarkIconDispatcher");
            Object v = ReflectHook.getFieldValueSilently(f, holderObj);
            if (v != null && diRefs.compareAndSet(1, null, v)) {
                ReflectHook.logI("[exec] captured DarkIconDispatcher from " + cls.getName());
            }
        }
        if (diRefs.get(2) == null) {
            java.lang.reflect.Field f = ReflectHook.findFieldByTypeName(cls, "SwitchingProvider");
            Object v = ReflectHook.getFieldValueSilently(f, holderObj);
            if (v != null) {
                Method createM = findDarkIconManagerCreateMethod(v.getClass(), cl);
                if (createM != null) {
                    // Publish createMethod before factory so readers observing diRefs[2] != null see diRefs[3] too.
                    diRefs.compareAndSet(3, null, createM);
                    if (diRefs.compareAndSet(2, null, v)) {
                        ReflectHook.logI("[exec] captured DarkIconManager factory " + v.getClass().getName());
                    }
                }
            }
        }
    }

    private static void getLocationNoTransform(View view, int[] out) {
        int x = 0;
        int y = 0;
        View cur = view;
        while (cur != null) {
            x += cur.getLeft() - cur.getScrollX();
            y += cur.getTop() - cur.getScrollY();
            ViewParent p = cur.getParent();
            cur = (p instanceof View) ? (View) p : null;
        }
        out[0] = x;
        out[1] = y;
    }

    private static boolean isSystemLayoutRtl(View view) {
        if (view == null) return false;
        ViewParent p = view.getParent();
        if (p instanceof View) {
            return ((View) p).getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        }
        return view.getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
    }

    private static int dpToPxF(View view, float dp) {
        if (view == null || view.getResources() == null) return Math.round(dp * 3f);
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, view.getResources().getDisplayMetrics()));
    }

    private static int dpToPx(View view, int dp) {
        return dpToPxF(view, dp);
    }

    public static void setRemotePrefs(SharedPreferences prefs) {
        cachedRemotePrefs = prefs;
    }

    private static void syncGapsFromRemotePrefs() {
        SharedPreferences prefs = cachedRemotePrefs;
        if (prefs == null) return;
        try {
            int latestIcon = Prefs.readLeftIconGapX10(prefs);
            if (latestIcon != leftIconGapX10) {
                leftIconGapX10 = latestIcon;
            }
            int latestClock = Prefs.readClockIconGapX10(prefs);
            if (latestClock != clockIconGapX10) {
                clockIconGapX10 = latestClock;
            }
            int latestOffsetY = Prefs.readLeftIconOffsetYX10(prefs);
            if (latestOffsetY != leftIconOffsetYX10) {
                leftIconOffsetYX10 = latestOffsetY;
            }
        } catch (Throwable ignored) {
        }
    }

    private static int getLeftIconSpacingPx(View view) {
        int targetGap = dpToPxF(view, leftIconGapX10 / 10f);
        return Math.max(0, targetGap - TRIM_GUARD_PX * 2);
    }

    private static int getClockIconGapPx(View view) {
        int gapX10 = clockIconGapX10;
        if (gapX10 == 0 || view == null) return 0;
        return dpToPxF(view, gapX10 / 10f);
    }

    private static float getLeftIconOffsetYPx(View view) {
        int offX10 = leftIconOffsetYX10;
        if (offX10 == 0 || view == null || view.getResources() == null) return 0f;
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, offX10 / 10f, view.getResources().getDisplayMetrics());
    }

    /**
     * Sets physical left/right margins directly (clearing any relative marginStart/marginEnd flags).
     * Required because leftIconsContainer uses an inverted LayoutDirection (RTL in LTR system),
     * which causes View.resolveLayoutParams() to resolve marginStart onto rightMargin instead of leftMargin.
     */
    private static boolean setHorizontalMarginsPhysical(View view, int wantLeft, int wantRight) {
        if (view == null) return false;
        ViewGroup.LayoutParams rawLp = view.getLayoutParams();
        if (!(rawLp instanceof ViewGroup.MarginLayoutParams)) return false;
        ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) rawLp;
        if (!mlp.isMarginRelative() && mlp.leftMargin == wantLeft && mlp.rightMargin == wantRight) {
            return false;
        }
        if (mlp instanceof LinearLayout.LayoutParams || mlp.isMarginRelative()) {
            LinearLayout.LayoutParams fresh = new LinearLayout.LayoutParams(mlp.width, mlp.height);
            if (mlp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) mlp;
                fresh.weight = llp.weight;
                fresh.gravity = llp.gravity;
            }
            fresh.setMargins(wantLeft, mlp.topMargin, wantRight, mlp.bottomMargin);
            view.setLayoutParams(fresh);
        } else {
            mlp.setMargins(wantLeft, mlp.topMargin, wantRight, mlp.bottomMargin);
            view.setLayoutParams(mlp);
        }
        return true;
    }

    private static boolean needsRoamingGapSync(ImageView rv, int wantRoamGap, boolean systemRtl) {
        if (rv == null || rv.getParent() == null) return false;
        int wantPadL = (wantRoamGap >= 0 && !systemRtl) ? wantRoamGap : 0;
        int wantPadR = (wantRoamGap >= 0 && systemRtl) ? wantRoamGap : 0;
        int wantMargL = (wantRoamGap < 0 && !systemRtl) ? wantRoamGap : 0;
        int wantMargR = (wantRoamGap < 0 && systemRtl) ? wantRoamGap : 0;
        if (rv.getPaddingLeft() != wantPadL || rv.getPaddingRight() != wantPadR
                || rv.getPaddingTop() != 0 || rv.getPaddingBottom() != 0) {
            return true;
        }
        ViewGroup.LayoutParams rLp = rv.getLayoutParams();
        if (rLp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams rmlp = (ViewGroup.MarginLayoutParams) rLp;
            if (rmlp.isMarginRelative() || rmlp.leftMargin != wantMargL || rmlp.rightMargin != wantMargR) {
                return true;
            }
        }
        return false;
    }

    /**
     * Synchronizes physical horizontal margins and vertical offset (translationY) on
     * leftIconsContainer (clock ↔ first icon when left icons exist) and optional roamingView
     * (icon ↔ R when left icons exist, or clock ↔ R when R is alone).
     * Non-negative roaming gaps are applied via physical padding on roamingView (so its measuredWidth directly
     * reflects the spacing, matching the proven v1.0.14 behavior), while negative clock gaps when R is alone
     * use physical left/right margins.
     */
    private static boolean syncLeftGapMargins(
            LinearLayout iconContainer,
            ImageView roamingView,
            Class<?> statusBarIconViewCls,
            Field fIconViewBlocked,
            Method mIsIconBlocked
    ) {
        if (iconContainer == null) return false;
        syncGapsFromRemotePrefs();
        boolean systemRtl = isSystemLayoutRtl(iconContainer);
        boolean hasLeft = hasVisibleLeftIcon(iconContainer, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
        int clockPx = getClockIconGapPx(iconContainer);
        int iconPx = getLeftIconSpacingPx(iconContainer);
        float offsetYPx = getLeftIconOffsetYPx(iconContainer);
        boolean changed = false;

        int wantContainerMargin = hasLeft ? clockPx : 0;
        int wantIcLeft = systemRtl ? 0 : wantContainerMargin;
        int wantIcRight = systemRtl ? wantContainerMargin : 0;
        if (setHorizontalMarginsPhysical(iconContainer, wantIcLeft, wantIcRight)) {
            changed = true;
            ReflectHook.logI("[spacing] clockMargin -> L=" + wantIcLeft + " R=" + wantIcRight
                    + " (clockX10=" + clockIconGapX10 + " hasLeft=" + hasLeft + " sysRtl=" + systemRtl + ")");
        }
        if (Math.abs(iconContainer.getTranslationY() - offsetYPx) > 0.2f) {
            iconContainer.setTranslationY(offsetYPx);
            changed = true;
        }

        if (roamingView != null && roamingView.getParent() != null) {
            int wantRoamGap = hasLeft ? iconPx : clockPx;
            int wantPadL = (wantRoamGap >= 0 && !systemRtl) ? wantRoamGap : 0;
            int wantPadR = (wantRoamGap >= 0 && systemRtl) ? wantRoamGap : 0;
            int wantMargL = (wantRoamGap < 0 && !systemRtl) ? wantRoamGap : 0;
            int wantMargR = (wantRoamGap < 0 && systemRtl) ? wantRoamGap : 0;
            boolean roamChanged = false;
            if (roamingView.getPaddingLeft() != wantPadL || roamingView.getPaddingRight() != wantPadR
                    || roamingView.getPaddingTop() != 0 || roamingView.getPaddingBottom() != 0) {
                roamingView.setPadding(wantPadL, 0, wantPadR, 0);
                roamChanged = true;
            }
            if (setHorizontalMarginsPhysical(roamingView, wantMargL, wantMargR)) {
                roamChanged = true;
            }
            if (Math.abs(roamingView.getTranslationY() - offsetYPx) > 0.2f) {
                roamingView.setTranslationY(offsetYPx);
                roamChanged = true;
            }
            if (roamChanged) {
                changed = true;
                ReflectHook.logI("[spacing] roamingGap -> padL=" + wantPadL + " padR=" + wantPadR
                        + " margL=" + wantMargL + " margR=" + wantMargR
                        + " ty=" + offsetYPx
                        + " (hasLeft=" + hasLeft + " iconX10=" + leftIconGapX10
                        + " clockX10=" + clockIconGapX10 + " offsetYX10=" + leftIconOffsetYX10
                        + " sysRtl=" + systemRtl + ")");
            }
        }
        return changed;
    }

    private static LeftIconsHolder findHolderForContainer(LinearLayout container, Map<View, LeftIconsHolder> holderMap) {
        if (container == null || holderMap == null) return null;
        synchronized (holderMap) {
            for (LeftIconsHolder h : holderMap.values()) {
                if (h != null && h.iconContainer == container) {
                    return h;
                }
            }
        }
        return null;
    }

    /**
     * Hides or restores the sibling leftRoamingIcon ([R] badge) when Super Island expands into its
     * horizontal screen span, with 2 dp hysteresis on restore so spring animations never flicker.
     */
    private static void updateRoamingIslandAvoidance(
            LinearLayout container,
            Map<View, LeftIconsHolder> holderMap,
            boolean showing,
            Rect islandRect,
            int pad,
            int tx,
            int containerLocX,
            int containerWidth,
            int containerIslandNewWidth,
            boolean parentRtl,
            int[] roamLocBuf,
            Class<?> statusBarIconViewCls,
            Field fIconViewBlocked,
            Method mIsIconBlocked
    ) {
        LeftIconsHolder holder = findHolderForContainer(container, holderMap);
        if (holder == null) return;
        holder.lastIslandShowing = showing;
        holder.lastIslandRect = (showing && islandRect != null) ? new Rect(islandRect) : null;
        holder.lastIslandPad = pad;
        holder.lastIslandTx = tx;

        RoamingLeftController rc = activeRoamingController;
        ImageView rv = holder.roamingView;
        if (rc == null || rv == null || rv.getParent() == null) return;

        if (!showing || islandRect == null || islandRect.isEmpty()) {
            if (holder.roamingHiddenByIsland) {
                holder.roamingHiddenByIsland = false;
                ReflectHook.logI("[roam] island cleared -> restore leftRoamingIcon");
                rc.syncRoamingView(holder, true);
            }
            return;
        }

        boolean shouldHide;
        if (containerIslandNewWidth > 0) {
            // Super Island already reached leftIconsContainer (closer to the clock than [R]),
            // so [R] is completely inside the island zone.
            shouldHide = true;
        } else {
            int roamEdge;
            if (rv.getVisibility() == View.VISIBLE && rv.getWidth() > 0) {
                getLocationNoTransform(rv, roamLocBuf);
                roamEdge = parentRtl ? roamLocBuf[0] : (roamLocBuf[0] + rv.getWidth());
            } else {
                boolean hasLeft = hasVisibleLeftIcon(container, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
                int roamGap = hasLeft ? getLeftIconSpacingPx(container) : getClockIconGapPx(container);
                Drawable dr = rv.getDrawable();
                int roamGlyphW = (dr != null && dr.getIntrinsicWidth() > 0)
                        ? dr.getIntrinsicWidth()
                        : dpToPxF(container, 13f);
                roamEdge = parentRtl
                        ? (containerLocX - roamGap - roamGlyphW)
                        : (containerLocX + containerWidth + roamGap + roamGlyphW);
            }
            int overlap = parentRtl
                    ? (((islandRect.right + pad) + tx) - roamEdge)
                    : (roamEdge - ((islandRect.left - pad) + tx));
            int hysteresis = dpToPx(container, 2);
            shouldHide = holder.roamingHiddenByIsland ? (overlap > -hysteresis) : (overlap > 0);
        }

        if (holder.roamingHiddenByIsland != shouldHide) {
            holder.roamingHiddenByIsland = shouldHide;
            if (rc.isRoamingActive()) {
                ReflectHook.logI("[roam] island avoid -> hidden=" + shouldHide
                        + " containerIslandW=" + containerIslandNewWidth
                        + " islandRect=" + islandRect);
                rc.syncRoamingView(holder, true);
            }
        }
    }

    private static void markBatteryChanged(LinearLayout container, Field fBatteryChanged) {
        if (container == null) return;
        if (fBatteryChanged != null) {
            try {
                fBatteryChanged.setBoolean(container, true);
                return;
            } catch (Throwable ignored) {
            }
        }
        ReflectHook.setBooleanFieldSilently(container, "batteryChanged", true);
    }

    /**
     * Live-updates left icon spacing, clock-to-first-icon gap, and vertical offset from
     * RemotePreferences and schedules safe layout refreshes outside active traversal passes.
     */
    public static void updateLeftSpacing(int leftX10, int clockX10) {
        updateLeftSpacing(leftX10, clockX10, leftIconOffsetYX10);
    }

    public static void updateLeftSpacing(int leftX10, int clockX10, int offsetYX10) {
        leftIconGapX10 = Prefs.clampGapX10(leftX10, Prefs.MIN_LEFT_ICON_GAP_X10, Prefs.MAX_LEFT_ICON_GAP_X10);
        clockIconGapX10 = Prefs.clampGapX10(clockX10, Prefs.MIN_CLOCK_ICON_GAP_X10, Prefs.MAX_CLOCK_ICON_GAP_X10);
        leftIconOffsetYX10 = Prefs.clampGapX10(offsetYX10, Prefs.MIN_LEFT_ICON_OFFSET_Y_X10, Prefs.MAX_LEFT_ICON_OFFSET_Y_X10);
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                final Field fSpacing = cachedIconSpacingField;
                final Field fBatChanged = cachedBatteryChangedField;
                final Class<?> sbIconCls = cachedStatusBarIconViewCls;
                final Field fBlocked = cachedIconViewBlockedField;
                final Method mBlocked = cachedIsIconBlockedMethod;
                final Map<View, LeftIconsHolder> hMap = cachedHolderMap;
                final ArrayList<LinearLayout> lefts;
                synchronized (TRACKED_LEFT_CONTAINERS) {
                    lefts = new ArrayList<LinearLayout>(TRACKED_LEFT_CONTAINERS);
                }
                ReflectHook.logI("[spacing] live apply iconX10=" + leftIconGapX10
                        + " clockX10=" + clockIconGapX10
                        + " offsetYX10=" + leftIconOffsetYX10
                        + " containers=" + lefts.size());
                for (final LinearLayout c : lefts) {
                    if (c == null || c.getParent() == null) continue;
                    postOutsideLayout(c, new Runnable() {
                        @Override
                        public void run() {
                            if (c.getParent() == null || !isLeftContainer(c)) return;
                            applyUniformIconSpacing(c, fSpacing, "liveSpacing");
                            ViewParent p = c.getParent();
                            ImageView rv = null;
                            LeftIconsHolder holder = findHolderForContainer(c, hMap);
                            if (holder != null && holder.roamingView != null && holder.roamingView.getParent() != null) {
                                rv = holder.roamingView;
                            } else if (p instanceof ViewGroup) {
                                View rvObj = ((ViewGroup) p).findViewWithTag(LEFT_ROAMING_TAG);
                                if (rvObj instanceof ImageView) {
                                    rv = (ImageView) rvObj;
                                }
                            }
                            syncLeftGapMargins(c, rv, sbIconCls, fBlocked, mBlocked);
                            markBatteryChanged(c, fBatChanged);
                            c.forceLayout();
                            c.requestLayout();
                            c.invalidate();
                            if (rv != null) {
                                rv.forceLayout();
                                rv.requestLayout();
                                rv.invalidate();
                            }
                            if (p instanceof View) {
                                ((View) p).forceLayout();
                                ((View) p).requestLayout();
                                ((View) p).invalidate();
                            }
                            ReflectHook.logI("[spacing] live done iconX10=" + leftIconGapX10
                                    + " clockX10=" + clockIconGapX10
                                    + " offsetYX10=" + leftIconOffsetYX10
                                    + " iconPx=" + getLeftIconSpacingPx(c)
                                    + " clockPx=" + getClockIconGapPx(c)
                                    + " ty=" + c.getTranslationY()
                                    + " rv=" + (rv != null)
                                    + " rvVis=" + (rv != null ? rv.getVisibility() : -1)
                                    + " rvPadL=" + (rv != null ? rv.getPaddingLeft() : -1)
                                    + " cW=" + c.getWidth()
                                    + " cChildren=" + c.getChildCount());
                        }
                    }, MAX_LAYOUT_DEFERRALS);
                }
            }
        });
    }

    /**
     * Fixes HyperOS 4's MiuiStatusIconContainer.reloadDimens$3() initializing iconSpacing=6500 px
     * and enforces uniform clock-matched edge-to-edge rhythm across optically trimmed left icons.
     * Only touches our tagged leftIconsContainer.
     *
     * @return true if iconSpacing was modified
     */
    private static boolean applyUniformIconSpacing(LinearLayout container, Field fIconSpacing, String when) {
        if (!isLeftContainer(container)) return false;
        TRACKED_LEFT_CONTAINERS.add(container);
        syncGapsFromRemotePrefs();
        int cur;
        if (fIconSpacing != null) {
            try {
                cur = fIconSpacing.getInt(container);
            } catch (Throwable ignored) {
                cur = ReflectHook.getIntFieldSilently(container, "iconSpacing", 0);
            }
        } else {
            cur = ReflectHook.getIntFieldSilently(container, "iconSpacing", 0);
        }
        int target = getLeftIconSpacingPx(container);
        if (cur == target) return false;
        int maxSane = Math.max(dpToPx(container, 12), target + dpToPx(container, 2));
        boolean wasBroken = (cur < 0 || cur > maxSane);
        boolean wrote = false;
        if (fIconSpacing != null) {
            try {
                fIconSpacing.setInt(container, target);
                wrote = true;
            } catch (Throwable ignored) {
            }
        }
        if (!wrote) {
            wrote = ReflectHook.setIntFieldSilently(container, "iconSpacing", target);
        }
        if (wrote) {
            boolean gapChanged = lastLoggedGapX10 != leftIconGapX10;
            if (wasBroken || ReflectHook.debug || gapChanged
                    || "setup".equals(when) || "liveSpacing".equals(when)) {
                lastLoggedGapX10 = leftIconGapX10;
                ReflectHook.logI("[spacing] iconSpacing (" + when + "): raw=" + cur
                        + " -> " + target + " (gapX10=" + leftIconGapX10 + ")");
            }
        }
        return wrote;
    }

    private static String buildOpticalCacheKey(
            Object child,
            Drawable orig,
            int w,
            int h,
            Field fIconViewIcon,
            Field fSbIconDrawableIcon,
            Field fSbIconLevel
    ) {
        try {
            Object sbIcon = fIconViewIcon != null ? fIconViewIcon.get(child) : ReflectHook.getObjectFieldSilently(child, "mIcon");
            if (sbIcon != null) {
                Object rawIcon = fSbIconDrawableIcon != null
                        ? fSbIconDrawableIcon.get(sbIcon)
                        : ReflectHook.getObjectFieldSilently(sbIcon, "icon");
                int level = fSbIconLevel != null
                        ? fSbIconLevel.getInt(sbIcon)
                        : ReflectHook.getIntFieldSilently(sbIcon, "iconLevel", 0);
                if (rawIcon instanceof Icon) {
                    Icon ic = (Icon) rawIcon;
                    if (ic.getType() == Icon.TYPE_RESOURCE) {
                        return ic.getResPackage() + ":" + ic.getResId() + ":" + level + ":" + orig.getLayoutDirection() + ":" + w + "x" + h;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String resolveSlotName(View child, Method mGetSlot) {
        if (child == null) return "?";
        try {
            if (mGetSlot != null) {
                Object s = mGetSlot.invoke(child);
                if (s instanceof String) return (String) s;
            }
        } catch (Throwable ignored) {
        }
        Object s = ReflectHook.getObjectFieldSilently(child, "mSlot");
        return s instanceof String ? (String) s : "?";
    }

    private static void logTrimOnce(String dedupKey, String msg) {
        if (dedupKey == null) return;
        if (LOGGED_TRIM_KEYS.size() >= OPTICAL_CACHE_LIMIT) {
            return;
        }
        if (LOGGED_TRIM_KEYS.add(dedupKey)) {
            ReflectHook.logI(msg);
        }
    }

    private static int[] finalizeOpticalResult(
            Drawable orig,
            View child,
            Method mGetSlot,
            String key,
            int w,
            int h,
            int minX,
            int maxX
    ) {
        int trimLeft = Math.max(0, minX - TRIM_GUARD_PX);
        int trimRight = Math.min(w - 1, maxX + TRIM_GUARD_PX);
        int tightW = trimRight - trimLeft + 1;
        int[] res = new int[]{trimLeft, tightW};
        if (key != null) {
            if (OPTICAL_CACHE.size() >= OPTICAL_CACHE_LIMIT) {
                OPTICAL_CACHE.clear();
            }
            OPTICAL_CACHE.putIfAbsent(key, res);
        }
        if (tightW >= w || tightW < 6) {
            return null;
        }
        String slot = resolveSlotName(child, mGetSlot);
        int targetGap = dpToPxF(child, leftIconGapX10 / 10f);
        int spacing = Math.max(0, targetGap - TRIM_GUARD_PX * 2);
        logTrimOnce("ok:" + slot + ":" + (key != null ? key : (orig.getClass().getSimpleName() + ":" + w + "x" + h)),
                "[trim] slot=" + slot + " cls=" + orig.getClass().getSimpleName()
                        + " orig=" + w + "x" + h
                        + " tight=[" + trimLeft + ".." + trimRight + "] w=" + tightW
                        + " targetGap=" + targetGap + " spacing=" + spacing);
        return res;
    }

    private static int[] scanArgbPixels(int[] px, int w, int h) {
        int minX = w;
        int maxX = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if (((px[row + x] >>> 24) & 0xff) > OPTICAL_ALPHA_THRESHOLD) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                }
            }
        }
        return (maxX < minX) ? null : new int[]{minX, maxX};
    }

    /**
     * Measures tight non-transparent horizontal bounds [trimLeft, tightW] of a status icon drawable
     * (including TRIM_GUARD_PX on each side). Returns null if no trimming is needed or unsafe.
     */
    private static int[] measureOpticalBounds(
            Drawable orig,
            View child,
            Field fIconViewIcon,
            Field fSbIconDrawableIcon,
            Field fSbIconLevel,
            Method mGetSlot
    ) {
        int w = orig.getIntrinsicWidth();
        int h = orig.getIntrinsicHeight();
        if (w <= 6 || h <= 0 || w > 256 || h > 256) return null;

        String key = buildOpticalCacheKey(child, orig, w, h, fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel);
        if (key != null) {
            int[] cached = OPTICAL_CACHE.get(key);
            if (cached != null) {
                return (cached[1] >= w || cached[1] < 6) ? null : cached;
            }
        }

        // Unwrap DrawableWrapper chain (e.g. ScalingDrawableWrapper -> BitmapDrawable)
        Drawable leaf = orig;
        for (int depth = 0; depth < 4 && (leaf instanceof DrawableWrapper); depth++) {
            Drawable inner = ((DrawableWrapper) leaf).getDrawable();
            if (inner == null || inner == leaf) break;
            leaf = inner;
        }

        // Hardware-safe BitmapDrawable fast path (also works when Bitmap.Config == HARDWARE)
        if (leaf instanceof BitmapDrawable) {
            Bitmap src = ((BitmapDrawable) leaf).getBitmap();
            if (src != null && !src.isRecycled()) {
                int bw = src.getWidth();
                int bh = src.getHeight();
                if (bw > 6 && bh > 0 && bw <= 512 && bh <= 512) {
                    Bitmap copy = null;
                    try {
                        Bitmap readable = src;
                        if (src.getConfig() != Bitmap.Config.ARGB_8888) {
                            copy = src.copy(Bitmap.Config.ARGB_8888, false);
                            readable = copy;
                        }
                        if (readable != null) {
                            int[] px = new int[bw * bh];
                            readable.getPixels(px, 0, bw, 0, 0, bw, bh);
                            int[] range = scanArgbPixels(px, bw, bh);
                            if (range == null) {
                                return null;
                            }
                            int minX = range[0];
                            int maxX = range[1];
                            if (bw != w) {
                                minX = Math.max(0, (int) Math.floor((double) minX * w / (double) bw));
                                maxX = Math.min(w - 1, (int) Math.ceil((double) (maxX + 1) * w / (double) bw) - 1);
                            }
                            return finalizeOpticalResult(orig, child, mGetSlot, key, w, h, minX, maxX);
                        }
                    } catch (Throwable t) {
                        String slot = resolveSlotName(child, mGetSlot);
                        logTrimOnce("err-bmp:" + slot + ":" + orig.getClass().getSimpleName(),
                                "[trim-err] bmp path slot=" + slot + " err=" + t);
                    } finally {
                        if (copy != null) {
                            copy.recycle();
                        }
                    }
                }
            }
        }

        // Software Canvas fallback for VectorDrawable, LayerDrawable, InsetDrawable, etc.
        Rect savedBounds = new Rect(orig.getBounds());
        int savedAlpha = orig.getAlpha();
        ColorFilter savedCf = orig.getColorFilter();
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            if (savedCf != null) {
                orig.setColorFilter(null);
            }
            if (savedAlpha != 255) {
                orig.setAlpha(255);
            }
            orig.setBounds(0, 0, w, h);
            orig.draw(canvas);

            int[] px = new int[w * h];
            bmp.getPixels(px, 0, w, 0, 0, w, h);
            int[] range = scanArgbPixels(px, w, h);
            if (range == null) {
                return null;
            }
            return finalizeOpticalResult(orig, child, mGetSlot, key, w, h, range[0], range[1]);
        } catch (Throwable t) {
            String slot = resolveSlotName(child, mGetSlot);
            logTrimOnce("err:" + slot + ":" + orig.getClass().getSimpleName(),
                    "[trim-err] slot=" + slot + " cls=" + orig.getClass().getSimpleName() + " err=" + t);
            return null;
        } finally {
            try {
                if (savedCf != null) {
                    orig.setColorFilter(savedCf);
                }
                if (savedAlpha != 255) {
                    orig.setAlpha(savedAlpha);
                }
                orig.setBounds(savedBounds);
            } catch (Throwable ignored) {
            }
            if (bmp != null) {
                bmp.recycle();
            }
        }
    }

    private static boolean isChildBlocked(View child, Field fIconViewBlocked, Method mIsIconBlocked) {
        if (fIconViewBlocked != null) {
            try {
                return fIconViewBlocked.getBoolean(child);
            } catch (Throwable ignored) {
            }
        }
        if (mIsIconBlocked != null) {
            try {
                return Boolean.TRUE.equals(mIsIconBlocked.invoke(child));
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * Normalizes an unblocked StatusBarIconView inside leftIconsContainer so its View width
     * matches its optically trimmed glyph width instead of carrying per-icon canvas padding.
     * Deliberately avoids getPadding* / setPadding* calls that trigger View.resolvePadding() ->
     * onRtlPropertiesChanged() -> updateDrawable(true) recursion during startup/attachment.
     * Must only be called on the main thread outside measure/layout.
     */
    private static void normalizeLeftIconView(
            View child,
            Class<?> statusBarIconViewCls,
            Field fIconViewBlocked,
            Method mIsIconBlocked,
            Field fIconViewIcon,
            Field fSbIconDrawableIcon,
            Field fSbIconLevel,
            Method mGetSlot
    ) {
        if (child == null || !(child instanceof ImageView)) return;
        if (!isMainThread() || isInLayoutHierarchy(child)) return;
        if (statusBarIconViewCls != null && !statusBarIconViewCls.isInstance(child)) return;
        if (Boolean.TRUE.equals(IS_NORMALIZING.get())) return;
        if (isChildBlocked(child, fIconViewBlocked, mIsIconBlocked)) return;

        ImageView iv = (ImageView) child;
        Drawable orig = iv.getDrawable();
        if (orig == null || orig instanceof OpticalTrimDrawable || orig instanceof AnimationDrawable) {
            return;
        }
        if (CHECKED_NO_TRIM.containsKey(orig)) {
            return;
        }

        IS_NORMALIZING.set(Boolean.TRUE);
        try {
            ViewGroup.LayoutParams lp = iv.getLayoutParams();
            if (iv.getScaleType() == ImageView.ScaleType.CENTER
                    && (lp == null || lp.width <= 0)
                    && iv.getAdjustViewBounds()) {
                iv.setAdjustViewBounds(false);
            }

            int w = orig.getIntrinsicWidth();
            int h = orig.getIntrinsicHeight();
            int[] bounds = measureOpticalBounds(orig, child, fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel, mGetSlot);
            if (bounds == null) {
                CHECKED_NO_TRIM.put(orig, Boolean.TRUE);
                String slot = resolveSlotName(child, mGetSlot);
                logTrimOnce("skip:" + slot + ":" + orig.getClass().getSimpleName() + ":" + w + "x" + h,
                        "[trim-skip] slot=" + slot + " cls=" + orig.getClass().getSimpleName()
                                + " intrinsic=" + w + "x" + h
                                + " scaleType=" + iv.getScaleType()
                                + " lpW=" + (lp != null ? lp.width : -99));
                return;
            }

            // Clear ImageView's mDrawable first so updateDrawable(wrapped) does not call orig.setCallback(null)
            // after OpticalTrimDrawable has registered itself as orig's callback.
            iv.setImageDrawable(null);
            OpticalTrimDrawable wrapped = new OpticalTrimDrawable(orig, w, h, bounds[0], bounds[1]);
            iv.setImageDrawable(wrapped);

            if (lp != null && lp.width > 0 && lp.height > 0 && h > 0) {
                int newW = Math.max(1, Math.round((float) lp.height * bounds[1] / (float) h));
                if (newW < lp.width) {
                    lp.width = newW;
                }
            }
        } finally {
            IS_NORMALIZING.remove();
        }
    }

    private static boolean shouldNormalizeChild(
            View ch,
            Class<?> statusBarIconViewCls,
            Field fIconViewBlocked,
            Method mIsIconBlocked
    ) {
        if (!(ch instanceof ImageView)) return false;
        if (statusBarIconViewCls != null && !statusBarIconViewCls.isInstance(ch)) return false;
        if (isChildBlocked(ch, fIconViewBlocked, mIsIconBlocked)) return false;
        Drawable d = ((ImageView) ch).getDrawable();
        return d != null
                && !(d instanceof OpticalTrimDrawable)
                && !(d instanceof AnimationDrawable)
                && !CHECKED_NO_TRIM.containsKey(d);
    }

    private static void scheduleNormalizeContainer(
            final LinearLayout container,
            final Class<?> statusBarIconViewCls,
            final Field fIconViewBlocked,
            final Method mIsIconBlocked,
            final Field fIconViewIcon,
            final Field fSbIconDrawableIcon,
            final Field fSbIconLevel,
            final Method mGetSlot
    ) {
        if (container == null || !PENDING_NORMALIZE.add(container)) return;
        final WeakReference<LinearLayout> ref = new WeakReference<LinearLayout>(container);
        final Runnable clearPending = new Runnable() {
            @Override
            public void run() {
                LinearLayout c = ref.get();
                if (c != null) {
                    PENDING_NORMALIZE.remove(c);
                }
            }
        };
        postOutsideLayout(container, new Runnable() {
            @Override
            public void run() {
                LinearLayout c = ref.get();
                if (c != null) {
                    PENDING_NORMALIZE.remove(c);
                }
                if (c == null || !isLeftContainer(c) || c.getParent() == null) return;
                if (!isMainThread() || isInLayoutHierarchy(c)) return;
                int count = c.getChildCount();
                for (int i = 0; i < count; i++) {
                    View ch = c.getChildAt(i);
                    if (shouldNormalizeChild(ch, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked)) {
                        normalizeLeftIconView(ch, statusBarIconViewCls,
                                fIconViewBlocked, mIsIconBlocked,
                                fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel, mGetSlot);
                    }
                }
                if (c.getPaddingStart() != 0 || c.getPaddingEnd() != 0
                        || c.getPaddingTop() != 0 || c.getPaddingBottom() != 0) {
                    c.setPaddingRelative(0, 0, 0, 0);
                }
            }
        }, clearPending, MAX_LAYOUT_DEFERRALS);
    }

    @SuppressWarnings("unchecked")
    private static void populateBlockListsFromController(
            ClassLoader cl,
            View statusBar,
            Object iconController,
            HashSet<String> leftIcons,
            ArrayList<String> leftBlockList,
            ArrayList<String> keyguardRightBlockList
    ) {
        ArrayList<String> allSlotNames = new ArrayList<String>();
        Object iconList = ReflectHook.getObjectFieldSilently(iconController, "mStatusBarIconList");
        ArrayList<Object> mSlots = iconList != null
                ? (ArrayList<Object>) ReflectHook.getObjectFieldSilently(iconList, "mSlots")
                : null;
        if (mSlots != null) {
            for (Object slot : mSlots) {
                String name = (String) ReflectHook.getObjectFieldSilently(slot, "mName");
                if (name != null) allSlotNames.add(name);
            }
        }
        if (allSlotNames.isEmpty() && statusBar != null) {
            Resources res = statusBar.getResources();
            int id = res.getIdentifier("config_statusBarIcons", "array", "com.android.systemui");
            if (id != 0) {
                allSlotNames.addAll(Arrays.asList(res.getStringArray(id)));
            }
        }
        if (!allSlotNames.isEmpty()) {
            updateBlockLists(cl, allSlotNames, leftIcons, leftBlockList, keyguardRightBlockList);
        }
    }

    @SuppressWarnings("unchecked")
    private static void updateBlockLists(
            ClassLoader cl,
            List<String> allSlotNames,
            HashSet<String> leftIcons,
            ArrayList<String> leftBlockList,
            ArrayList<String> keyguardRightBlockList
    ) {
        Class<?> MiuiIconManagerUtils = ReflectHook.findClassIfExists("com.android.systemui.statusbar.phone.MiuiIconManagerUtils", cl);
        ArrayList<String> rightBlockList = MiuiIconManagerUtils != null
                ? (ArrayList<String>) ReflectHook.getStaticObjectFieldSilently(MiuiIconManagerUtils, "RIGHT_BLOCK_LIST")
                : null;
        int leftBlockCount;
        synchronized (BLOCK_LIST_LOCK) {
            if (rightBlockList == null) {
                ReflectHook.logE("MiuiIconManagerUtils.RIGHT_BLOCK_LIST not found; left blocklist still built", null);
            } else {
                RIGHT_BLOCK_LIST_REF.set(rightBlockList);
                if (!keyguardSnapshotTaken) {
                    keyguardRightBlockList.clear();
                    keyguardRightBlockList.addAll(rightBlockList);
                    keyguardSnapshotTaken = true;
                }
            }
            leftBlockList.clear();

            for (String slotName : allSlotNames) {
                if (Prefs.SLOT_ROAMING.equals(slotName)) {
                    continue;
                }
                if (leftIcons.contains(slotName)) {
                    if (rightBlockList != null && !rightBlockList.contains(slotName)) {
                        rightBlockList.add(slotName);
                    }
                } else if (!leftBlockList.contains(slotName)) {
                    leftBlockList.add(slotName);
                }
            }
            leftBlockCount = leftBlockList.size();
        }
        ReflectHook.logI("[init] blocklists updated: slots=" + allSlotNames.size()
                + " left=" + leftIcons + " leftBlockList=" + leftBlockCount);
    }

    private static void updateBlockListsAndKnown(
            ClassLoader cl,
            List<String> allSlotNames,
            HashSet<String> leftIcons,
            ArrayList<String> leftBlockList,
            ArrayList<String> keyguardRightBlockList,
            Set<String> knownBlockedSlots
    ) {
        synchronized (BLOCK_LIST_LOCK) {
            updateBlockLists(cl, allSlotNames, leftIcons, leftBlockList, keyguardRightBlockList);
            knownBlockedSlots.clear();
            knownBlockedSlots.addAll(leftBlockList);
        }
    }

    /** Mirrors pengeek's hide/show sync: skip while control panel expands, else toggle visibility. */
    private static void syncLeftContainerVisibility(
            final Object injector,
            final int visibility,
            final Map<View, LeftIconsHolder> holderMap
    ) {
        if (injector == null) return;
        Object expanding = ReflectHook.getObjectFieldSilently(injector, "mControlPanelExpand");
        if (Boolean.TRUE.equals(expanding)) return;
        Object sbObj = ReflectHook.getObjectFieldSilently(injector, "mStatusBar");
        if (!(sbObj instanceof ViewGroup)) return;
        final ViewGroup statusBar = (ViewGroup) sbObj;
        Runnable apply = new Runnable() {
            @Override
            public void run() {
                Object expNow = ReflectHook.getObjectFieldSilently(injector, "mControlPanelExpand");
                if (Boolean.TRUE.equals(expNow)) return;
                View container = statusBar.findViewWithTag(LEFT_ICONS_TAG);
                if (container != null && container.getVisibility() != visibility) {
                    container.setVisibility(visibility);
                    ReflectHook.logD("[exec] leftIconsContainer visibility -> " + visibility);
                }
                RoamingLeftController rc = activeRoamingController;
                if (rc != null && container != null) {
                    View ownerKey = findOwnerKey(container, holderMap);
                    LeftIconsHolder holder = ownerKey != null ? holderMap.get(ownerKey) : null;
                    if (holder != null) {
                        holder.endSideHidden = (visibility != View.VISIBLE);
                        rc.syncRoamingView(holder);
                    }
                }
            }
        };
        if (!isMainThread() || isInLayoutHierarchy(statusBar)) {
            postOutsideLayout(statusBar, apply, MAX_LAYOUT_DEFERRALS);
        } else {
            apply.run();
        }
    }

    /** Diagnostic: log container geometry, per-child state and internal primitive fields. */
    private static void dumpContainerState(LinearLayout c, String when) {
        if (!ReflectHook.debug) return;
        StringBuilder sb = new StringBuilder("[diag] ").append(when)
                .append(" w=").append(c.getWidth()).append(" h=").append(c.getHeight())
                .append(" vis=").append(c.getVisibility())
                .append(" ld=").append(c.getLayoutDirection())
                .append(" children=").append(c.getChildCount());
        for (int i = 0; i < c.getChildCount(); i++) {
            View ch = c.getChildAt(i);
            if (ch == null) continue;
            sb.append("\n  [").append(i).append("] ").append(ch.getClass().getSimpleName())
                    .append(" tag=").append(ch.getTag())
                    .append(" vis=").append(ch.getVisibility())
                    .append(" w=").append(ch.getWidth())
                    .append(" alpha=").append(ch.getAlpha())
                    .append(" tx=").append(ch.getTranslationX());
        }
        ReflectHook.logD(sb.toString());
        ReflectHook.dumpPrimitiveFields(c, LinearLayout.class, "[diag] " + when + " container fields:");
    }

    /** Diagnostic: dump right after the current event and again after layout/animations settle. */
    private static void postStateDump(final LinearLayout c, final String when) {
        if (!ReflectHook.debug) return;
        c.post(new Runnable() {
            @Override
            public void run() {
                dumpContainerState(c, when + " (post)");
            }
        });
        c.postDelayed(new Runnable() {
            @Override
            public void run() {
                dumpContainerState(c, when + " (+600ms)");
            }
        }, 600);
    }

    private static View findOwnerKey(View container, Map<View, LeftIconsHolder> holderMap) {
        if (container == null) return null;
        synchronized (holderMap) {
            for (Map.Entry<View, LeftIconsHolder> e : holderMap.entrySet()) {
                LeftIconsHolder h = e.getValue();
                if (h != null && h.iconContainer == container) {
                    return e.getKey();
                }
            }
        }
        return null;
    }

    private static void teardownHolder(final LeftIconsHolder holder) {
        if (holder == null) return;
        if (!isMainThread() || isInLayoutHierarchy(holder.iconContainer)) {
            postOutsideLayout(holder.iconContainer, new Runnable() {
                @Override
                public void run() {
                    teardownHolder(holder);
                }
            }, MAX_LAYOUT_DEFERRALS);
            return;
        }
        try {
            RoamingLeftController rc = activeRoamingController;
            if (rc != null && holder.darkDispatcher != null && holder.darkReceiver != null) {
                rc.detachDarkReceiver(holder.darkDispatcher, holder.darkReceiver);
                holder.darkReceiver = null;
            }
            final ImageView roamView = holder.roamingView;
            if (roamView != null) {
                cancelIslandViewAnim(roamView);
                holder.roamingView = null;
                ViewParent rp = roamView.getParent();
                if (rp instanceof ViewGroup) {
                    ViewGroup rvg = (ViewGroup) rp;
                    if (isInLayoutHierarchy(rvg)) {
                        postOutsideLayout(rvg, new Runnable() {
                            @Override
                            public void run() {
                                ViewParent p = roamView.getParent();
                                if (p instanceof ViewGroup && !isInLayoutHierarchy((View) p)) {
                                    ((ViewGroup) p).removeView(roamView);
                                }
                            }
                        }, MAX_LAYOUT_DEFERRALS);
                    } else {
                        rvg.removeView(roamView);
                    }
                }
            }
            if (holder.injector != null) {
                ReflectHook.callStaticMethodSilently(holder.injector.getClass(), "cancelAnimate", holder.iconContainer);
            }
            Object islandMonitor = ReflectHook.getObjectFieldSilently(holder.iconContainer, "_islandMonitor");
            if (islandMonitor != null) {
                Object stateListener = ReflectHook.getObjectFieldSilently(islandMonitor, "stateListener");
                Object islandCtrl = ReflectHook.getObjectFieldSilently(islandMonitor, "islandController");
                if (islandCtrl != null && stateListener != null) {
                    ReflectHook.callMethodSilently(islandCtrl, "removeOnIslandStatusChangedListener", stateListener);
                }
            }
            if (holder.iconController != null && holder.darkIconManager != null) {
                ReflectHook.callMethodSilently(holder.iconController, "removeIconGroup", holder.darkIconManager);
            }
            ViewParent parent = holder.iconContainer.getParent();
            if (parent instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) parent;
                if (isInLayoutHierarchy(vg)) {
                    postOutsideLayout(vg, new Runnable() {
                        @Override
                        public void run() {
                            ViewParent p = holder.iconContainer.getParent();
                            if (p instanceof ViewGroup && !isInLayoutHierarchy((View) p)) {
                                ((ViewGroup) p).removeView(holder.iconContainer);
                            }
                        }
                    }, MAX_LAYOUT_DEFERRALS);
                } else {
                    vg.removeView(holder.iconContainer);
                }
            }
        } catch (Throwable t) {
            ReflectHook.logE("teardownLeftIcons failed", t);
        }
    }

    private static void teardownLeftIcons(View statusBarView, Map<View, LeftIconsHolder> holderMap) {
        if (statusBarView == null) return;
        LeftIconsHolder holder = holderMap.remove(statusBarView);
        if (holder == null) return;
        teardownHolder(holder);
    }

    private static void scheduleSetupLeftIcons(
            final ClassLoader cl,
            final FrameLayout statusBar,
            final AtomicReferenceArray<Object> diRefs,
            final HashSet<String> leftIcons,
            final ArrayList<String> leftBlockList,
            final ArrayList<String> keyguardRightBlockList,
            final Set<String> knownBlockedSlots,
            final Map<View, LeftIconsHolder> holderMap,
            final Class<?> statusBarIconViewCls,
            final Field fIconSpacing,
            final Field fIconViewBlocked,
            final Method mIsIconBlocked,
            final Field fIconViewIcon,
            final Field fSbIconDrawableIcon,
            final Field fSbIconLevel,
            final Method mGetSlot
    ) {
        if (statusBar == null) return;
        final int gen;
        synchronized (STATUS_BAR_GEN) {
            if (!PENDING_SETUP.add(statusBar)) return;
            gen = NEXT_SETUP_GEN.getAndIncrement();
            STATUS_BAR_GEN.put(statusBar, gen);
        }
        final WeakReference<FrameLayout> sbRef = new WeakReference<FrameLayout>(statusBar);
        final Runnable clearPending = new Runnable() {
            @Override
            public void run() {
                FrameLayout sb = sbRef.get();
                if (sb == null) return;
                synchronized (STATUS_BAR_GEN) {
                    Integer curGen = STATUS_BAR_GEN.get(sb);
                    if (curGen != null && curGen == gen) {
                        PENDING_SETUP.remove(sb);
                    }
                }
            }
        };
        postOutsideLayout(statusBar, new Runnable() {
            @Override
            public void run() {
                FrameLayout sb = sbRef.get();
                if (sb == null) return;
                synchronized (STATUS_BAR_GEN) {
                    Integer curGen = STATUS_BAR_GEN.get(sb);
                    if (curGen == null || curGen != gen) {
                        return;
                    }
                    PENDING_SETUP.remove(sb);
                }
                Object iconController = diRefs.get(0);
                if (iconController == null || diRefs.get(2) == null) {
                    return;
                }
                setupLeftIconsForHome(
                        cl, sb, diRefs.get(4), iconController, diRefs.get(1), diRefs.get(2),
                        (Method) diRefs.get(3), leftIcons, leftBlockList, keyguardRightBlockList,
                        knownBlockedSlots, holderMap, statusBarIconViewCls, fIconSpacing,
                        fIconViewBlocked, mIsIconBlocked, fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel, mGetSlot
                );
            }
        }, clearPending, MAX_LAYOUT_DEFERRALS);
    }

    @SuppressWarnings("unchecked")
    private static void setupLeftIconsForHome(
            ClassLoader cl,
            FrameLayout mStatusBar,
            Object injector,
            Object iconController,
            Object darkIconDispatcher,
            Object darkIconManagerFactory,
            Method darkIconManagerCreateMethod,
            HashSet<String> leftIcons,
            ArrayList<String> leftBlockList,
            ArrayList<String> keyguardRightBlockList,
            Set<String> knownBlockedSlots,
            Map<View, LeftIconsHolder> holderMap,
            Class<?> statusBarIconViewCls,
            Field fIconSpacing,
            Field fIconViewBlocked,
            Method mIsIconBlocked,
            Field fIconViewIcon,
            Field fSbIconDrawableIcon,
            Field fSbIconLevel,
            Method mGetSlot
    ) {
        if (mStatusBar == null || iconController == null) {
            ReflectHook.logE("[move] setup skipped: statusBar=" + (mStatusBar != null)
                    + " iconController=" + (iconController != null), null);
            return;
        }
        if (!isMainThread() || isInLayoutHierarchy(mStatusBar)) {
            ReflectHook.logI("[move] setup skipped: unsafe thread or in layout");
            return;
        }
        if (Boolean.TRUE.equals(IS_SETTING_UP.get())) return;
        IS_SETTING_UP.set(Boolean.TRUE);
        try {
            // Resolve target LinearLayout anchor BEFORE tearing down or modifying any view hierarchy.
            LinearLayout leftContainer;
            int insertIdx = -1;
            View dualRowLeft = mStatusBar.findViewWithTag("mStatusBarLeftContainer");
            if (dualRowLeft instanceof LinearLayout) {
                leftContainer = (LinearLayout) dualRowLeft;
            } else {
                View leftNotifyContainer = (View) ReflectHook.getObjectFieldSilently(mStatusBar, "mDripStatusBarNotificationIconArea");
                if (leftNotifyContainer == null || !(leftNotifyContainer.getParent() instanceof LinearLayout)) {
                    ReflectHook.logE("[move] no left anchor: mDripStatusBarNotificationIconArea missing or parent not LinearLayout", null);
                    return;
                }
                leftContainer = (LinearLayout) leftNotifyContainer.getParent();
                insertIdx = Math.max(0, leftContainer.indexOfChild(leftNotifyContainer));
            }
            if (isInLayoutHierarchy(leftContainer)) {
                ReflectHook.logI("[move] setup skipped: leftContainer in layout");
                return;
            }

            // Idempotency check: if a live managed container is already mounted inside leftContainer, reuse it.
            LeftIconsHolder existing = holderMap.get(mStatusBar);
            if (existing != null && existing.iconContainer.getParent() == leftContainer) {
                return;
            }
            View existingInLeft = leftContainer.findViewWithTag(LEFT_ICONS_TAG);
            if (existingInLeft != null && existingInLeft != mStatusBar) {
                View ownerKey = findOwnerKey(existingInLeft, holderMap);
                if (ownerKey != null) {
                    LeftIconsHolder ownerHolder = holderMap.get(ownerKey);
                    if (ownerHolder != null && ownerHolder.iconContainer.getParent() == leftContainer) {
                        if (ownerKey != mStatusBar) {
                            holderMap.put(mStatusBar, ownerHolder);
                            holderMap.remove(ownerKey);
                        }
                        return;
                    }
                }
            }

            // Tear down stale instance first (prevents duplicate containers / listeners across configuration or display rebinds)
            teardownLeftIcons(mStatusBar, holderMap);
            View orphan = mStatusBar.findViewWithTag(LEFT_ICONS_TAG);
            while (orphan != null && orphan != mStatusBar && orphan.getParent() instanceof ViewGroup) {
                View ownerKey = findOwnerKey(orphan, holderMap);
                if (ownerKey != null) {
                    teardownLeftIcons(ownerKey, holderMap);
                } else {
                    ViewGroup orphanParent = (ViewGroup) orphan.getParent();
                    if (isInLayoutHierarchy(orphanParent)) {
                        ReflectHook.logI("[move] setup aborted: orphan parent in layout");
                        return;
                    }
                    orphanParent.removeView(orphan);
                }
                View nextOrphan = mStatusBar.findViewWithTag(LEFT_ICONS_TAG);
                if (nextOrphan == orphan) break;
                orphan = nextOrphan;
            }
            View roamOrphan = mStatusBar.findViewWithTag(LEFT_ROAMING_TAG);
            while (roamOrphan != null && roamOrphan != mStatusBar && roamOrphan.getParent() instanceof ViewGroup) {
                ViewGroup rp = (ViewGroup) roamOrphan.getParent();
                if (isInLayoutHierarchy(rp)) {
                    ReflectHook.logI("[move] setup aborted: roaming orphan parent in layout");
                    return;
                }
                rp.removeView(roamOrphan);
                View nextRoam = mStatusBar.findViewWithTag(LEFT_ROAMING_TAG);
                if (nextRoam == roamOrphan) break;
                roamOrphan = nextRoam;
            }

            Class<?> IconsContainer = ReflectHook.findClassIfExists("com.android.systemui.statusbar.views.MiuiStatusIconContainer", cl);
            if (IconsContainer == null) {
                ReflectHook.logE("[move] MiuiStatusIconContainer class not found", null);
                return;
            }
            if (!classDumped) {
                classDumped = true;
                ReflectHook.dumpClassStructure(IconsContainer, "MiuiStatusIconContainer");
            }

            Object containerObj = ReflectHook.newInstanceSilently(IconsContainer, mStatusBar.getContext());
            if (!(containerObj instanceof LinearLayout)) {
                ReflectHook.logE("[move] MiuiStatusIconContainer(Context) instantiation failed", null);
                return;
            }
            LinearLayout iconContainer = (LinearLayout) containerObj;
            iconContainer.setTag(LEFT_ICONS_TAG);
            iconContainer.setOrientation(LinearLayout.HORIZONTAL);
            iconContainer.setGravity(Gravity.CENTER_VERTICAL);
            iconContainer.setClipChildren(false);
            iconContainer.setClipToPadding(false);
            applyUniformIconSpacing(iconContainer, fIconSpacing, "setup");

            ArrayList<String> leftBlockSnapshot;
            synchronized (BLOCK_LIST_LOCK) {
                if (leftBlockList.isEmpty()) {
                    populateBlockListsFromController(cl, mStatusBar, iconController, leftIcons, leftBlockList, keyguardRightBlockList);
                    knownBlockedSlots.clear();
                    knownBlockedSlots.addAll(leftBlockList);
                }
                leftBlockSnapshot = new ArrayList<String>(leftBlockList);
            }

            // Invert direction relative to system direction so icons anchor right next to the clock
            // and grow horizontally toward the center/Super Island side-by-side.
            boolean systemRtl = isSystemLayoutRtl(mStatusBar);
            iconContainer.setLayoutDirection(systemRtl ? View.LAYOUT_DIRECTION_LTR : View.LAYOUT_DIRECTION_RTL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
            lp.gravity = Gravity.CENTER_VERTICAL;
            iconContainer.setLayoutParams(lp);

            if (isInLayoutHierarchy(leftContainer)) {
                ReflectHook.logI("[move] setup aborted before addView: leftContainer in layout");
                return;
            }
            if (insertIdx >= 0) {
                insertIdx = Math.min(insertIdx, leftContainer.getChildCount());
                leftContainer.addView(iconContainer, insertIdx);
            } else {
                leftContainer.addView(iconContainer);
            }

            // Controller wiring is REQUIRED on HyperOS 4.0.4.0 (field-tested): without
            // setAnimatorController the native appear/disappear Folme animations are lost.
            // Bind animatorController & islandController BEFORE addIconGroup so onViewAdded() registers Folme & IslandMonitor.
            Object animatorController = null;
            ReflectHook.callMethodSilently(iconContainer, "setNeedLimitIcon", false);
            animatorController = injector != null ? ReflectHook.getObjectFieldSilently(injector, "animatorController") : null;
            Object islandController = injector != null ? ReflectHook.getObjectFieldSilently(injector, "islandController") : null;
            if (animatorController != null) {
                ReflectHook.callMethodSilently(iconContainer, "setAnimatorController", animatorController);
            }
            ReflectHook.callMethodSilently(iconContainer, "updateLayoutFrom", 0);
            if (islandController != null) {
                ReflectHook.callMethodSilently(iconContainer, "setIslandController", islandController, 0);
            }

            // Apply ignoredSlots BEFORE addIconGroup
            ReflectHook.callMethodSilently(iconContainer, "setIgnoredSlots", new ArrayList<String>(leftBlockSnapshot));

            Object darkIconManager = null;
            Object dispatcher = darkIconDispatcher;
            if (dispatcher == null && injector != null) {
                dispatcher = ReflectHook.getObjectFieldSilently(injector, "darkIconDispatcher");
            }
            if (dispatcher == null) {
                // Proven fallback (used by pengeek): MiuiPhoneStatusBarView.mDarkIconDispatcher
                dispatcher = ReflectHook.getObjectFieldSilently(mStatusBar, "mDarkIconDispatcher");
            }
            if (dispatcher == null) {
                ReflectHook.logE("[move] DarkIconDispatcher not captured", null);
            }
            if (darkIconManagerFactory != null && darkIconManagerCreateMethod != null && dispatcher != null) {
                Class<?> locationCls = ReflectHook.findClassIfExists("com.android.systemui.statusbar.phone.StatusBarLocation", cl);
                Object homeLocation = locationCls != null ? ReflectHook.getStaticObjectFieldSilently(locationCls, "HOME") : null;
                if (homeLocation != null) {
                    try {
                        darkIconManager = darkIconManagerCreateMethod.invoke(darkIconManagerFactory, iconContainer, homeLocation, dispatcher);
                    } catch (Throwable t) {
                        ReflectHook.logE("DarkIconManager factory invoke failed", t);
                    }
                } else {
                    ReflectHook.logE("[move] StatusBarLocation.HOME not found", null);
                }
            } else {
                ReflectHook.logE("[move] DarkIconManager factory missing: factory=" + (darkIconManagerFactory != null)
                        + " createMethod=" + (darkIconManagerCreateMethod != null), null);
            }
            if (darkIconManager == null) {
                if (!isInLayoutHierarchy(leftContainer)) {
                    leftContainer.removeView(iconContainer);
                }
                return;
            }

            // CRITICAL: Populate DarkIconManager.mBlockList BEFORE addIconGroup
            // so non-left slots are never inflated into leftIconsContainer.
            ArrayList<String> managerBlockList = (ArrayList<String>) ReflectHook.getObjectFieldSilently(darkIconManager, "mBlockList");
            if (managerBlockList != null) {
                managerBlockList.clear();
                managerBlockList.addAll(leftBlockSnapshot);
            } else {
                ReflectHook.callMethodSilently(darkIconManager, "setBlockList", new ArrayList<String>(leftBlockSnapshot));
            }

            LeftIconsHolder holder = new LeftIconsHolder(iconContainer, darkIconManager, iconController, injector, animatorController);
            holderMap.put(mStatusBar, holder);

            RoamingLeftController rc = activeRoamingController;
            if (rc != null) {
                ImageView roamingView = new ImageView(mStatusBar.getContext());
                roamingView.setTag(LEFT_ROAMING_TAG);
                roamingView.setScaleType(ImageView.ScaleType.CENTER);
                int roamSize = dpToPxF(mStatusBar, 12.5f);
                roamingView.setImageDrawable(new RoamingGlyphDrawable(roamSize + TRIM_GUARD_PX * 2, roamSize));
                roamingView.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
                roamingView.setVisibility(View.GONE);
                LinearLayout.LayoutParams roamLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                );
                roamLp.gravity = Gravity.CENTER_VERTICAL;
                roamingView.setLayoutParams(roamLp);
                int roamIdx = Math.min(leftContainer.getChildCount(),
                        Math.max(0, leftContainer.indexOfChild(iconContainer) + 1));
                if (!isInLayoutHierarchy(leftContainer)) {
                    leftContainer.addView(roamingView, roamIdx);
                    holder.roamingView = roamingView;
                    holder.darkDispatcher = dispatcher;
                    holder.darkReceiver = rc.attachDarkReceiver(dispatcher, roamingView);
                    ReflectHook.logI("[roam] mounted leftRoamingIcon idx=" + roamIdx
                            + " darkReceiver=" + (holder.darkReceiver != null));
                }
            }

            ReflectHook.callMethodSilently(iconController, "addIconGroup", darkIconManager);

            for (int i = 0; i < iconContainer.getChildCount(); i++) {
                normalizeLeftIconView(iconContainer.getChildAt(i), statusBarIconViewCls,
                        fIconViewBlocked, mIsIconBlocked, fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel, mGetSlot);
            }
            syncLeftGapMargins(iconContainer, holder.roamingView, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
            if (rc != null) {
                rc.syncRoamingView(holder);
            }

            ReflectHook.logI("[move] Attached leftIconsContainer to HomeStatusBarView, parent="
                    + leftContainer.getClass().getSimpleName() + " children=" + leftContainer.getChildCount());
            postStateDump(iconContainer, "attached");
        } finally {
            IS_SETTING_UP.remove();
        }
    }

    public static void install(final ClassLoader cl, final HashSet<String> leftIcons, boolean nativeMode) {
        install(cl, leftIcons, nativeMode, true, true,
                Prefs.DEFAULT_LEFT_ICON_GAP_X10, Prefs.DEFAULT_CLOCK_ICON_GAP_X10);
    }

    public static void install(final ClassLoader cl, final HashSet<String> leftIcons, boolean nativeMode, boolean hideBig5gMode) {
        install(cl, leftIcons, nativeMode, hideBig5gMode, true,
                Prefs.DEFAULT_LEFT_ICON_GAP_X10, Prefs.DEFAULT_CLOCK_ICON_GAP_X10);
    }

    public static void install(
            final ClassLoader cl,
            final HashSet<String> leftIcons,
            boolean nativeMode,
            boolean hideBig5gMode,
            boolean hideHotspotOnIslandMode
    ) {
        install(cl, leftIcons, nativeMode, hideBig5gMode, hideHotspotOnIslandMode,
                Prefs.DEFAULT_LEFT_ICON_GAP_X10, Prefs.DEFAULT_CLOCK_ICON_GAP_X10);
    }

    public static void install(
            final ClassLoader cl,
            final HashSet<String> leftIcons,
            boolean nativeMode,
            boolean hideBig5gMode,
            boolean hideHotspotOnIslandMode,
            int leftGapX10
    ) {
        install(cl, leftIcons, nativeMode, hideBig5gMode, hideHotspotOnIslandMode,
                leftGapX10, Prefs.DEFAULT_CLOCK_ICON_GAP_X10);
    }

    public static void install(
            final ClassLoader cl,
            final HashSet<String> leftIcons,
            boolean nativeMode,
            boolean hideBig5gMode,
            boolean hideHotspotOnIslandMode,
            int leftGapX10,
            int clockGapX10
    ) {
        install(cl, leftIcons, nativeMode, hideBig5gMode, hideHotspotOnIslandMode,
                leftGapX10, clockGapX10, Prefs.DEFAULT_LEFT_ICON_OFFSET_Y_X10);
    }

    @SuppressWarnings("unchecked")
    public static void install(
            final ClassLoader cl,
            final HashSet<String> leftIcons,
            boolean nativeMode,
            boolean hideBig5gMode,
            boolean hideHotspotOnIslandMode,
            int leftGapX10,
            int clockGapX10,
            int leftOffsetYX10
    ) {
        if (cl == null || leftIcons == null || leftIcons.isEmpty()) return;
        nativeCompat = nativeMode;
        islandHideBig5g = hideBig5gMode;
        hotspotHideOnIsland = hideHotspotOnIslandMode;
        leftIconGapX10 = Prefs.clampGapX10(leftGapX10, Prefs.MIN_LEFT_ICON_GAP_X10, Prefs.MAX_LEFT_ICON_GAP_X10);
        clockIconGapX10 = Prefs.clampGapX10(clockGapX10, Prefs.MIN_CLOCK_ICON_GAP_X10, Prefs.MAX_CLOCK_ICON_GAP_X10);
        leftIconOffsetYX10 = Prefs.clampGapX10(leftOffsetYX10, Prefs.MIN_LEFT_ICON_OFFSET_Y_X10, Prefs.MAX_LEFT_ICON_OFFSET_Y_X10);
        hotspotIslandShowing = false;
        hotspotSystemVisible = false;
        ACTIVE_HOTSPOT_ISLANDS.clear();
        LOGGED_ISLAND_EVENTS.clear();
        synchronized (BLOCK_LIST_LOCK) {
            keyguardSnapshotTaken = false;
            RIGHT_BLOCK_LIST_REF.set(null);
        }
        ReflectHook.logI("[init] native compat mode = " + nativeCompat
                + ", islandHideBig5g = " + islandHideBig5g
                + ", hotspotHideOnIsland = " + hotspotHideOnIsland
                + ", leftIconGapX10 = " + leftIconGapX10
                + ", clockIconGapX10 = " + clockIconGapX10
                + ", leftIconOffsetYX10 = " + leftIconOffsetYX10);

        final ArrayList<String> leftBlockList = new ArrayList<String>();
        final ArrayList<String> keyguardRightBlockList = new ArrayList<String>();
        final Set<String> knownBlockedSlots = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
        final Map<View, LeftIconsHolder> holderMap = Collections.synchronizedMap(new WeakHashMap<View, LeftIconsHolder>());
        cachedHolderMap = holderMap;
        // [0]=iconController, [1]=darkIconDispatcher, [2]=factory, [3]=createMethod, [4]=injector
        final AtomicReferenceArray<Object> diRefs = new AtomicReferenceArray<Object>(5);

        // Resolve hot-path reflection handles once so runtime hooks never re-scan classes/methods
        final Class<?> iconsContainerCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.views.MiuiStatusIconContainer", cl);
        final Class<?> displayableCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.StatusIconDisplayable", cl);
        final Class<?> statusBarIconViewCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.StatusBarIconView", cl);
        cachedStatusBarIconViewCls = statusBarIconViewCls;
        final Class<?> statusBarIconCls = ReflectHook.findClassIfExists(
                "com.android.internal.statusbar.StatusBarIcon", cl);
        final Class<?> islandMonitorCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.IslandMonitor$RealContainerIslandMonitor", cl);
        final Class<?> islandControllerCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.StatusBarIslandControllerImpl", cl);
        final Class<?> newStatusIconStateCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.views.NewStatusIconState", cl);
        final Class<?> folmeViewStateCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.anim.MiuiStatusBarFolmeViewState", cl);
        final Class<?> darkIconManagerCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.phone.ui.DarkIconManager", cl);
        final Class<?> modernMobileViewCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.pipeline.mobile.ui.view.ModernStatusBarMobileView", cl);
        final Class<?> modernMobileInjectorCls = ReflectHook.findClassIfExists(
                "com.android.systemui.statusbar.pipeline.mobile.ui.view.ModernStatusBarMobileViewInjector", cl);
        final Method mMobileGetInjector = ReflectHook.resolveMethod(modernMobileViewCls, "getInjector");
        final Field fInjIslandShowing = ReflectHook.resolveField(modernMobileInjectorCls, "islandShowing");
        final Field fInjIslandInWidth = ReflectHook.resolveField(modernMobileInjectorCls, "islandInWidth");

        final Field fIconSpacing = ReflectHook.resolveField(iconsContainerCls, "iconSpacing");
        cachedIconSpacingField = fIconSpacing;
        final Field fBatteryChanged = ReflectHook.resolveField(iconsContainerCls, "batteryChanged");
        cachedBatteryChangedField = fBatteryChanged;
        final Field fIslandWidthChanged = ReflectHook.resolveField(iconsContainerCls, "islandWidthChanged");
        final Field fIslandAnimate = ReflectHook.resolveField(iconsContainerCls, "islandAnimate");
        final Field fIgnoredSlots = ReflectHook.resolveField(iconsContainerCls, "ignoredSlots");
        final Method mGetLayoutFrom = ReflectHook.resolveMethod(iconsContainerCls, "getLayoutFrom");

        final Method mIsIconBlocked = ReflectHook.resolveMethod(displayableCls, "isIconBlocked");
        cachedIsIconBlockedMethod = mIsIconBlocked;
        final Method mGetSlot = ReflectHook.resolveMethod(displayableCls, "getSlot");

        final Field fIconViewBlocked = ReflectHook.resolveField(statusBarIconViewCls, "mBlocked");
        cachedIconViewBlockedField = fIconViewBlocked;
        final Field fIconViewIcon = ReflectHook.resolveField(statusBarIconViewCls, "mIcon");
        final Field fSbIconDrawableIcon = ReflectHook.resolveField(statusBarIconCls, "icon");
        final Field fSbIconLevel = ReflectHook.resolveField(statusBarIconCls, "iconLevel");

        final Field fDarkMgrBlockList = ReflectHook.resolveField(darkIconManagerCls, "mBlockList");

        final Method mMonGetContainer = ReflectHook.resolveMethod(islandMonitorCls, "getContainer");
        final Method mMonSetIslandShowing = ReflectHook.resolveMethod(islandMonitorCls, "setIslandShowing", boolean.class);
        final Method mMonGetIslandController = ReflectHook.resolveMethod(islandMonitorCls, "getIslandController");
        final Method mMonGetIslandWidth = ReflectHook.resolveMethod(islandMonitorCls, "getIslandWidth");
        final Method mMonSetIslandWidth = ReflectHook.resolveMethod(islandMonitorCls, "setIslandWidth", int.class);
        final Method mCtrlSupportTranslation = ReflectHook.resolveMethod(islandControllerCls, "supportIslandTranslation", int.class);
        final Method mCtrlGetTranslationX = ReflectHook.resolveMethod(islandControllerCls, "getTranslationX");

        final Field fOldParentWidth = ReflectHook.resolveField(newStatusIconStateCls, "oldParentWidth");
        final Field fOldViewWidth = ReflectHook.resolveField(newStatusIconStateCls, "oldViewWidth");
        final Method mResetToTranslationX = ReflectHook.resolveMethod(folmeViewStateCls, "resetToTranslationX", float.class, View.class);

        if (leftIcons.contains(Prefs.SLOT_ROAMING)) {
            RoamingLeftController rc = new RoamingLeftController(
                    cl, holderMap, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
            activeRoamingController = rc;
            rc.install();
        } else {
            activeRoamingController = null;
        }

        // 1. Hook Dagger StatusBarIconList factory (in-place mutation of MiuiIconManagerUtils.RIGHT_BLOCK_LIST)
        // HyperOS 4 / Android 17: this factory lives in statusbar.dagger (verified against working pengeek build);
        // statusbar.phone is the pre-Android-16 location, kept as fallback.
        MethodHook slotListHook = new MethodHook() {
            @Override
            protected void after(HookParam param) {
                Object iconList = param.getResult();
                ArrayList<String> allSlotNames = new ArrayList<String>();
                ArrayList<Object> mSlots = iconList != null
                        ? (ArrayList<Object>) ReflectHook.getObjectFieldSilently(iconList, "mSlots")
                        : null;
                if (mSlots != null) {
                    for (Object slot : mSlots) {
                        String name = (String) ReflectHook.getObjectFieldSilently(slot, "mName");
                        if (name != null) allSlotNames.add(name);
                    }
                }
                if (allSlotNames.isEmpty()) {
                    // Fallback (pengeek approach): read config_statusBarIcons from the Context argument.
                    Object[] args = param.getArgs();
                    if (args != null && args.length > 0 && args[0] instanceof android.content.Context) {
                        android.content.res.Resources res = ((android.content.Context) args[0]).getResources();
                        int id = res.getIdentifier("config_statusBarIcons", "array", "com.android.systemui");
                        if (id != 0) {
                            allSlotNames.addAll(Arrays.asList(res.getStringArray(id)));
                        }
                    }
                }
                if (allSlotNames.isEmpty()) {
                    ReflectHook.logE("[init] cannot resolve status bar slot names", null);
                    return;
                }
                updateBlockListsAndKnown(cl, allSlotNames, leftIcons, leftBlockList, keyguardRightBlockList, knownBlockedSlots);
            }
        };
        boolean slotFactoryHooked = ReflectHook.hookAllMethodsSilently(
                "com.android.systemui.statusbar.dagger.CentralSurfacesDependenciesModule_ProvideStatusBarIconListFactory",
                cl,
                "provideStatusBarIconList",
                slotListHook
        );
        if (!slotFactoryHooked) {
            slotFactoryHooked = ReflectHook.hookAllMethodsSilently(
                    "com.android.systemui.statusbar.phone.CentralSurfacesDependenciesModule_ProvideStatusBarIconListFactory",
                    cl,
                    "provideStatusBarIconList",
                    slotListHook
            );
        }

        // Legacy constructor fallback
        if (!slotFactoryHooked) {
            Class<?> iconListCls = ReflectHook.findClassIfExists("com.android.systemui.statusbar.phone.ui.StatusBarIconList", cl);
            ReflectHook.hookConstructorSilently(iconListCls, new Class<?>[]{String[].class}, new MethodHook() {
                @Override
                protected void before(HookParam param) {
                    String[] arr = (String[]) param.getArgs()[0];
                    if (arr == null) return;
                    updateBlockListsAndKnown(cl, Arrays.asList(arr), leftIcons, leftBlockList, keyguardRightBlockList, knownBlockedSlots);
                }
            });
        }

        // 2. Dynamic slot allowlist guard (O(1) fast path for already-known blocked slots)
        ReflectHook.hookMethodSilently(
                "com.android.systemui.statusbar.phone.ui.StatusBarIconList",
                cl,
                "findOrInsertSlot",
                String.class,
                new MethodHook() {
                    @Override
                    protected void after(HookParam param) {
                        final String slotName = (String) param.getArgs()[0];
                        if (slotName == null || leftIcons.contains(slotName) || knownBlockedSlots.contains(slotName)) {
                            return;
                        }
                        synchronized (BLOCK_LIST_LOCK) {
                            if (knownBlockedSlots.contains(slotName)) {
                                return;
                            }
                            knownBlockedSlots.add(slotName);
                            if (!leftBlockList.contains(slotName)) {
                                leftBlockList.add(slotName);
                            }
                        }
                        final List<LeftIconsHolder> holdersSnapshot;
                        synchronized (holderMap) {
                            holdersSnapshot = new ArrayList<LeftIconsHolder>(holderMap.values());
                        }
                        Runnable applyToHolders = new Runnable() {
                            @Override
                            public void run() {
                                for (LeftIconsHolder holder : holdersSnapshot) {
                                    if (holder == null) continue;
                                    ArrayList<String> mgrBlock = fDarkMgrBlockList != null
                                            ? (ArrayList<String>) ReflectHook.getFieldValueSilently(fDarkMgrBlockList, holder.darkIconManager)
                                            : (ArrayList<String>) ReflectHook.getObjectFieldSilently(holder.darkIconManager, "mBlockList");
                                    if (mgrBlock != null && !mgrBlock.contains(slotName)) {
                                        mgrBlock.add(slotName);
                                    }
                                    List<String> ignoredSlots = fIgnoredSlots != null
                                            ? (List<String>) ReflectHook.getFieldValueSilently(fIgnoredSlots, holder.iconContainer)
                                            : (List<String>) ReflectHook.getObjectFieldSilently(holder.iconContainer, "ignoredSlots");
                                    if (ignoredSlots != null && !ignoredSlots.contains(slotName)) {
                                        ignoredSlots.add(slotName);
                                    }
                                }
                            }
                        };
                        if (isMainThread()) {
                            applyToHolders.run();
                        } else {
                            postOutsideLayout(null, applyToHolders, 0);
                        }
                    }
                }
        );

        // 2b. Diagnostic (debug mode ONLY, filtered to leftIcons slots only so normal runs have zero overhead)
        if (ReflectHook.debug) {
            MethodHook iconChangeHook = new MethodHook() {
                @Override
                protected void after(HookParam param) {
                    if (!ReflectHook.debug) return;
                    Object[] args = param.getArgs();
                    String slot = (args != null && args.length > 0 && args[0] instanceof String) ? (String) args[0] : "?";
                    if (!leftIcons.contains(slot)) return;
                    String name = param.getMember().getName();
                    ReflectHook.logD("[icon] " + name + " slot=" + slot);
                    synchronized (holderMap) {
                        for (LeftIconsHolder h : holderMap.values()) {
                            if (h != null) postStateDump(h.iconContainer, name + " " + slot);
                        }
                    }
                }
            };
            for (String implName : new String[]{
                    "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl",
                    "com.android.systemui.statusbar.phone.StatusBarIconControllerImpl"}) {
                Class<?> implCls = ReflectHook.findClassIfExists(implName, cl);
                if (implCls == null) continue;
                ReflectHook.hookAllMethodsSilently(implCls, "setIcon", iconChangeHook);
                ReflectHook.hookAllMethodsSilently(implCls, "removeIcon", iconChangeHook);
                break;
            }
        }

        // 3. Dynamically capture Dagger DI instances.
        // HyperOS 4 / Android 17 (verified against working pengeek build): the StatusBarRoot composable lives in
        // pipeline.shared.ui.composable, and the DI objects (StatusBarIconController / DarkIconDispatcher /
        // DarkIconManager SwitchingProvider) are captured as fields of the desugared content lambda
        // StatusBarRootKt$$ExternalSyntheticLambdaN. The lambda returns the status bar FrameLayout, so its
        // after-hook is also the correct point to attach the left container (bind() has already run inside it).
        final Class<?> iconControllerCls = ReflectHook.findClassIfExists("com.android.systemui.statusbar.phone.ui.StatusBarIconController", cl);
        final Class<?> darkDispatcherCls = ReflectHook.findClassIfExists("com.android.systemui.plugins.DarkIconDispatcher", cl);

        MethodHook lambdaHook = new MethodHook() {
            @Override
            protected void after(HookParam param) {
                if (diRefs.get(0) == null || diRefs.get(1) == null || diRefs.get(2) == null) {
                    captureDiFromFields(param.getThisObject(), diRefs, cl);
                }
                Object result = param.getResult();
                if (!(result instanceof FrameLayout)) return;
                FrameLayout statusBar = (FrameLayout) result;
                Object injObj = diRefs.get(4);
                if (injObj != null) {
                    Object injSb = ReflectHook.getObjectFieldSilently(injObj, "mStatusBar");
                    if (injSb instanceof FrameLayout && isSameOrDescendant(statusBar, (View) injSb)) {
                        statusBar = (FrameLayout) injSb;
                    }
                }
                LeftIconsHolder existing = holderMap.get(statusBar);
                if (existing != null && existing.iconContainer.getParent() != null) return;
                if (diRefs.get(0) == null || diRefs.get(2) == null) return;
                ReflectHook.logI("[exec] StatusBarRoot content lambda returned statusBar view; attaching left icons");
                scheduleSetupLeftIcons(
                        cl, statusBar, diRefs, leftIcons, leftBlockList, keyguardRightBlockList,
                        knownBlockedSlots, holderMap, statusBarIconViewCls, fIconSpacing,
                        fIconViewBlocked, mIsIconBlocked, fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel, mGetSlot
                );
            }
        };
        boolean lambdaHooked = false;
        for (int n = 0; n <= 9; n++) {
            String lambdaName = "com.android.systemui.statusbar.pipeline.shared.ui.composable.StatusBarRootKt$$ExternalSyntheticLambda" + n;
            Class<?> lambdaCls = ReflectHook.findClassIfExists(lambdaName, cl);
            if (lambdaCls == null) continue;
            // Only hook lambdas that actually capture the DI objects we need.
            boolean capturesDi = ReflectHook.findFieldByTypeName(lambdaCls, "StatusBarIconController") != null
                    || ReflectHook.findFieldByTypeName(lambdaCls, "DarkIconDispatcher") != null
                    || ReflectHook.findFieldByTypeName(lambdaCls, "SwitchingProvider") != null;
            if (!capturesDi) continue;
            if (ReflectHook.hookAllMethodsSilently(lambdaCls, "invoke", lambdaHook)) {
                lambdaHooked = true;
                ReflectHook.logI("[register] DI capture lambda hooked: " + lambdaName);
            }
        }
        if (!lambdaHooked) {
            ReflectHook.logE("[register] no StatusBarRootKt content lambda found; relying on binder fallback", null);
        }

        // Legacy fallback (pre-Android-16 location): capture DI from StatusBarRoot arguments directly.
        ReflectHook.hookAllMethodsSilently(
                "com.android.systemui.statusbar.core.StatusBarRootKt",
                cl,
                "StatusBarRoot",
                new MethodHook() {
                    @Override
                    protected void before(HookParam param) {
                        Object[] args = param.getArgs();
                        if (args == null) return;
                        for (Object arg : args) {
                            if (arg == null) continue;
                            if (diRefs.get(0) == null && iconControllerCls != null && iconControllerCls.isInstance(arg)) {
                                diRefs.compareAndSet(0, null, arg);
                            } else if (diRefs.get(1) == null && darkDispatcherCls != null && darkDispatcherCls.isInstance(arg)) {
                                diRefs.compareAndSet(1, null, arg);
                            } else if (diRefs.get(2) == null) {
                                Method createM = findDarkIconManagerCreateMethod(arg.getClass(), cl);
                                if (createM != null) {
                                    diRefs.compareAndSet(3, null, createM);
                                    diRefs.compareAndSet(2, null, arg);
                                }
                            }
                        }
                    }
                }
        );

        // Backup capture of StatusBarIconController from HomeStatusBarIconBlockListBinder.bind
        ReflectHook.hookAllMethodsSilently(
                "com.android.systemui.statusbar.pipeline.shared.ui.binder.HomeStatusBarIconBlockListBinder",
                cl,
                "bind",
                new MethodHook() {
                    @Override
                    protected void before(HookParam param) {
                        Object[] args = param.getArgs();
                        if (args != null && args.length >= 4 && args[3] != null && diRefs.get(0) == null) {
                            diRefs.compareAndSet(0, null, args[3]);
                        }
                    }
                }
        );

        // 4. Bind / Unbind lifecycle on HomeStatusBarViewBinderImpl & HomeStatusBarViewBinderInjector
        ReflectHook.hookAllMethodsSilently(
                "com.android.systemui.statusbar.pipeline.shared.ui.binder.HomeStatusBarViewBinderImpl",
                cl,
                "bind",
                new MethodHook() {
                    @Override
                    protected void after(HookParam param) {
                        Object[] args = param.getArgs();
                        if (args == null || args.length == 0 || !(args[0] instanceof FrameLayout)) return;
                        FrameLayout mStatusBar = (FrameLayout) args[0];
                        Object injector = ReflectHook.getObjectFieldSilently(param.getThisObject(), "mInjector");
                        if (injector != null) {
                            diRefs.set(4, injector);
                        }
                        // Primary attach happens in the StatusBarRoot content lambda after-hook (bind runs
                        // inside that lambda, so DI refs are not yet captured here on first bind).
                        // This covers re-binds where DI refs are already available.
                        LeftIconsHolder existing = holderMap.get(mStatusBar);
                        if (existing != null && existing.iconContainer.getParent() != null) return;
                        if (diRefs.get(0) == null || diRefs.get(2) == null) {
                            ReflectHook.logI("[exec] HomeStatusBarViewBinderImpl.bind fired; DI not ready yet, waiting for lambda hook");
                            return;
                        }
                        scheduleSetupLeftIcons(
                                cl,
                                mStatusBar,
                                diRefs,
                                leftIcons,
                                leftBlockList,
                                keyguardRightBlockList,
                                knownBlockedSlots,
                                holderMap,
                                statusBarIconViewCls,
                                fIconSpacing,
                                fIconViewBlocked,
                                mIsIconBlocked,
                                fIconViewIcon,
                                fSbIconDrawableIcon,
                                fSbIconLevel,
                                mGetSlot
                        );
                    }
                }
        );

        ReflectHook.hookAllMethodsSilently(
                "com.android.systemui.statusbar.pipeline.shared.ui.binder.HomeStatusBarViewBinderInjector",
                cl,
                "onUnbind",
                new MethodHook() {
                    @Override
                    protected void before(HookParam param) {
                        Object sbObj = ReflectHook.getObjectFieldSilently(param.getThisObject(), "mStatusBar");
                        if (!(sbObj instanceof View)) return;
                        View mStatusBar = (View) sbObj;
                        // Cancel any pending deferred setup for this status bar instance.
                        synchronized (STATUS_BAR_GEN) {
                            STATUS_BAR_GEN.put(mStatusBar, NEXT_SETUP_GEN.getAndIncrement());
                            PENDING_SETUP.remove(mStatusBar);
                        }
                        final LeftIconsHolder holder = holderMap.remove(mStatusBar);
                        if (holder != null) {
                            postOutsideLayout(holder.iconContainer, new Runnable() {
                                @Override
                                public void run() {
                                    teardownHolder(holder);
                                }
                            }, MAX_LAYOUT_DEFERRALS);
                        }
                    }
                }
        );

        // Sync visibility with HomeStatusBarViewBinderInjector hide/show.
        // Proven approach (pengeek): toggle container visibility directly unless the control panel is expanding.
        ReflectHook.hookMethodSilently(
                "com.android.systemui.statusbar.pipeline.shared.ui.binder.HomeStatusBarViewBinderInjector",
                cl,
                "hideEndSideContent",
                boolean.class,
                new MethodHook() {
                    @Override
                    protected void after(HookParam param) {
                        syncLeftContainerVisibility(param.getThisObject(), View.INVISIBLE, holderMap);
                    }
                }
        );

        ReflectHook.hookMethodSilently(
                "com.android.systemui.statusbar.pipeline.shared.ui.binder.HomeStatusBarViewBinderInjector",
                cl,
                "showEndSideContent",
                boolean.class,
                new MethodHook() {
                    @Override
                    protected void after(HookParam param) {
                        syncLeftContainerVisibility(param.getThisObject(), View.VISIBLE, holderMap);
                    }
                }
        );

        // Keep direction, iconSpacing, & animation controller synced on attach
        ReflectHook.hookMethodSilently(
                "com.android.systemui.statusbar.phone.MiuiPhoneStatusBarView",
                cl,
                "onAttachedToWindow",
                new MethodHook() {
                    @Override
                    protected void after(HookParam param) {
                        Object self = param.getThisObject();
                        if (!(self instanceof FrameLayout)) return;
                        final FrameLayout mStatusBar = (FrameLayout) self;
                        final LeftIconsHolder holder = holderMap.get(mStatusBar);
                        if (holder != null) {
                            applyUniformIconSpacing(holder.iconContainer, fIconSpacing, "attachedToWindow");
                            Runnable syncAttach = new Runnable() {
                                @Override
                                public void run() {
                                    boolean systemRtl = isSystemLayoutRtl(mStatusBar);
                                    int targetDir = systemRtl ? View.LAYOUT_DIRECTION_LTR : View.LAYOUT_DIRECTION_RTL;
                                    if (holder.iconContainer.getLayoutDirection() != targetDir) {
                                        holder.iconContainer.setLayoutDirection(targetDir);
                                    }
                                    applyUniformIconSpacing(holder.iconContainer, fIconSpacing, "attachedToWindow");
                                    if (holder.animatorController != null) {
                                        ReflectHook.callMethodSilently(holder.iconContainer, "setAnimatorController", holder.animatorController);
                                    }
                                    ReflectHook.callMethodSilently(holder.iconContainer, "updateLayoutFrom", 0);
                                }
                            };
                            if (!isMainThread() || isInLayoutHierarchy(mStatusBar)) {
                                postOutsideLayout(mStatusBar, syncAttach, MAX_LAYOUT_DEFERRALS);
                            } else {
                                syncAttach.run();
                            }
                        }
                    }
                }
        );

        // 4b. Keep leftIconsContainer spacing/direction uniform, optically trim added/updated
        // child drawables outside measure/layout, and keep container padding at 0 px.
        if (iconsContainerCls != null) {
            MethodHook dimensSanitizeHook = new MethodHook() {
                @Override
                protected void after(HookParam param) {
                    Object self = param.getThisObject();
                    if (!(self instanceof LinearLayout)) return;
                    final LinearLayout c = (LinearLayout) self;
                    if (!isLeftContainer(c)) return;
                    applyUniformIconSpacing(c, fIconSpacing, param.getMember().getName());
                    boolean systemRtl = isSystemLayoutRtl(c);
                    final int targetDir = systemRtl ? View.LAYOUT_DIRECTION_LTR : View.LAYOUT_DIRECTION_RTL;
                    boolean needDir = c.getLayoutDirection() != targetDir;
                    boolean needPadReset = c.getPaddingStart() != 0 || c.getPaddingEnd() != 0
                            || c.getPaddingTop() != 0 || c.getPaddingBottom() != 0;
                    if (!needDir && !needPadReset) return;
                    Runnable sanitize = new Runnable() {
                        @Override
                        public void run() {
                            if (!isLeftContainer(c)) return;
                            boolean rtlNow = isSystemLayoutRtl(c);
                            int dirNow = rtlNow ? View.LAYOUT_DIRECTION_LTR : View.LAYOUT_DIRECTION_RTL;
                            if (c.getLayoutDirection() != dirNow) {
                                c.setLayoutDirection(dirNow);
                            }
                            if (c.getPaddingStart() != 0 || c.getPaddingEnd() != 0
                                    || c.getPaddingTop() != 0 || c.getPaddingBottom() != 0) {
                                c.setPaddingRelative(0, 0, 0, 0);
                            }
                        }
                    };
                    if (!isMainThread() || isInLayoutHierarchy(c)) {
                        postOutsideLayout(c, sanitize, MAX_LAYOUT_DEFERRALS);
                    } else {
                        sanitize.run();
                    }
                }
            };
            HashSet<String> hookedReloadNames = new HashSet<String>();
            for (Method m : iconsContainerCls.getDeclaredMethods()) {
                String mName = m.getName();
                if (mName.startsWith("reloadDimens") && hookedReloadNames.add(mName)) {
                    ReflectHook.hookAllMethodsSilently(iconsContainerCls, mName, dimensSanitizeHook);
                }
            }
            ReflectHook.hookMethodSilently(iconsContainerCls, "onConfigurationChanged", Configuration.class, dimensSanitizeHook);

            ReflectHook.hookMethodSilently(
                    iconsContainerCls,
                    "onMeasure",
                    int.class,
                    int.class,
                    new MethodHook(XposedInterface.PRIORITY_LOWEST) {
                        @Override
                        protected void before(HookParam param) {
                            Object self = param.getThisObject();
                            if (!(self instanceof LinearLayout) || !isLeftContainer((View) self)) return;
                            LinearLayout c = (LinearLayout) self;
                            applyUniformIconSpacing(c, fIconSpacing, "onMeasure");
                            if (c.getParent() == null) return;
                            boolean needsDefer = c.getPaddingStart() != 0 || c.getPaddingEnd() != 0
                                    || c.getPaddingTop() != 0 || c.getPaddingBottom() != 0;
                            if (!needsDefer) {
                                int count = c.getChildCount();
                                for (int i = 0; i < count; i++) {
                                    if (shouldNormalizeChild(c.getChildAt(i), statusBarIconViewCls,
                                            fIconViewBlocked, mIsIconBlocked)) {
                                        needsDefer = true;
                                        break;
                                    }
                                }
                            }
                            if (needsDefer) {
                                // Defer drawable wrapping, lp mutation, and padding reset out of onMeasure
                                // so requestLayout() is never triggered mid-traversal.
                                scheduleNormalizeContainer(c, statusBarIconViewCls,
                                        fIconViewBlocked, mIsIconBlocked,
                                        fIconViewIcon, fSbIconDrawableIcon, fSbIconLevel, mGetSlot);
                            }
                            boolean systemRtl = isSystemLayoutRtl(c);
                            boolean hasLeft = hasVisibleLeftIcon(c, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
                            int wantContainerMargin = hasLeft ? getClockIconGapPx(c) : 0;
                            int wantIcLeft = systemRtl ? 0 : wantContainerMargin;
                            int wantIcRight = systemRtl ? wantContainerMargin : 0;
                            boolean needMarginSync = false;
                            float wantOffsetYPx = getLeftIconOffsetYPx(c);
                            if (Math.abs(c.getTranslationY() - wantOffsetYPx) > 0.2f) {
                                needMarginSync = true;
                            }
                            ViewGroup.LayoutParams icLp = c.getLayoutParams();
                            if (!needMarginSync && icLp instanceof ViewGroup.MarginLayoutParams) {
                                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) icLp;
                                if (mlp.isMarginRelative() || mlp.leftMargin != wantIcLeft || mlp.rightMargin != wantIcRight) {
                                    needMarginSync = true;
                                }
                            }
                            ImageView rvFound = null;
                            LeftIconsHolder holder = findHolderForContainer(c, holderMap);
                            if (holder != null && holder.roamingView != null && holder.roamingView.getParent() != null) {
                                rvFound = holder.roamingView;
                            } else {
                                ViewParent parent = c.getParent();
                                if (parent instanceof ViewGroup) {
                                    View rvObj = ((ViewGroup) parent).findViewWithTag(LEFT_ROAMING_TAG);
                                    if (rvObj instanceof ImageView) {
                                        rvFound = (ImageView) rvObj;
                                    }
                                }
                            }
                            if (!needMarginSync && rvFound != null && rvFound.getVisibility() == View.VISIBLE) {
                                int wantRoamGap = hasLeft ? getLeftIconSpacingPx(c) : getClockIconGapPx(c);
                                if (needsRoamingGapSync(rvFound, wantRoamGap, systemRtl)
                                        || Math.abs(rvFound.getTranslationY() - wantOffsetYPx) > 0.2f) {
                                    needMarginSync = true;
                                }
                            }
                            if (needMarginSync) {
                                final LinearLayout ic = c;
                                final ImageView rv = rvFound;
                                postOutsideLayout(ic, new Runnable() {
                                    @Override
                                    public void run() {
                                        if (ic.getParent() != null) {
                                            syncLeftGapMargins(ic, rv, statusBarIconViewCls, fIconViewBlocked, mIsIconBlocked);
                                        }
                                    }
                                }, MAX_LAYOUT_DEFERRALS);
                            }
                        }

                        @Override
                        protected void after(HookParam param) {
                            if (!ReflectHook.debug) return;
                            Object self = param.getThisObject();
                            if (self instanceof LinearLayout && isLeftContainer((View) self)) {
                                LinearLayout c = (LinearLayout) self;
                                ReflectHook.logD("[diag] native onMeasure w=" + c.getMeasuredWidth()
                                        + " h=" + c.getMeasuredHeight()
                                        + " padEnd=" + c.getPaddingEnd()
                                        + " iconSpacing=" + ReflectHook.getIntFieldSilently(c, "iconSpacing", -1)
                                        + " children=" + c.getChildCount());
                            }
                        }
                    }
            );
        }

        // 5. Super Island automatic avoidance for leftIconsContainer & leftRoamingIcon (left-side mirror geometry).
        // Experimental mode only: in native compat mode the stock container handles avoidance itself.
        final ThreadLocal<int[]> locBufTl = new ThreadLocal<int[]>() {
            @Override
            protected int[] initialValue() {
                return new int[2];
            }
        };
        final ThreadLocal<int[]> roamLocBufTl = new ThreadLocal<int[]>() {
            @Override
            protected int[] initialValue() {
                return new int[2];
            }
        };
        if (!nativeCompat && islandMonitorCls != null) ReflectHook.hookMethodSilently(
                islandMonitorCls,
                "updateContainerSize",
                Rect.class,
                boolean.class,
                boolean.class,
                new MethodHook() {
                    @Override
                    protected void before(HookParam param) {
                        final Object monitor = param.getThisObject();
                        Object containerObj;
                        try {
                            containerObj = mMonGetContainer != null
                                    ? mMonGetContainer.invoke(monitor)
                                    : ReflectHook.callMethodQuietly(monitor, "getContainer");
                        } catch (Throwable ignored) {
                            return;
                        }
                        if (!(containerObj instanceof LinearLayout)) return;
                        final LinearLayout container = (LinearLayout) containerObj;
                        if (!isLeftContainer(container)) return;

                        final Rect islandRectArg = (Rect) param.getArgs()[0];
                        final Rect islandRect = islandRectArg != null ? new Rect(islandRectArg) : null;
                        final boolean animate = (boolean) param.getArgs()[1];
                        final boolean requestLayout = (boolean) param.getArgs()[2];

                        Runnable applyIsland = new Runnable() {
                            @Override
                            public void run() {
                                if (!isLeftContainer(container)) return;
                                boolean showing = (islandRect != null && !islandRect.isEmpty());
                                try {
                                    if (mMonSetIslandShowing != null) {
                                        mMonSetIslandShowing.invoke(monitor, showing);
                                    } else {
                                        ReflectHook.callMethodSilently(monitor, "setIslandShowing", showing);
                                    }
                                } catch (Throwable ignored) {
                                }

                                int newWidth = -1;
                                int containerWidth = container.getWidth();
                                int pad = 0;
                                int tx = 0;
                                int containerLocX = 0;
                                boolean parentRtl = isSystemLayoutRtl(container);
                                if (showing) {
                                    int[] locBuf = locBufTl.get();
                                    getLocationNoTransform(container, locBuf);
                                    containerLocX = locBuf[0];
                                    try {
                                        Resources res = container.getResources();
                                        int resId = islandPadResId;
                                        if (resId == -1) {
                                            resId = res.getIdentifier("status_bar_island_padding", "dimen", container.getContext().getPackageName());
                                            islandPadResId = resId;
                                        }
                                        if (resId > 0) {
                                            pad = res.getDimensionPixelSize(resId);
                                        }
                                    } catch (Throwable ignored) {
                                    }

                                    try {
                                        Object islandController = mMonGetIslandController != null
                                                ? mMonGetIslandController.invoke(monitor)
                                                : ReflectHook.callMethodQuietly(monitor, "getIslandController");
                                        if (islandController != null) {
                                            Object fromObj = mGetLayoutFrom != null
                                                    ? mGetLayoutFrom.invoke(container)
                                                    : ReflectHook.callMethodQuietly(container, "getLayoutFrom");
                                            int from = (fromObj instanceof Integer) ? (Integer) fromObj : 0;
                                            Object supportObj = mCtrlSupportTranslation != null
                                                    ? mCtrlSupportTranslation.invoke(islandController, from)
                                                    : ReflectHook.callMethodQuietly(islandController, "supportIslandTranslation", from);
                                            if (Boolean.TRUE.equals(supportObj)) {
                                                Object txObj = mCtrlGetTranslationX != null
                                                        ? mCtrlGetTranslationX.invoke(islandController)
                                                        : ReflectHook.callMethodQuietly(islandController, "getTranslationX");
                                                if (txObj instanceof Integer) {
                                                    tx = (Integer) txObj;
                                                }
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                    }

                                    if (containerWidth > 0) {
                                        if (!parentRtl) {
                                            newWidth = (containerLocX + containerWidth) - (islandRect.left - pad) - tx;
                                        } else {
                                            newWidth = (islandRect.right + pad) - containerLocX + tx;
                                        }
                                        if (newWidth <= 0) {
                                            newWidth = -1;
                                        }
                                    }
                                }

                                updateRoamingIslandAvoidance(
                                        container,
                                        holderMap,
                                        showing,
                                        islandRect,
                                        pad,
                                        tx,
                                        containerLocX,
                                        containerWidth,
                                        newWidth,
                                        parentRtl,
                                        roamLocBufTl.get(),
                                        statusBarIconViewCls,
                                        fIconViewBlocked,
                                        mIsIconBlocked
                                );

                                int oldWidth = -1;
                                try {
                                    Object oldWidthObj = mMonGetIslandWidth != null
                                            ? mMonGetIslandWidth.invoke(monitor)
                                            : ReflectHook.callMethodQuietly(monitor, "getIslandWidth");
                                    if (oldWidthObj instanceof Integer) {
                                        oldWidth = (Integer) oldWidthObj;
                                    }
                                } catch (Throwable ignored) {
                                }
                                if (ReflectHook.debug) {
                                    ReflectHook.logD("[diag] island updateContainerSize: showing=" + showing
                                            + " containerW=" + containerWidth + " newWidth=" + newWidth
                                            + " oldWidth=" + oldWidth + " islandRect=" + islandRect);
                                }
                                if (newWidth != oldWidth) {
                                    try {
                                        if (mMonSetIslandWidth != null) {
                                            mMonSetIslandWidth.invoke(monitor, newWidth);
                                        } else {
                                            ReflectHook.callMethodSilently(monitor, "setIslandWidth", newWidth);
                                        }
                                        if (fIslandWidthChanged != null) {
                                            fIslandWidthChanged.setBoolean(container, true);
                                        } else {
                                            ReflectHook.setBooleanFieldSilently(container, "islandWidthChanged", true);
                                        }
                                        if (fIslandAnimate != null) {
                                            fIslandAnimate.setBoolean(container, animate);
                                        } else {
                                            ReflectHook.setBooleanFieldSilently(container, "islandAnimate", animate);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    if (requestLayout) {
                                        if (isInLayoutHierarchy(container)) {
                                            postOutsideLayout(container, new Runnable() {
                                                @Override
                                                public void run() {
                                                    if (container.getParent() != null) {
                                                        container.requestLayout();
                                                    }
                                                }
                                            }, MAX_LAYOUT_DEFERRALS);
                                        } else {
                                            container.requestLayout();
                                        }
                                    }
                                }
                            }
                        };
                        if (!isMainThread()) {
                            postOutsideLayout(container, applyIsland, MAX_LAYOUT_DEFERRALS);
                        } else {
                            applyIsland.run();
                        }
                        param.returnAndSkip(null);
                    }
                }
        );

        // 6. Native Folme animation fixes for inverted LayoutDirection (experimental mode only)
        if (!nativeCompat && newStatusIconStateCls != null) {
        ReflectHook.hookMethodSilently(
                newStatusIconStateCls,
                "correctTranslationX",
                int.class,
                View.class,
                new MethodHook() {
                    @Override
                    protected void before(HookParam param) {
                        View view = (View) param.getArgs()[1];
                        if (view == null) return;
                        ViewParent p = view.getParent();
                        if (!(p instanceof View) || !isLeftContainer((View) p)) return;
                        View parent = (View) p;

                        int newParentWidth = (int) param.getArgs()[0];
                        boolean systemRtl = isSystemLayoutRtl(parent);
                        int delta = 0;
                        try {
                            if (systemRtl) {
                                int oldParentWidth = fOldParentWidth != null
                                        ? fOldParentWidth.getInt(param.getThisObject())
                                        : ReflectHook.getIntFieldSilently(param.getThisObject(), "oldParentWidth", newParentWidth);
                                delta = newParentWidth - oldParentWidth;
                            } else if (modernMobileViewCls != null && modernMobileViewCls.isInstance(view)) {
                                int oldViewWidth = fOldViewWidth != null
                                        ? fOldViewWidth.getInt(param.getThisObject())
                                        : ReflectHook.getIntFieldSilently(param.getThisObject(), "oldViewWidth", view.getWidth());
                                delta = oldViewWidth - view.getWidth();
                            }
                            if (delta != 0) {
                                if (mResetToTranslationX != null) {
                                    mResetToTranslationX.invoke(null, (float) delta, view);
                                } else if (folmeViewStateCls != null) {
                                    ReflectHook.callStaticMethodSilently(folmeViewStateCls, "resetToTranslationX", (float) delta, view);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        param.returnAndSkip(null);
                    }
                }
        );
        }

        // Always keep iconSpacing uniform on onLayout; set batteryChanged=true only when bounds changed
        if (iconsContainerCls != null) ReflectHook.hookMethodSilently(
                iconsContainerCls,
                "onLayout",
                boolean.class,
                int.class,
                int.class,
                int.class,
                int.class,
                new MethodHook(XposedInterface.PRIORITY_LOWEST) {
                    @Override
                    protected void before(HookParam param) {
                        Object self = param.getThisObject();
                        if (!(self instanceof LinearLayout)) return;
                        LinearLayout container = (LinearLayout) self;
                        if (!isLeftContainer(container)) return;
                        boolean spacingChanged = applyUniformIconSpacing(container, fIconSpacing, "onLayout");
                        if (spacingChanged || (!nativeCompat && Boolean.TRUE.equals(param.getArgs()[0]))) {
                            markBatteryChanged(container, fBatteryChanged);
                        }
                    }

                    @Override
                    protected void after(HookParam param) {
                        Object self = param.getThisObject();
                        if (!(self instanceof LinearLayout)) return;
                        LinearLayout container = (LinearLayout) self;
                        if (isLeftContainer(container)) {
                            if (!nativeCompat && Boolean.TRUE.equals(param.getArgs()[0])) {
                                LeftIconsHolder holder = findHolderForContainer(container, holderMap);
                                if (holder != null && holder.lastIslandShowing && holder.lastIslandRect != null
                                        && !holder.lastIslandRect.isEmpty()) {
                                    int[] locBuf = locBufTl.get();
                                    getLocationNoTransform(container, locBuf);
                                    boolean parentRtl = isSystemLayoutRtl(container);
                                    int cw = container.getWidth();
                                    int newW = -1;
                                    if (cw > 0) {
                                        newW = !parentRtl
                                                ? ((locBuf[0] + cw) - (holder.lastIslandRect.left - holder.lastIslandPad) - holder.lastIslandTx)
                                                : ((holder.lastIslandRect.right + holder.lastIslandPad) - locBuf[0] + holder.lastIslandTx);
                                        if (newW <= 0) newW = -1;
                                    }
                                    updateRoamingIslandAvoidance(
                                            container,
                                            holderMap,
                                            true,
                                            holder.lastIslandRect,
                                            holder.lastIslandPad,
                                            holder.lastIslandTx,
                                            locBuf[0],
                                            cw,
                                            newW,
                                            parentRtl,
                                            roamLocBufTl.get(),
                                            statusBarIconViewCls,
                                            fIconViewBlocked,
                                            mIsIconBlocked
                                    );
                                }
                            }
                            return;
                        }
                        if (!islandHideBig5g) return;
                        applyRightMobileIslandOrder(
                                container,
                                modernMobileViewCls,
                                mMobileGetInjector,
                                fInjIslandShowing,
                                fInjIslandInWidth
                        );
                    }
                }
        );

        // 7. Restore right-side blocklist on lockscreen (KeyguardStatusBarViewController)
        ReflectHook.hookMethodSilently(
                "com.android.systemui.statusbar.phone.KeyguardStatusBarViewController",
                cl,
                "onViewAttached",
                new MethodHook() {
                    @Override
                    protected void after(HookParam param) {
                        final Object kgView = ReflectHook.getObjectFieldSilently(param.getThisObject(), "mView");
                        if (kgView == null) return;
                        final Object mTintedIconManager = ReflectHook.getObjectFieldSilently(kgView, "mTintedIconManager");
                        if (mTintedIconManager == null) return;
                        final ArrayList<String> mBlockList = (ArrayList<String>) ReflectHook.getObjectFieldSilently(mTintedIconManager, "mBlockList");
                        if (mBlockList == null) return;
                        final ArrayList<String> snapshot;
                        synchronized (BLOCK_LIST_LOCK) {
                            if (keyguardRightBlockList.isEmpty()) return;
                            if (mBlockList == RIGHT_BLOCK_LIST_REF.get()) return;
                            snapshot = new ArrayList<String>(keyguardRightBlockList);
                        }
                        if (isMainThread() && sameSlotSet(mBlockList, snapshot)) return;
                        View anchor = kgView instanceof View ? (View) kgView : null;
                        postOutsideLayout(anchor, new Runnable() {
                            @Override
                            public void run() {
                                if (kgView instanceof View && !((View) kgView).isAttachedToWindow()) {
                                    return;
                                }
                                ArrayList<String> snapNow;
                                synchronized (BLOCK_LIST_LOCK) {
                                    if (keyguardRightBlockList.isEmpty()) return;
                                    if (mBlockList == RIGHT_BLOCK_LIST_REF.get()) return;
                                    snapNow = new ArrayList<String>(keyguardRightBlockList);
                                }
                                if (sameSlotSet(mBlockList, snapNow)) return;
                                mBlockList.clear();
                                mBlockList.addAll(snapNow);
                                Object controller = ReflectHook.getObjectFieldSilently(mTintedIconManager, "mController");
                                if (controller == null) {
                                    controller = ReflectHook.getObjectFieldSilently(kgView, "mIconController");
                                }
                                if (controller != null) {
                                    ReflectHook.callMethodSilently(controller, "refreshIconGroup", mTintedIconManager);
                                }
                            }
                        }, MAX_LAYOUT_DEFERRALS);
                    }
                }
        );

        // 7b. Suppress hotspot status bar icon while hotspot Super Island is showing.
        if (hotspotHideOnIsland) {
            Class<?> dynamicIslandCtrlCls = ReflectHook.findClassIfExists(
                    "com.android.systemui.statusbar.notification.DynamicIslandController", cl);
            boolean islandHooked = dynamicIslandCtrlCls != null && ReflectHook.hookMethodSilently(
                    dynamicIslandCtrlCls,
                    "onIslandViewChanged",
                    Bundle.class,
                    new MethodHook() {
                        @Override
                        protected void before(HookParam param) {
                            Object[] args = param.getArgs();
                            if (args == null || args.length == 0 || !(args[0] instanceof Bundle)) return;
                            handleIslandBundleChanged((Bundle) args[0], diRefs);
                        }
                    }
            );
            Class<?> holderCls = ReflectHook.findClassIfExists(
                    "com.android.systemui.statusbar.phone.StatusBarIconHolder", cl);
            boolean visHooked = false;
            boolean setIconHooked = false;
            for (String implName : new String[]{
                    "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl",
                    "com.android.systemui.statusbar.phone.StatusBarIconControllerImpl"}) {
                Class<?> implCls = ReflectHook.findClassIfExists(implName, cl);
                if (implCls == null) continue;
                visHooked = ReflectHook.hookMethodSilently(
                        implCls,
                        "setIconVisibility",
                        String.class,
                        boolean.class,
                        new MethodHook() {
                            @Override
                            protected void before(HookParam param) {
                                Object self = param.getThisObject();
                                if (self != null) {
                                    hotspotIconControllerRef = new WeakReference<Object>(self);
                                }
                                Object[] args = param.getArgs();
                                if (args == null || args.length < 2 || !HOTSPOT_SLOT.equals(args[0])) return;
                                if (!(args[1] instanceof Boolean)) return;
                                boolean vis = (Boolean) args[1];
                                if (!Boolean.TRUE.equals(SUPPRESS_HOTSPOT_RECORD.get())) {
                                    hotspotSystemVisible = vis;
                                }
                                if (hotspotHideOnIsland && hotspotIslandShowing && vis) {
                                    args[1] = Boolean.FALSE;
                                    ReflectHook.logD("[hotspotIsland] suppressed setIconVisibility(hotspot, true)");
                                }
                            }
                        }
                );
                if (holderCls != null) {
                    setIconHooked = ReflectHook.hookMethodSilently(
                            implCls,
                            "setIcon",
                            String.class,
                            holderCls,
                            new MethodHook() {
                                @Override
                                protected void before(HookParam param) {
                                    Object self = param.getThisObject();
                                    if (self != null) {
                                        hotspotIconControllerRef = new WeakReference<Object>(self);
                                    }
                                    Object[] args = param.getArgs();
                                    if (args == null || args.length < 2 || !HOTSPOT_SLOT.equals(args[0]) || args[1] == null) {
                                        return;
                                    }
                                    Object holder = args[1];
                                    try {
                                        Method mIsVis = mHolderIsVisible;
                                        if (mIsVis == null) {
                                            mIsVis = ReflectHook.resolveMethod(holder.getClass(), "isVisible");
                                            mHolderIsVisible = mIsVis;
                                        }
                                        if (mIsVis == null) return;
                                        Object res = mIsVis.invoke(holder);
                                        if (!(res instanceof Boolean)) return;
                                        boolean vis = (Boolean) res;
                                        if (!Boolean.TRUE.equals(SUPPRESS_HOTSPOT_RECORD.get())) {
                                            hotspotSystemVisible = vis;
                                        }
                                        if (hotspotHideOnIsland && hotspotIslandShowing && vis) {
                                            Method mSetVis = mHolderSetVisible;
                                            if (mSetVis == null) {
                                                mSetVis = ReflectHook.resolveMethod(holder.getClass(), "setVisible", boolean.class);
                                                mHolderSetVisible = mSetVis;
                                            }
                                            if (mSetVis != null) {
                                                mSetVis.invoke(holder, false);
                                                ReflectHook.logD("[hotspotIsland] suppressed setIcon(hotspot) holder visibility");
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                    );
                }
                break;
            }
            ReflectHook.logI("[hotspotIsland] hooks installed islandHooked=" + islandHooked
                    + " visHooked=" + visHooked + " setIconHooked=" + setIconHooked);
        }

        ReflectHook.logI("[register] hooks installed for slots=" + leftIcons
                + " slotFactoryHooked=" + slotFactoryHooked + " lambdaHooked=" + lambdaHooked);
    }
}
