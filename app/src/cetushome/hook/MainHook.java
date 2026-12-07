package cetushome.hook;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.WeakHashMap;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed module for com.miui.home: ordinary-phone landscape desktop paging.
 *
 * Behavior-only changes — the platform-signed APK is never touched, so all
 * signature-level privileges stay intact:
 *
 *  1. DeviceConfig.updateRotate: keep the desktop free to follow the sensor.
 *     Rotation is only the trigger; the page layout itself is decided by
 *     wideMode() (landscape) in the geometry hooks.
 *  1b. DeviceConfig.isRotatable: re-derive the fold state at every read.
 *     Stock caches a process-wide static from the application-context
 *     configuration, which does not track fold transitions; after unfolding,
 *     the cover screen inherited rotatable=true and rotated too. Consumed
 *     live from the display the launcher is on right now.
 *  4. setWorkspaceCellPadding: tunable bezel while unfolded; DeviceProfile
 *     receives B/2 so cellWidth = (pageW - B) / columns.
 *  5. CellLayout alternating alignment: even pages pad B on the left, odd
 *     pages pad 0 — pages interlock at the seam, so cross-page column pitch
 *     equals in-page pitch while the screen edges keep the full bezel.
 *  6/7. Landscape multi-page mode (cetus_home_land_pages=1/2/3): page width
 *     becomes screen/pages at creation and on every size/orientation change,
 *     so a landscape phone shows one, two or three pages side by side.
 *  8. calcGridSize: in landscape multi-page mode the working width follows
 *     screen/pages.
 *     at process start and never re-evaluates it on rotation.
 *  10. Application.onCreate: register an in-process receiver so the module
 *     UI can cleanly restart the launcher.
 *  11/12. Even-page policy: keep the page count a multiple of the current
 *     snap unit so flipping always lands on a complete pair/triple. On an
 *     odd count a blank is appended only when the last page carries content;
 *     a trailing EMPTY page is never touched (it may be stock's drag-to-edge
 *     anticipation page or one the user just added). Re-entrancy-guarded and
 *     deferred past stock reorder callbacks — an inline re-entry used to
 *     read the pre-mutation count and pad twice in one event. The policy is
 *     part of 「外侧边距优化」 (reverse alignment needs complete pairs; stock
 *     margins do not) but can also be requested on its own with
 *     cetushome_always_pad for users who want pairs regardless; both
 *     switches off means stock paging — nothing padded — and the veto of
 *     15/16 is off too. Both halves share one gate, PageParity.policyActive;
 *     landscape three-page mode is exempt in every combination.
 *  13b. Launcher.onConfigurationChanged / onResume: re-run the orientation
 *     request decision. The launcher declares every config change (never
 *     recreates) and stock RotationHelper.onConfigurationChanged is an
 *     empty stub — so a fold transition never re-issued the request and the
 *     sensor-following request from the unfolded session stayed active on
 *     the cover screen (outer-screen rotation, fixed by 1b + 13b together).
 *  15/16. Workspace.deleteScreen / removeScreen: even-page veto, the other
 *     half of the policy above. Stock prunes a trailing blank page after
 *     every drop animation, on edit-mode entry/exit and on load — it only
 *     keeps one while items are checked in multi-select. Removing the
 *     trailing blank page is vetoed when that would break the snap-unit
 *     parity and the page before it carries content (the shape
 *     ensureEvenPages appends): at deleteScreen (reached before any
 *     mutation) whenever stock is not dragging, at removeScreen (reached
 *     after the DB row is gone) only in editing layout mode. A page
 *     carrying content always passes. Stock path and gate rationale:
 *     PageParity, §12.

 *      4-column grid (a full-width 2x4 widget, or anything at cellX>=1)
 *      overflow the narrowed grid: CellLayout.updateCellOccupiedMarks
 *      indexes mOccupiedCell by cellX..cellX+spanX with no bounds guard,
 *      the AIOOBE is swallowed by Launcher.bindAppWidget ("server side
 *      exception,ignore it") and the item simply never shows. Clamp
 *      spanX/cellX on the parsed ItemInfo instead — DB untouched, so
 *      switching the column count back restores the original sizes.
 *  18. MIUIWidgetCompat.createItemInfo: fit picker-authored spans. The MIUI
 *      widget picker sends sizes authored for the stock grid; stock only
 *      trusts them when the live count equals the minimum ("narrowest
 *      grid", where the picker is assumed to size for that grid). This
 *      module pins Min==live==setting, so a 4-column spanX=4 (calendar
 *      agenda and friends) reached acceptDrop on a 3-column grid and the
 *      drop was refused outright — the widget could not be added at all.
 *      Clamp the created info's spanX before any consumer sees it.
 *  19. MIUIWidgetReplaceHandler.canReplace: same authored-span mismatch on
 *      the replace path, one gate earlier. "更换小部件" requires the old
 *      widget's live spanX to cover the new widget's authored spanX; under
 *      a narrowed grid the old one displays at the fitted width (3) while
 *      the bundle still says 4, the check fails and the replace silently
 *      aborts before anything is removed. Re-judge with the new span
 *      fitted to the live grid; bundles that already fit pass through
 *      untouched (stock verdict bit-for-bit).
 *  20. Balanced workspace top padding (「上下留白均衡」, cetus_home_vpad_opt,
 *      default off): solve CellLayout's own top padding at its single write
 *      choke point (setCellPaddingTop — the ctor and every refresh path route
 *      through it) so the gap between the status bar line and the first
 *      icon's frame equals the gap between the last row's title text and the
 *      page indicator, then sink the whole grid by an optical bias constant
 *      (the icon block reads heavier than the thin title text below it).
 *      Closed form, see DESIGN.md §18:
 *          T_bal = (T0 + mCellHeight + slideBarMarginTop − contentH − iconTopInset) / 2
 *      Row count and vertical gap cancel (the stock grid bottom edge sits
 *      exactly one cellHeight + slideBarMarginTop above the screen bottom
 *      regardless of n). Every input is read live per call, so each
 *      orientation (cover portrait / inner portrait / inner landscape)
 *      solves its own balance — stock drifts high in all of them; visibly
 *      in portrait, subtly in landscape (机主 1.9.8：横屏也参与). Multi-
 *      window and quick-call grids keep stock.
 *      (Icon↔title spacing deltas were tried twice and removed by owner
 *      decision — see DESIGN.md §18: the global-getter variant leaked into
 *      all-apps/folders, and the scoped TitleTextView.onMeasure variant
 *      lost the fixup across fold/rotate rebind cycles.)
 *
 * A second target is hooked in its own process (com.android.systemui):
 * S1. NotificationShadeWindowControllerImpl.adjustScreenOrientation after —
 *     stock hard-codes cetus's keyguard window (bouncer / shade / dozing,
 *     both screens) to PORTRAIT; the "|| DEVICE == cetus" clause short-
 *     circuits the fold escape, so the result is rewritten to USER (follow
 *     auto-rotate) only when the shade State says inLargeScreen (inner
 *     screen unfolded). The folded cover lockscreen passes through
 *     untouched, and the unlocked path (UNSPECIFIED) is never modified.
 *     Governed by the "锁屏允许横屏" switch (cetus_home_lockscreen_rot).
 *
 * A third target is system_server (LSPosed scope 系统框架/"android"):
 * inner-screen free rotation (see hookSystemServer). The shipped path is
 * ENGINE MODE: the full MIUI fold orientation engine (MiuiOrientationImpl,
 * miui-services.jar) is dormant on cetus (isEnabled() gated by
 * ro.config.miui_orientation_enable, unset) but complete, so hook E0
 * lights it up behind the master switch — native write-time neutralization,
 * per-display rotation-lock separation, allowlist bridged from the user
 * exclusion list. The engine exempts parallel-window records entirely
 * (evaluation and write path), which E1 bridges: E1a opens the embedding
 * controller's compiled-off rotation gate for rule-true embedded apps, E1b
 * neutralizes runtime orientation requests from parallel-window records
 * (the WeChat-article-page portrait stick). The engine's write path proved
 * to cover only construction-time manifest orientations — runtime requests
 * from plain fullscreen records stood untouched (2026-11-22, parallel view
 * off) — so E2/E3 re-answer any app-forced PORTRAIT-family request as
 * "follow" at the read points both display rotation and config propagation
 * consult: form-independent, stateless, exclusion restores stock
 * instantly. E4 memoises the ROM's status-bar appearance sampling
 * (WindowManagerServiceImpl.createAppearance), which stock re-runs for
 * every window on every layout pass under the window manager lock because
 * its single-slot cache drops -1 results — measured as the multi-second
 * pane resize on portrait -> landscape; the memo returns the identical int
 * per (bitmap, rect) and writes no stock state. The legacy W1-W5 hand-written
 * read/write point rewrites remain
 * in the source as a fallback for ROMs without the engine impl class; on
 * those, the unfolded inner display follows auto-rotate for every
 * registered app and the folded cover screen is never touched (live
 * per-record fold gate, failures closed to "no rewrite").
 *
 * A fourth target is com.xiaomi.mirror (小米妙享 mirror client), delegated
 * wholesale to the self-contained MilinkFix class: on Android 13 the
 * resource-lock provider fails to parse the request parcel and answers
 * call_result=100, which mirror reads as a denial — so iPhone/PC reconnects
 * always fail. MilinkFix converts only the transport-failure codes {100, 1}
 * on channel-lock requests into the caller's own success path; genuine
 * denials (async decision, e.g. 203) pass through untouched. Governed by
 * the "妙享资源锁重连修复" switch (cetus_home_milink_fix, default off —
 * opt-in, users without the newer interconnect stack never touch mirror —
 * read live at every hit, applies without restarting mirror). Obfuscated names
 * are verified only against mirror 18.02.01-26.09.10 and silently degrade
 * (log-only) on other versions; see MilinkFix and DESIGN.md §17.
 *
 * Config lives in the module's private SharedPreferences (MixPrefs is the
 * only writer); the hook processes read it through the read-only
 * HookPrefs bridge. Launcher and SystemUI snapshot their keys once per
 * process and are refreshed by restarting the process (launcher from the
 * module UI; SystemUI via `pkill -f com.android.systemui`). system_server
 * polls reload() behind a 500 ms debounce, so the free-rotation switch and
 * exclusion list apply without a restart. Hook bodies must stay cheap because
 * getCellCountX and getOrientation sit on hot layout paths.
 *
 * Legacy Settings.System is read-only fallback for the one case where a user
 * upgraded but has not opened the module app yet (MixPrefs decides; a fresh
 * install/reinstall never reads it).
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "CetusHomeHook";
    public static final String ACTION_RESTART = "cetushome.rotationunlock.RESTART";
    // Compile-time aliases of the canonical private-prefs key table. javac
    // inlines these constants, so the UI call sites keep their values without
    // a runtime dependency on PrefsKeys.
    public static final String KEY_COLUMNS = PrefsKeys.KEY_COLUMNS;
    public static final String KEY_PAD_PORT = PrefsKeys.KEY_PAD_PORT;
    public static final String KEY_PAD_LAND = PrefsKeys.KEY_PAD_LAND;
    public static final String KEY_LAND_PAGES = PrefsKeys.KEY_LAND_PAGES;
    public static final String KEY_PAD_OPT = PrefsKeys.KEY_PAD_OPT;
    public static final String KEY_ALWAYS_PAD = PrefsKeys.KEY_ALWAYS_PAD;
    public static final String KEY_LOCK_ROT = PrefsKeys.KEY_LOCK_ROT;
    public static final String KEY_FREE_ROT = PrefsKeys.KEY_FREE_ROT;
    public static final String KEY_ROT_EXCLUDE = PrefsKeys.KEY_ROT_EXCLUDE;
    public static final String KEY_MILINK_FIX = PrefsKeys.KEY_MILINK_FIX;
    public static final String KEY_VPAD_OPT = PrefsKeys.KEY_VPAD_OPT;

    private static Class<?> dcCls;
    private static Class<?> appCls;
    private static Class<?> uiThreadCls;

    // process-wide config cache; refreshed by restarting the launcher
    private static volatile boolean cfgLoaded;
    private static int cfgPadPort = 120;
    private static int cfgPadLand = 120;
    private static int cfgLandPages = 3;
    private static boolean cfgPadOpt;
    private static boolean cfgAlwaysPad;
    private static boolean cfgVpadOpt;

    // true while ensureEvenPages is mutating the workspace. insertNewScreen/
    // removeScreen can re-enter this hook synchronously through stock's own
    // reorderScreens callback; the re-entrant call would read the PRE-mutation
    // screen count and pad a second time — the "two extra blank pages" bug.
    private static boolean paddingLock;
    // Guards the onLayout page-width catch-all from recursing via requestLayout.
    private static boolean pageWidthLock;

    // SystemUI-side config: the keyguard switch, read once per SystemUI
    // process (default ON); disable + restart SystemUI restores stock.
    private static volatile boolean lockRotCfgLoaded;
    private static boolean cfgLockRot = true;

    private static void log(String msg) {
        XposedBridge.log(TAG + ": " + msg);
    }

    /** Prefs first (contains() distinguishes an absent key from a stored
     *  0/false); only an in-place upgrade with a still-missing key falls back
     *  to the legacy Settings.System value. Never writes. */
    private static int readInt(Context ctx, String key, int def) {
        try {
            if (HookPrefs.contains(key)) {
                return HookPrefs.getInt(key, def);
            }
            return MixPrefs.legacyIntIfUpgrade(ctx, key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    private static String readString(Context ctx, String key) {
        try {
            if (HookPrefs.contains(key)) {
                return HookPrefs.getString(key, null);
            }
            return MixPrefs.legacyStringIfUpgrade(ctx, key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void loadCfg(Context ctx) {
        if (cfgLoaded || ctx == null) {
            return;
        }
        if (!HookPrefs.ensureReady()) {
            return; // bridge not up yet — retry on a later hook call
        }
        cfgPadPort = readInt(ctx, KEY_PAD_PORT, 120);
        cfgPadLand = readInt(ctx, KEY_PAD_LAND, 120);
        cfgLandPages = PrefsKeys.clampLandPages(readInt(ctx, KEY_LAND_PAGES, 3));
        cfgPadOpt = readInt(ctx, KEY_PAD_OPT, 0) == 1;
        cfgAlwaysPad = readInt(ctx, KEY_ALWAYS_PAD, 0) == 1;
        cfgVpadOpt = readInt(ctx, KEY_VPAD_OPT, 0) == 1;
        cfgLoaded = true;
        log("config loaded: padPort=" + cfgPadPort
                + " padLand=" + cfgPadLand + " landPages=" + cfgLandPages
                + " padOpt=" + cfgPadOpt + " alwaysPad=" + cfgAlwaysPad
                + " vpadOpt=" + cfgVpadOpt
                + " source=" + (HookPrefs.contains(KEY_PAD_PORT) ? "prefs" : "legacy/default"));
    }

    /** Keyguard switch for the SystemUI process, read once from the shade
     *  controller's mContext; the launcher's loadCfg is deliberately not
     *  touched (launcher keys are meaningless here and vice versa). */
    private static void loadLockRotCfg(Context ctx) {
        if (lockRotCfgLoaded || ctx == null) {
            return;
        }
        if (!HookPrefs.ensureReady()) {
            return; // bridge not up yet — retry on a later hook call
        }
        cfgLockRot = readInt(ctx, KEY_LOCK_ROT, 1) == 1;
        lockRotCfgLoaded = true;
        log("systemui config loaded: lockRot=" + cfgLockRot
                + " source=" + (HookPrefs.contains(KEY_LOCK_ROT) ? "prefs" : "legacy/default"));
    }

    /**
     * Re-assert every CellScreen's width for the live orientation, using the
     * workspace's own measured width as truth. DeviceConfig.getScreenWidth()
     * can be stale mid-rotation, which left landscape page widths (1280 =
     * screen/3) applied in portrait and overlapped page 2 on page 1.
     * Landscape: width/pages; portrait: full width (single page).
     */
    private static void reapplyPageWidths(Object workspace, Context ctx) {
        if (workspace == null || pageWidthLock) {
            return;
        }
        pageWidthLock = true;
        try {
            int base = ((android.view.View) workspace).getWidth();
            if (base <= 0) {
                base = (Integer) XposedHelpers.callStaticMethod(dcCls, "getScreenWidth");
            }
            int pages = isLandscape(modeCtx(ctx)) ? cfgLandPages : 1;
            int pageW = base / pages;
            int count = (Integer) XposedHelpers.callMethod(workspace, "getScreenCount");
            for (int i = 0; i < count; i++) {
                View page = (View) XposedHelpers.callMethod(workspace, "getChildAt", i);
                if (page == null) {
                    continue;
                }
                ViewGroup.LayoutParams lp = page.getLayoutParams();
                if (lp != null && lp.width != pageW) {
                    lp.width = pageW;
                    page.requestLayout();
                }
            }
        } catch (Throwable t) {
            log("reapplyPageWidths failed: " + t);
        } finally {
            pageWidthLock = false;
        }
    }

    private static Context appContext() {
        try {
            return (Context) XposedHelpers.callStaticMethod(appCls, "getInstance");
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isLandscape(Context ctx) {
        return ctx != null && ctx.getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    /** Authoritative orientation: which DeviceProfile is active right now. */
    private static boolean profileLandscape() {
        try {
            Object profile = XposedHelpers.getStaticObjectField(dcCls, "mActiveProfile");
            if (profile == null) {
                return false;
            }
            int w = (int) XposedHelpers.callMethod(profile, "getScreenWidth");
            int h = (int) XposedHelpers.callMethod(profile, "getScreenHeight");
            return w > h;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean unfoldedLarge(Context ctx) {
        try {
            return Boolean.TRUE.equals(XposedHelpers.callStaticMethod(
                    dcCls, "isInFoldDeviceLargeScreen", ctx));
        } catch (Throwable t) {
            return false;
        }
    }

    /** The live Launcher activity as a Context, or null (it is the one
     *  Context whose Resources always track the display home is on). */
    private static Context launcherContext() {
        try {
            return (Context) XposedHelpers.callStaticMethod(appCls, "getLauncher");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Fold state at decision time: is the display home is on right now the
     * large (inner) one? Stock derives sRotatable once per updateRotate call
     * from the application-context configuration, which goes stale across
     * fold transitions — after unfolding, the cover screen inherited
     * rotatable=true and rotated too. sm screenWidthDp is ground truth of
     * the live display config (cetus: inner ≈654dp, cover ≈393dp); MIUI's
     * own large-screen evaluator on the live context is the fallback.
     * Returns null when nothing can be evaluated yet — callers then keep
     * the stock value instead of guessing.
     */
    private static Boolean evaluateRotatable() {
        // Ordinary-phone target: the desktop is ALWAYS free to follow the
        // sensor. Rotation is just the trigger; whether to lay out one page
        // or several is decided separately by wideMode() (landscape) in the
        // geometry hooks. Locking this to false in portrait would trap the
        // user in portrait and make the landscape page modes unreachable.
        return Boolean.TRUE;
    }

    /**
     * Fold-state gate for the page/padding/parity hooks, shared by every
     * call site so they cannot disagree. Uses the live launcher display
     * (see evaluateRotatable); when the launcher does not exist yet
     * (process-start paths) falls back to MIUI's evaluator on the given
     * context, preserving pre-1.6.4 behavior.
     */
    /** Layout gold standard: the live launcher is in landscape. Every
     *  page/padding/parity/touch hook goes through this, so the whole module
     *  agrees on what "paged landscape mode" means. No pixel threshold, no
     *  fold detector -- rotation is the single source of truth. */
    private static boolean wideMode(Context fallbackCtx) {
        return isLandscape(modeCtx(fallbackCtx));
    }

    /**
     * Mode-decision context for the two-up vs three-page gates: the live
     * Launcher activity's Resources track the display home is on, while the
     * application context's configuration does not reliably follow fold
     * transitions on this ROM (see evaluateRotatable / DESIGN.md §8) — its
     * orientation lingers stale across a fold/unfold, which used to trip the
     * even-page padding into three-page landscape. Falls back to the app
     * context before the activity exists (process-start paths).
     */
    private static Context modeCtx(Context fallback) {
        Context live = launcherContext();
        return live != null ? live : fallback;
    }

    /** RotationHelper.getScreenOrientationByRequest: 2 → LOCKED(14),
     *  3 → PORTRAIT, anything else → UNSPECIFIED. */
    private static int orientationForRequest(int request) {
        if (request == 2) {
            return 14;
        }
        if (request == 3) {
            return 1;
        }
        return -1;
    }

    /**
     * Re-run RotationHelper.notifyChange's decision for the given launcher.
     * notifyChange is private and every public re-entry point dedupes on
     * unchanged state, which a fold transition can leave untouched — so the
     * decision is replicated here exactly and the request re-issued only
     * when the resulting orientation actually changed:
     * rotatable → UNSPECIFIED (follow auto-rotate); otherwise whatever the
     * state machine has pending (idle → PORTRAIT, the stock cover behavior).
     *
     * The helper is reached by FIELD access only: enumerating Launcher's
     * methods (XposedHelpers.callMethod) resolves every method signature of
     * the class, and on HyperOS builds Launcher.getNewHomeView()'s return
     * type drags in the optional NewHomeView plugin classes →
     * NoClassDefFoundError on every call. Field enumeration resolves names
     * lazily and is safe.
     */
    private static void renotifyRotationRequest(Object launcher) {
        try {
            Boolean live = evaluateRotatable();
            if (live == null) {
                return; // cannot decide — leave the stock state machine alone
            }
            XposedHelpers.setStaticBooleanField(dcCls, "sRotatable", live);
            boolean rotatable = live;
            Object helper = XposedHelpers.getObjectField(launcher, "mRotationHelper");
            if (helper == null) {
                return;
            }
            int multi = XposedHelpers.getIntField(helper, "mMultiWindowRotationRequest");
            int trans = XposedHelpers.getIntField(helper, "mCurrentTransitionRequest");
            int state = XposedHelpers.getIntField(helper, "mCurrentStateRequest");
            int flag;
            if (rotatable) {
                flag = -1;
            } else if (multi != 0) {
                flag = orientationForRequest(multi);
            } else if (trans != 0) {
                flag = orientationForRequest(trans);
            } else if (state == 2) {
                flag = 14;
            } else if (state == 1) {
                flag = (Boolean) XposedHelpers.callStaticMethod(dcCls, "isInMultiWindowMode")
                        ? -1 : 3;
            } else {
                flag = 1;
            }
            int last = XposedHelpers.getIntField(helper, "mLastActivityFlags");
            if (flag != last) {
                XposedHelpers.setIntField(helper, "mLastActivityFlags", flag);
                XposedHelpers.callStaticMethod(uiThreadCls, "setOrientationAsync",
                        launcher, flag);
                log("renotify: flag " + last + " -> " + flag);
            }
        } catch (Throwable t) {
            log("renotify failed: " + t);
        }
    }

    /** Non-pair page grouping on the unfolded landscape inner screen?
     *  True for the 1-page and 3-page options; the 2-page option keeps stock
     *  geometry and stock pair calibration. */
    private static boolean customPagesLandscape(Context ctx) {
        loadCfg(ctx);
        return wideMode(ctx);
    }

    /**
     * Effective outer bezel for the live orientation. Portrait and the
     * switch-off state always keep the stock margins restored by
     * restoreStockPadding(); only the landscape + cfgPadOpt path overrides
     * them with a full-bleed 0px bezel.
     */
    private static int bezelFor(Context ctx) {
        loadCfg(ctx);
        // One margin policy for the whole multi-page landscape family:
        // full-bleed 0px. Portrait is never touched by this module.
        return isLandscape(ctx) ? 0 : 120;
    }

    /** Stock value of DeviceConfig.sRotatable before our rotation unlock. */
    private static boolean stockRotatable(Context ctx) {
        try {
            Boolean fold = (Boolean) XposedHelpers.callStaticMethod(
                    dcCls, "isInFoldDeviceLargeScreen", ctx);
            String dev = null;
            try {
                Class<?> miuiBuild = XposedHelpers.findClass(
                        "miui.os.Build", dcCls.getClassLoader());
                dev = (String) XposedHelpers.getStaticObjectField(miuiBuild, "DEVICE");
            } catch (Throwable ignored) {
            }
            if (dev == null) {
                dev = Build.DEVICE;
            }
            return Boolean.TRUE.equals(fold) && !"cetus".equalsIgnoreCase(dev);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean noWordModel() {
        try {
            Class<?> utils = XposedHelpers.findClass(
                    "com.miui.home.launcher.common.Utilities", dcCls.getClassLoader());
            return Boolean.TRUE.equals(XposedHelpers.callStaticMethod(utils, "isNoWordModel"));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * DeviceConfig.setWorkspaceCellPadding() picks its dimen resources via
     * DeviceConfig.isRotatable(), which our rotation unlock intentionally
     * forces to true. That also rewrote portrait margins on ordinary phones.
     * Restore the stock resource values first; the landscape 0px override
     * is applied afterwards only when the margin switch is ON.
     */
    private static void restoreStockPadding(android.content.res.Resources res, Context ctx) {
        try {
            if (res == null || ctx == null || dcCls == null) {
                return;
            }
            boolean stockRot = stockRotatable(ctx);
            String pkg = ctx.getPackageName();
            String sideName = stockRot
                    ? "workspace_cell_padding_side_rotatable"
                    : (noWordModel()
                        ? "workspace_cell_padding_side_no_word"
                        : "workspace_cell_padding_side");
            int sideId = res.getIdentifier(sideName, "dimen", pkg);
            int sidePx = sideId != 0 ? res.getDimensionPixelSize(sideId) : -1;
            if (sideId != 0) {
                XposedHelpers.setStaticIntField(dcCls, "sWorkspaceCellPaddingSide", sidePx);
            }
            String widgetName = stockRot
                    ? "workspace_widget_cell_padding_bottom_rotatable"
                    : "workspace_widget_cell_padding_bottom";
            int widgetId = res.getIdentifier(widgetName, "dimen", pkg);
            int widgetPx = widgetId != 0 ? res.getDimensionPixelSize(widgetId) : -1;
            if (widgetId != 0) {
                XposedHelpers.setStaticIntField(dcCls, "sWidgetCellPaddingBottom", widgetPx);
            }
        } catch (Throwable t) {
            log("restoreStockPadding failed: " + t);
        }
    }

    private static void applyLandscapeBezelOverride(Context ctx) {
        loadCfg(ctx);
        // Do not override before the Launcher activity exists: its fallback
        // context can still report the previous orientation and would leave
        // a stale 0px bezel in portrait.
        if (cfgPadOpt && launcherContext() != null && isLandscape(modeCtx(ctx))) {
            int halfBezel = bezelFor(modeCtx(ctx)) / 2;
            XposedHelpers.setStaticIntField(dcCls, "sWorkspaceCellPaddingSide", halfBezel);
            log("landscape bezel override: side=" + halfBezel);
        }
    }

    // launcher-side layout helpers for hook 20, resolved once at install
    private static Class<?> dimenUtils1xCls;
    private static Class<?> iconSizeProviderCls;
    private static Class<?> themeCompatCls;

    /** 上下留白均衡（钩子 20）的观感校准：bias 把网格在解出的均衡点上
     *  再整体下移。内屏 8dp：图标块视觉重心偏上、文字轻，光学居中比几何
     *  居中低一点（机主实测认可）。外屏 14dp：机主真机 A/B 观感选定
     *  （14 优于按字面相等的 10——视觉锚点是 dock 一侧的留白，不是指示
     *  器圆点；解值口径的"相等"以观感为准）。标题边距增量先后试过两版
     *  （全局 getter / 桌面作用域 onMeasure 修正），均撤下——原厂
     *  TitleTextView.onMeasure 每次测量都从 getter 重写边距，横竖切换与
     *  重绑定时序下修正会丢失，机主决定维持原厂 0dp。数值为真机 A/B
     *  调校基准，可继续改。 */
    private static final float VPAD_BIAS_LAND_DP = 8f;
    private static final float VPAD_BIAS_PORT_DP = 14f;

    private static int dipPx(Context ctx, float dp) {
        return (int) (ctx.getResources().getDisplayMetrics().density * dp + 0.5f);
    }

    /**
     * Balanced workspace top padding for the given CellLayout (hook 20).
     *
     * The icon content (top-inset frame + icon + title margin + title text)
     * is top-anchored inside its cell, so a tall portrait grid pools the
     * surplus under the last row's title — far from the page indicator —
     * while the small stock top padding hugs the status bar; landscape
     * drifts high too, just less visibly. Centering the content span in
     * [status bar line, indicator top] closes the balance
     *     T_bal = (T0 + cellHeight + slideBarMarginTop − contentH − iconTopInset) / 2
     * — row count cancels (stock grid bottom edge = screen bottom − bottom
     * padding, which was assembled from the indicator stack plus exactly
     * slideBarMarginTop, one cellHeight away from the grid line).
     *
     * Every input is read live per call, so each orientation balances
     * itself; multi-window, quick-call grids and the not-yet-measured ctor
     * path (mCellHeight == 0) keep stock. Any failure keeps stock — this is
     * cosmetic and must never break layout.
     */
    private static int balancedPaddingTop(Object cellLayout, int stockTop) {
        if (!cfgVpadOpt) {
            return stockTop;
        }
        try {
            Context ctx = ((android.view.View) cellLayout).getContext();
            loadCfg(ctx);
            try {
                if ((Boolean) XposedHelpers.callStaticMethod(dcCls, "isInMultiWindowMode")) {
                    return stockTop;
                }
            } catch (Throwable ignored) {
                // gate best-effort: treat as normal mode
            }
            if ((Boolean) XposedHelpers.callMethod(cellLayout, "isQuickCallCellLayout")) {
                return stockTop;
            }
            int cellH = XposedHelpers.getIntField(cellLayout, "mCellHeight");
            if (cellH <= 0) {
                return stockTop;
            }
            android.content.res.Resources res = ctx.getResources();
            int iconInset = res.getDimensionPixelSize(res.getIdentifier(
                    "icon_padding_top", "dimen", ctx.getPackageName()));
            int iconH = (Integer) XposedHelpers.callMethod(
                    XposedHelpers.callStaticMethod(iconSizeProviderCls, "getInstance"),
                    "getLauncherIconHeight");
            int titleMargin = (Integer) XposedHelpers.callMethod(
                    XposedHelpers.callStaticMethod(themeCompatCls, "getInstance", ctx),
                    "getTitleMarginTop");
            android.text.TextPaint tp = new android.text.TextPaint();
            tp.setTextSize((Integer) XposedHelpers.callStaticMethod(
                    dimenUtils1xCls, "getDimensionPixelSize", ctx,
                    "workspace_icon_text_size"));
            android.graphics.Paint.FontMetrics fm = tp.getFontMetrics();
            int contentH = iconInset + iconH + titleMargin + (int) (fm.bottom - fm.top);
            int slideBarTop = (Integer) XposedHelpers.callStaticMethod(
                    dimenUtils1xCls, "getDimensionPixelSize", ctx, "slide_bar_margin_top");
            float biasDp = isLandscape(ctx) ? VPAD_BIAS_LAND_DP : VPAD_BIAS_PORT_DP;
            return Math.max(0,
                    (stockTop + cellH + slideBarTop - contentH - iconInset) / 2
                            + dipPx(ctx, biasDp));
        } catch (Throwable t) {
            log("vpad balance failed: " + t);
            return stockTop;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) {
        if ("android".equals(lpp.packageName)) {
            hookSystemServer(lpp);
            return;
        }
        if ("com.android.systemui".equals(lpp.packageName)) {
            hookSystemUI(lpp);
            return;
        }
        if ("com.xiaomi.mirror".equals(lpp.packageName)) {
            MilinkFix.handleLoadPackage(lpp);
            return;
        }
        if (!"com.miui.home".equals(lpp.packageName)) {
            return;
        }
        dcCls = XposedHelpers.findClass("com.miui.home.launcher.DeviceConfig", lpp.classLoader);
        appCls = XposedHelpers.findClass("com.miui.home.launcher.Application", lpp.classLoader);
        uiThreadCls = XposedHelpers.findClass(
                "com.miui.home.launcher.util.UiThreadHelper", lpp.classLoader);
        log("attached, classLoader=" + lpp.classLoader.getClass().getName());

        // 1. rotation unlock — keep the static itself consistent, derived
        // from the live launcher display (see 1b for why)
        try {
            XposedHelpers.findAndHookMethod(dcCls, "updateRotate",
                    Context.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                loadCfg((Context) param.args[0]);
                                Boolean live = evaluateRotatable();
                                boolean rotatable = live != null
                                        ? live
                                        : Boolean.TRUE.equals(XposedHelpers.callStaticMethod(
                                        dcCls, "isInFoldDeviceLargeScreen", param.args[0]));
                                XposedHelpers.setStaticBooleanField(dcCls, "sRotatable", rotatable);
                            } catch (Throwable t) {
                                log("updateRotate after-hook failed: " + t);
                            }
                        }
                    });
            log("hook 1 ok: DeviceConfig.updateRotate");
        } catch (Throwable t) {
            log("hook 1 FAILED: " + t);
        }

        // 1b. live fold state: re-derive at every read. The stock static is
        // computed once per updateRotate from the application context, whose
        // configuration does not track fold transitions — the consumption
        // point must see the display home is on right now.
        try {
            XposedHelpers.findAndHookMethod(dcCls, "isRotatable", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        Boolean live = evaluateRotatable();
                        if (live == null) {
                            return;
                        }
                        Object curObj = XposedHelpers.getStaticObjectField(dcCls, "sRotatable");
                        boolean cur = Boolean.TRUE.equals(curObj);
                        if (cur != live) {
                            log("rotatable " + cur + " -> " + live);
                        }
                        param.setResult(live);
                    } catch (Throwable t) {
                        log("isRotatable hook failed: " + t);
                    }
                }
            });
            log("hook 1b ok: DeviceConfig.isRotatable live fold state");
        } catch (Throwable t) {
            log("hook 1b FAILED: " + t);
        }

        // 4. restore stock padding first, then override only in landscape ON
        try {
            XposedHelpers.findAndHookMethod(dcCls, "setWorkspaceCellPadding",
                    android.content.res.Resources.class, Context.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                android.content.res.Resources res =
                                        (android.content.res.Resources) param.args[0];
                                Context ctx = (Context) param.args[1];
                                loadCfg(ctx);
                                restoreStockPadding(res, ctx);
                                applyLandscapeBezelOverride(ctx);
                            } catch (Throwable t) {
                                log("padding hook failed: " + t);
                            }
                        }
                    });
            log("hook 4 ok: setWorkspaceCellPadding stock restore + landscape override");
        } catch (Throwable t) {
            log("hook 4 FAILED: " + t);
        }

        // 4a/4b. stock callers rewrite widget bottom padding AFTER
        // setWorkspaceCellPadding(); restore that too so portrait keeps every
        // stock margin resource despite the rotation unlock.
        try {
            XposedHelpers.findAndHookMethod(dcCls, "Init",
                    Context.class, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                Context ctx = (Context) param.args[0];
                                loadCfg(ctx);
                                restoreStockPadding(ctx.getResources(), ctx);
                                applyLandscapeBezelOverride(ctx);
                            } catch (Throwable t) {
                                log("padding restore Init failed: " + t);
                            }
                        }
                    });
            log("hook 4a ok: DeviceConfig.Init stock padding restore");
        } catch (Throwable t) {
            log("hook 4a FAILED: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(dcCls, "loadScreenSize",
                    Context.class, android.content.res.Resources.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                Context ctx = (Context) param.args[0];
                                android.content.res.Resources res =
                                        (android.content.res.Resources) param.args[1];
                                loadCfg(ctx);
                                restoreStockPadding(res, ctx);
                                applyLandscapeBezelOverride(ctx);
                            } catch (Throwable t) {
                                log("padding restore loadScreenSize failed: " + t);
                            }
                        }
                    });
            log("hook 4b ok: DeviceConfig.loadScreenSize stock padding restore");
        } catch (Throwable t) {
            log("hook 4b FAILED: " + t);
        }

        // 20. balanced top padding: CellLayout.setCellPaddingTop is the only
        // writer of the workspace grid's top padding (the ctor and every
        // size/orientation/multi-window refresh path call it), so rewriting
        // the argument here covers all lifecycle paths with one hook. The
        // balanced value is solved from the live grid in balancedPaddingTop.
        try {
            dimenUtils1xCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.util.DimenUtils1X", lpp.classLoader);
            iconSizeProviderCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.common.LauncherIconSizeProvider",
                    lpp.classLoader);
            themeCompatCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.compat.LauncherThemeCompat",
                    lpp.classLoader);
            final Class<?> cellLayoutCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.CellLayout", lpp.classLoader);
            XposedHelpers.findAndHookMethod(cellLayoutCls, "setCellPaddingTop",
                    int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                param.args[0] = balancedPaddingTop(
                                        param.thisObject, (Integer) param.args[0]);
                            } catch (Throwable t) {
                                log("vpad hook failed: " + t);
                            }
                        }
                    });
            log("hook 20 ok: CellLayout.setCellPaddingTop balance");
        } catch (Throwable t) {
            log("hook 20 FAILED: " + t);
        }

        // 5. alternating page alignment (paged mode only); modulo follows the
        // page count of the current orientation (2 portrait / 2-3 landscape)
        try {
            final Class<?> cellLayoutCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.CellLayout", lpp.classLoader);
            XC_MethodHook alignHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        View self = (View) param.thisObject;
                        Object cellScreen = XposedHelpers.callMethod(self, "getParent");
                        if (cellScreen == null) {
                            return;
                        }
                        Object workspace = XposedHelpers.callMethod(cellScreen, "getParent");
                        if (workspace == null) {
                            return;
                        }
                        Context app = appContext();
                        if (app == null) {
                            return;
                        }
                        loadCfg(app);
                        // alignment is part of the constraint scheme — off
                        // means stock padding and stock seams everywhere
                        if (!cfgPadOpt || !wideMode(app)) {
                            return;
                        }
                        Context mode = modeCtx(app);
                        int b = bezelFor(mode);
                        int modulo = isLandscape(mode) ? cfgLandPages : 1;
                        int index = (int) XposedHelpers.callMethod(workspace, "indexOfChild", cellScreen);
                        XposedHelpers.setIntField(self, "mCellPaddingLeft",
                                index % modulo == 0 ? b : 0);
                    } catch (Throwable t) {
                        log("align failed: " + t);
                    }
                }
            };
            XposedHelpers.findAndHookMethod(cellLayoutCls, "onScreenOrientationChanged", alignHook);
            XposedHelpers.findAndHookMethod(cellLayoutCls, "onScreenSizeChanged", alignHook);
            log("hook 5 ok: CellLayout alternating alignment");
        } catch (Throwable t) {
            log("hook 5 FAILED: " + t);
        }

        // 6/7. page width: screen/2 stock, screen/pages in landscape 1/3-page mode.
        // Stock never refreshes the width after creation; this also fixes that.
        try {
            final Class<?> cellScreenCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.CellScreen", lpp.classLoader);
            XC_MethodHook widthHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        View self = (View) (param.thisObject != null
                                ? param.thisObject : param.getResult());
                        Context app = appContext();
                        if (app == null || !wideMode(app)) {
                            return;
                        }
                        loadCfg(app);
                        ViewGroup.LayoutParams lp = self.getLayoutParams();
                        if (lp == null) {
                            return;
                        }
                        int screen = (Integer) XposedHelpers.callStaticMethod(dcCls, "getScreenWidth");
                        boolean multiLand = isLandscape(modeCtx(app)) && cfgLandPages > 1;
                        int pages = isLandscape(modeCtx(app)) ? cfgLandPages : 1;
                        // Portrait is a single full-screen page (pages=1);
                        // landscape uses the configured group size. Solve the
                        // width against ScreenView's own snap formula:
                        // visibleRange = (content + gap) / (child + gap). A
                        // plain screen/pages width can round down to one page
                        // too few, which silently keeps paging in pairs.
                        int gap = 0;
                        try {
                            Object ws = self.getParent();
                            if (ws != null) {
                                gap = XposedHelpers.getIntField(ws, "mFixedGap");
                            }
                        } catch (Throwable t) {
                            gap = 0;
                        }
                        int w = (screen + gap) / pages - gap;
                        if (lp.width != w) {
                            lp.width = w;
                            self.requestLayout();
                            if (multiLand) {
                                try {
                                    Object ws = self.getParent();
                                    int vr = ws == null ? -1
                                            : XposedHelpers.getIntField(ws, "mVisibleRange");
                                    int cw = ws == null ? -1
                                            : XposedHelpers.getIntField(ws, "mChildScreenMeasureWidth");
                                    log("pages width=" + w + " gap=" + gap
                                            + " visibleRange=" + vr + " childW=" + cw);
                                } catch (Throwable t) {
                                    log("pages width=" + w + " gap=" + gap);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        log("page width hook failed: " + t);
                    }
                }
            };
            XposedHelpers.findAndHookMethod(cellScreenCls, "createCellScreen",
                    Context.class, widthHook);
            XposedHelpers.findAndHookMethod(cellScreenCls, "onScreenSizeChanged", widthHook);
            XposedHelpers.findAndHookMethod(cellScreenCls, "onScreenOrientationChanged", widthHook);
            log("hook 6/7 ok: CellScreen page width");
        } catch (Throwable t) {
            log("hook 6/7 FAILED: " + t);
        }

        // 8. all landscape page modes: grid working width follows screen/pages
        try {
            XposedHelpers.findAndHookMethod(dcCls, "calcGridSize",
                    Context.class, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                Context ctx = (Context) param.args[0];
                                Context mode = modeCtx(ctx);
                                Object profile = XposedHelpers.getStaticObjectField(
                                        dcCls, "mActiveProfile");
                                if (profile == null) {
                                    return;
                                }
                                // grid span must match the padding the layout
                                // actually uses (post-hook-4 value: B/2 when
                                // the constraint scheme is on, stock 83 else)
                                int pad = (Integer) XposedHelpers.callStaticMethod(
                                        dcCls, "getWorkspaceCellPaddingSide");
                                int pages = isLandscape(mode) ? cfgLandPages : 1;
                                int bw = (Integer) XposedHelpers.callStaticMethod(
                                        dcCls, "getScreenWidth") / pages - 2 * pad;
                                XposedHelpers.callMethod(profile, "setCellWorkingWidth", bw);
                                XposedHelpers.callMethod(profile, "calculateCellSize", ctx);
                            } catch (Throwable t) {
                                log("calcGridSize hook failed: " + t);
                            }
                        }
                    });
            log("hook 8 ok: calcGridSize landscape working width");
        } catch (Throwable t) {
            log("hook 8 FAILED: " + t);
        }

        // 10. in-process restart receiver (module UI -> clean launcher restart)
        try {
            XC_MethodHook regHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        Context ctx0 = (Context) param.thisObject;
                        android.content.IntentFilter f =
                                new android.content.IntentFilter(ACTION_RESTART);
                        ctx0.registerReceiver(new android.content.BroadcastReceiver() {
                            @Override
                            public void onReceive(android.content.Context c, android.content.Intent i) {
                                log("restart requested, killing launcher process");
                                android.os.Process.killProcess(android.os.Process.myPid());
                            }
                        }, f);
                        log("restart receiver registered");
                    } catch (Throwable t) {
                        log("restart receiver FAILED: " + t);
                    }
                }
            };
            XposedHelpers.findAndHookMethod(appCls, "onCreate", regHook);
            log("hook 10 ok: Application.onCreate (restart receiver)");
        } catch (Throwable t) {
            log("hook 10 FAILED: " + t);
        }

        // 11/12. even-page policy: keep the page count a multiple of the
        // current orientation's snap unit so flipping always lands on a
        // complete pair/triple and no lone last page ever exists.
        try {
            final Class<?> launcherCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.Launcher", lpp.classLoader);
            final Class<?> workspaceCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.Workspace", lpp.classLoader);
            XC_MethodHook resumeHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        // insurance for fold transitions that somehow skipped
                        // the config-change re-request (deduped, no-op when
                        // the orientation already matches)
                        renotifyRotationRequest(param.thisObject);
                    } catch (Throwable t) {
                        log("resume renotify FAILED: " + t);
                    }
                    postEvenPagesCheck(param.thisObject);
                }
            };
            XposedHelpers.findAndHookMethod(launcherCls, "onResume", resumeHook);
            XposedHelpers.findAndHookMethod(workspaceCls, "reorderScreens",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            // deferred one loop turn: reorderScreens can fire
                            // mid-way through a stock screen insert/remove (or
                            // inside our own pad), and acting inline there
                            // reads a lagged screen count — the double-pad
                            final Object ws = param.thisObject;
                            try {
                                ((View) ws).post(new Runnable() {
                                    @Override public void run() {
                                        ensureEvenPages(ws);
                                    }
                                });
                            } catch (Throwable t) {
                                log("reorder even-pages FAILED: " + t);
                            }
                        }
                    });
            log("hook 11/12 ok: even-page policy");
        } catch (Throwable t) {
            log("hook 11/12 FAILED: " + t);
        }

        // 11c. Launcher.finishLoading: one more parity check once the
        // workspace has actually been populated. Every other trigger
        // (resume, config change, reorder) fires during the load, while the
        // CellLayouts are still empty — an odd count at process start then
        // read as "trailing blank page" and went unpadded until the next
        // resume (seen 2026-11-24: two "left as-is (count=7)" checks while
        // the last icon was still 3.7 s away from binding). Stock runs its
        // own trailing-page trim right here, so this is where the count is
        // final.
        try {
            final Class<?> launcherClsFinish = XposedHelpers.findClass(
                    "com.miui.home.launcher.Launcher", lpp.classLoader);
            XposedHelpers.findAndHookMethod(launcherClsFinish, "finishLoading",
                    boolean.class, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            postEvenPagesCheck(param.thisObject);
                        }
                    });
            log("hook 11c ok: even-page check on finishLoading");
        } catch (Throwable t) {
            log("hook 11c FAILED: " + t);
        }

        // 13. Launcher.checkDualScreen re-asserts a half-screen page width on
        // every config change, overriding hook 6/7 — re-apply the correct
        // width after it runs in BOTH orientations: screen/pages in
        // landscape, full screen (single page) in portrait.
        //
        // 15/16 (own block below): veto hooks on Workspace.deleteScreen /
        // removeScreen — stock prunes trailing empty pages after every
        // drop animation, on edit-mode entry/exit and on load, which
        // discarded our parity page.
        try {
            final Class<?> launcherCls2 = XposedHelpers.findClass(
                    "com.miui.home.launcher.Launcher", lpp.classLoader);
            XC_MethodHook dualHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        Context ctx = (Context) param.thisObject;
                        Object workspace = XposedHelpers.getObjectField(
                                param.thisObject, "mWorkspace");
                        if (workspace == null) {
                            return;
                        }
                        loadCfg(ctx);
                        reapplyPageWidths(workspace, ctx);
                        // The real multi-page switch: stock leaves this true
                        // in portrait too on large-screen devices, which makes
                        // the single full-width page scroll/lay out as a group
                        // and overlaps page 2 on top of page 1.
                        XposedHelpers.callMethod(workspace,
                                "setScrollWholeScreen", isLandscape(modeCtx(ctx)));
                    } catch (Throwable t) {
                        log("dualScreen hook failed: " + t);
                    }
                }
            };
            XposedHelpers.findAndHookMethod(launcherCls2, "checkDualScreen", dualHook);
            log("hook 13 ok: checkDualScreen width re-apply");
        } catch (Throwable t) {
            log("hook 13 FAILED: " + t);
        }

        // 13a. force the multi-page scroll switch to follow orientation.
        // Stock checkDualScreen sets it true on large-screen devices in BOTH
        // orientations; in portrait that lays out a group of pages and overlaps
        // them. Landscape -> true (grouped pages), portrait -> false (single).
        try {
            final Class<?> wsClsScroll = XposedHelpers.findClass(
                    "com.miui.home.launcher.ScreenView", lpp.classLoader);
            XposedHelpers.findAndHookMethod(wsClsScroll, "setScrollWholeScreen",
                    boolean.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Context app = appContext();
                                if (app == null) {
                                    return;
                                }
                                param.args[0] = isLandscape(modeCtx(app));
                            } catch (Throwable t) {
                                log("scrollWhole hook failed: " + t);
                            }
                        }
                    });
            log("hook 13a ok: setScrollWholeScreen follows orientation");
        } catch (Throwable t) {
            log("hook 13a FAILED: " + t);
        }

        // 13c. neutralise the fold-only layout mode. Stock Workspace picks
        // mode 9 (fold edit / per-page translation) on devices MIUI flags as
        // foldable; its getScreenLayoutX offsets each page, which overlaps the
        // next page on top of the current one. An ordinary phone must use mode
        // 0 (plain left-to-right pages) in every orientation.
        try {
            final Class<?> wsClsMode = XposedHelpers.findClass(
                    "com.miui.home.launcher.ScreenView", lpp.classLoader);
            XposedHelpers.findAndHookMethod(wsClsMode, "setScreenLayoutMode",
                    int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                int mode = (Integer) param.args[0];
                                if (mode == 9) {
                                    param.args[0] = 0;
                                    log("layoutMode 9 -> 0 (fold translation off)");
                                }
                            } catch (Throwable t) {
                                log("layoutMode hook failed: " + t);
                            }
                        }
                    });
            log("hook 13c ok: fold layout mode neutralised");
        } catch (Throwable t) {
            log("hook 13c FAILED: " + t);
        }

        // 13d. onLayout catch-all: re-assert page widths every layout pass so
        // a rotation can never leave stale landscape widths in portrait.
        try {
            final Class<?> wsClsLayout = XposedHelpers.findClass(
                    "com.miui.home.launcher.Workspace", lpp.classLoader);
            XposedHelpers.findAndHookMethod(wsClsLayout, "onLayout",
                    boolean.class, int.class, int.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Context app = appContext();
                                if (app == null) {
                                    return;
                                }
                                loadCfg(app);
                                reapplyPageWidths(param.thisObject, app);
                            } catch (Throwable t) {
                                log("onLayout width hook failed: " + t);
                            }
                        }
                    });
            log("hook 13d ok: onLayout page-width catch-all");
        } catch (Throwable t) {
            log("hook 13d FAILED: " + t);
        }

        // 13b. re-issue the orientation request on config changes. The
        // launcher handles every config change itself (no recreation) and
        // stock RotationHelper.onConfigurationChanged is an empty stub —
        // after a fold transition nothing re-evaluated sRotatable, so the
        // sensor-following request from the unfolded session kept rotating
        // the cover screen.
        try {
            final Class<?> launcherCls3 = XposedHelpers.findClass(
                    "com.miui.home.launcher.Launcher", lpp.classLoader);
            XC_MethodHook renotifyHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    renotifyRotationRequest(param.thisObject);
                    // rotation/fold re-decides which mode's parity applies
                    // (two-up pad vs three-page exempt) — the launcher
                    // handles config changes in place, so without this the
                    // check waits for the next resume
                    postEvenPagesCheck(param.thisObject);
                }
            };
            XposedHelpers.findAndHookMethod(launcherCls3, "onConfigurationChanged",
                    android.content.res.Configuration.class, renotifyHook);
            log("hook 13b ok: Launcher.onConfigurationChanged rotation re-request");
        } catch (Throwable t) {
            log("hook 13b FAILED: " + t);
        }

        // 14. triple snap: FoldScreenIndexCalculator hard-codes "% 2" pair
        // calibration (and even forces the last page back by one), which
        // fights three-page mode. In that mode snap to triple boundaries.
        try {
            final Class<?> calcCls = XposedHelpers.findClass(
                    "com.miui.home.launcher.util.FoldScreenIndexCalculator", lpp.classLoader);
            XposedHelpers.findAndHookMethod(calcCls, "obtainValidCurrentScreenIndex",
                    int.class, int.class, int.class, boolean.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                Context app = appContext();
                                if (!customPagesLandscape(modeCtx(app))) {
                                    return;
                                }
                                int idx = (Integer) param.args[0];
                                int count = (Integer) param.args[1];
                                int clamped = Math.max(0, Math.min(idx, count - 1));
                                param.setResult(clamped - clamped % cfgLandPages);
                            } catch (Throwable t) {
                                log("foldIdx hook failed: " + t);
                            }
                        }
                    });
            log("hook 14 ok: FoldScreenIndexCalculator triple snap");
        } catch (Throwable t) {
            log("hook 14 FAILED: " + t);
        }

        // 14b. multi-page touch: reopen hit-testing for sibling pages.
        // Decompiled launcher 4.39.12.6889: Workspace gates every CellScreen
        // hit-test through isIndexInCurrentScreen(getChildIndex(view)) and
        // returns false for pages outside the mediator's current window. When
        // when the module shows several pages on one screen (1/2/3-page
        // landscape options), the mediator can still track a narrower range,
        // so sibling pages never receive touch — only the first page's icons
        // respond. Reopen the hit-test for every landscape page-count mode;
        // the stock geometric test still rejects genuinely off-screen pages.
        try {
            final Class<?> wsClsTouch = XposedHelpers.findClass(
                    "com.miui.home.launcher.Workspace", lpp.classLoader);
            XposedHelpers.findAndHookMethod(wsClsTouch, "isIndexInCurrentScreen",
                    int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Context app = appContext();
                                if (app == null || !wideMode(modeCtx(app))
                                        || !isLandscape(modeCtx(app))) {
                                    return;
                                }
                                int idx = (Integer) param.args[0];
                                if (idx < 0) {
                                    return;
                                }
                                // Accept every page in custom-page landscape
                                // mode. mCurrentScreenIndex (mediator) and
                                // getChildIndex(view) can be offset by a
                                // minus-one/recommend screen, so any window
                                // arithmetic drops a page (page 3 in testing).
                                // This hook is only the current-screen PRE-
                                // filter inside needTransformedTouchPointInView;
                                // the stock super call still does the real
                                // geometric hit test, so an off-screen page
                                // cannot steal a touch. Returning true simply
                                // lets geometry decide.
                                param.setResult(Boolean.TRUE);
                            } catch (Throwable t) {
                                log("hitTest 14b failed: " + t);
                            }
                        }
                    });
            log("hook 14b ok: multi-page touch hit-test");
        } catch (Throwable t) {
            log("hook 14b FAILED: " + t);
        }

        // 15/16. even-page veto: block removal of the trailing EMPTY page
        // when removing it would break the snap-unit parity. Non-empty
        // pages (user content) always remain removable.
        //
        // Stock deletes a screen through one path only: CellLayout's
        // delete-self runnable -> deleteScreen(long) (DB delete, later
        // bindScreenRemoved -> removeScreen(int)), posted in bulk by
        // checkAllScreensToSelfDelete() after every drop animation, on
        // edit-mode entry/exit and on workspace load. Stock keeps a
        // trailing blank only while items are checked in multi-select
        // (needShowLastEmptyScreen), so our parity page is always
        // prunable to it — including right after a long-press raised the
        // shortcut menu, which never enters an editing state the old
        // edit-only gate could see (PageParity has the decompile detail).
        try {
            final Class<?> workspaceCls2 = XposedHelpers.findClass(
                    "com.miui.home.launcher.Workspace", lpp.classLoader);
            // deleteScreen: reached before anything is mutated — the only
            // place a veto is side-effect free, so it carries the full
            // gate (also while stock is not dragging).
            XposedHelpers.findAndHookMethod(workspaceCls2, "deleteScreen",
                    long.class, parityVetoHook(true));
            // removeScreen: by now the DB row is gone (bindScreenRemoved
            // has already dropped the id) — a veto here strands an orphan
            // page view, so it keeps the legacy edit-mode-only gate.
            XposedHelpers.findAndHookMethod(workspaceCls2, "removeScreen",
                    int.class, parityVetoHook(false));
            log("hook 15/16 ok: even-page removal veto");
        } catch (Throwable t) {
            log("hook 15/16 FAILED: " + t);
        }

        log("init complete");
    }

    /**
     * S1. SystemUI: unlock the unfolded (inner-screen) keyguard orientation.
     *
     * Stock adjustScreenOrientation hard-codes cetus's keyguard window
     * (bouncer / shade / dozing — both screens) to PORTRAIT: the fold
     * escape "(IS_FOLD && !inLargeScreen)" is short-circuited by the
     * "|| Build.DEVICE == cetus" clause, so neither the rotation-allowed
     * setting (KeyguardStateController path) nor inLargeScreen can ever
     * lift the lock — the method's result must be rewritten after it runs.
     * hookAllMethods avoids coupling to the State parameter type.
     *
     * The after-hook runs mid-apply(): applyWindowLayoutParams() later in
     * the same apply() copies mLpChanged into the live window params and
     * pushes them via updateViewLayout, so mutating mLpChanged here is
     * enough — no setAttributes of our own.
     *
     * Gates, in order (the folded cover screen must NEVER be touched):
     *  1. switch off -> no-op;
     *  2. stock result must be PORTRAIT — UNSPECIFIED (unlocked paths) and
     *     every other value pass through untouched, keeping post-unlock
     *     behavior identical to stock;
     *  3. State.inLargeScreen — only the unfolded inner screen is rewritten
     *     to USER (follow the system auto-rotate setting and user rotation);
     *     the folded cover lockscreen keeps its stock PORTRAIT request.
     *
     * Known risk (see README): MIUI likely locks cetus because the gen-1
     * fold landscape keyguard UI was never adapted. Landscape keyguard may
     * show layout issues (clock/date, wallpaper crop, swipe-up gesture area,
     * camera shortcut, notification shade) — verify both orientations live.
     * If AOD (the mDozing path) misbehaves in landscape, add a mDozing gate
     * here —
     *   if (XposedHelpers.getBooleanField(param.args[0], "mDozing")) return;
     * — which restores stock AOD while the lit lockscreen stays rotatable.
     * If landscape keyguard proves unusable overall, ship the switch
     * default-off and note the reason in the module description.
     */
    private static void hookSystemUI(XC_LoadPackage.LoadPackageParam lpp) {
        try {
            final Class<?> nswcCls = XposedHelpers.findClass(
                    "com.android.systemui.statusbar.phone.NotificationShadeWindowControllerImpl",
                    lpp.classLoader);
            XposedBridge.hookAllMethods(nswcCls, "adjustScreenOrientation",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                loadLockRotCfg((Context) XposedHelpers.getObjectField(
                                        param.thisObject, "mContext"));
                                if (!cfgLockRot) {
                                    return; // switch off: stock behavior everywhere
                                }
                                WindowManager.LayoutParams lp =
                                        (WindowManager.LayoutParams) XposedHelpers.getObjectField(
                                                param.thisObject, "mLpChanged");
                                // 1 = SCREEN_ORIENTATION_PORTRAIT; the unlocked
                                // path writes -1 (UNSPECIFIED) and stays untouched
                                if (lp.screenOrientation != 1) {
                                    return;
                                }
                                // only the unfolded inner screen — the folded
                                // cover lockscreen request is never modified
                                if (!XposedHelpers.getBooleanField(
                                        param.args[0], "inLargeScreen")) {
                                    return;
                                }
                                lp.screenOrientation = 2; // SCREEN_ORIENTATION_USER
                                log("keyguard orientation PORTRAIT -> USER"
                                        + " (inLargeScreen=true)");
                            } catch (Throwable t) {
                                log("keyguard rotation hook failed: " + t);
                            }
                        }
                    });
            log("hook S1 ok: NotificationShadeWindowControllerImpl.adjustScreenOrientation");
        } catch (Throwable t) {
            log("hook S1 FAILED: " + t);
        }
    }

    // ================== system_server: inner-screen free rotation ============

    /** Stock camera apps, excluded in every state and never configurable —
     *  imaging direction follows the sensor (2026-10-31 `pm list packages`
     *  verified set). Embedded-config packages stay excluded too: unlocking
     *  them crashed MIUI's embedding extension on the landscape inner screen
     *  (Weibo -> MiuiSplitController "Invalid Task id"); the record-level
     *  isEmbedded() gate below keeps that lesson enforced. */
    private static final HashSet<String> CAMERA_PKGS = new HashSet<String>(Arrays.asList(
            "com.android.camera", "com.android.cameraextensions", "com.xiaomi.cameratools"));

    /**
     * Weak registry of activities whose locked orientation may be rewritten.
     * Key: the ActivityRecord instance itself — W1 registers param.thisObject
     * and W2/W3 query the very same reference, so lookups need no reflective
     * field reads; a token (IBinder) key would add one on each side with no
     * benefit. Synchronized wrapper: orientation evaluation runs under WMS
     * locks from several threads. Value: the stock requested orientation at
     * registration time — the source for restoring stock behavior when the
     * master switch goes off or the package is excluded.
     */
    private static final Map<Object, Integer> ROT_REG =
            Collections.synchronizedMap(new WeakHashMap<Object, Integer>());

    private static Class<?> actRecCls;
    private static Class<?> wcCls;
    private static Context sysCtx;
    private static HandlerThread cfgThread;
    private static Handler cfgHandler;
    private static volatile boolean sysCfgReady;
    private static volatile boolean cfgFreeRot = true;
    private static volatile HashSet<String> cfgExclude = new HashSet<String>();
    /** Last private-prefs reload attempt (uptime ms); guards the 500 ms poll. */
    private static volatile long lastCfgPoll;
    private static final long CFG_POLL_MS = 500;
    private static final Object CFG_POLL_LOCK = new Object();

    /** Rewrite logging capped per package — W2 sits on a recursive hot path
     *  and must not flood logcat during rotation. */
    private static final HashMap<String, Integer> REWRITE_LOGGED = new HashMap<String, Integer>();

    /** W4 state: whether the folded cover pin is currently applied (for
     *  transition logging only). */
    private static volatile boolean w4FoldedPinned;

    // ==================== engine mode ========================================
    //
    // The owner asked to "remove all cetus restrictions and treat the device
    // like later folds". The full MIUI fold orientation engine ships in
    // miui-services.jar (MiuiOrientationImpl) but is dormant: isEnabled()
    // = prop && MIUI-optimization && smart-rotation setting, all false on
    // cetus. IS_FOLD however is true (persist.sys.muiltdisplay_type=2) and
    // the impl is complete. Lighting it up replaces W1-W5 wholesale:
    //  - write-time request neutralization (info.screenOrientation=-1 +
    //    super(-1)) — starting windows are consistent by construction, the
    //    whole flash/pause cluster dissolves;
    //  - native per-display rotation-lock separation: outer pair LOCKED/
    //    portrait (free-rotating apps stay portrait on the cover), explicit
    //    landscape (video fullscreen) still rotates, inner screen free;
    //  - embedded/parallel-window records exempted natively (stock) — the
    //    engine never sees them, and its write path skips every multi-window
    //    record outright; E1 bridges both gaps (E1a: embedding controller
    //    read-point config gate, rule-true apps only; E1b: write-point
    //    neutralization for parallel-window records — see
    //    hookEmbeddingRotation);
    //  - per-package allowlist persisted to a settings file.
    // The engine's inner unlock is allowlist-based, so this module bridges
    // its exclusion semantics onto it: user settings = all installed
    // packages - user exclusions - camera - launcher (the launcher keeps
    // its own rotation hooks). W1-W5 stay in the source as a fallback for
    // ROMs without the impl class but are not registered in engine mode. */
    private static volatile boolean engineSynced;
    private static final HashSet<String> engineSyncedExclude = new HashSet<String>();
    private static final Object ENGINE_SYNC_LOCK = new Object();
    private static boolean engineMode;
    private static volatile boolean engineDiagLogged;
    private static volatile boolean engineFirstCallLogged;
    /** system_server classloader captured in engine mode — the legacy
     *  actRecCls resolution never runs there, and systemContext() needs a
     *  loader that can see android.app.ActivityThread. */
    private static ClassLoader sysLoader;

    /** Engine mode: light up the dormant MIUI fold orientation engine and
     *  bridge the exclusion list onto its per-package allowlist. Returns
     *  false when the impl class is unavailable (legacy W1-W5 then apply). */
    private static boolean hookEngineMode(XC_LoadPackage.LoadPackageParam lpp) {
        final Class<?> implCls;
        try {
            implCls = XposedHelpers.findClass(
                    "com.android.server.wm.MiuiOrientationImpl", lpp.classLoader);
            sysLoader = lpp.classLoader;
        } catch (Throwable t) {
            log("engine mode unavailable: " + t);
            return false;
        }
        try {
            // diagnostic: which class does MiuiStubUtil actually serve for
            // the stub? A device-specific subclass would dodge the method
            // hook below.
            final Class<?> stubCls = XposedHelpers.findClass(
                    "com.android.server.wm.MiuiOrientationStub", lpp.classLoader);
            XposedBridge.hookAllMethods(stubCls, "get", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                    if (param.getResult() != null && !engineDiagLogged) {
                        engineDiagLogged = true;
                        log("E0 diag: stub impl class = "
                                + param.getResult().getClass().getName());
                    }
                }
            });
        } catch (Throwable t) {
            log("E0 diag hook failed: " + t);
        }
        try {
            XposedBridge.hookAllMethods(implCls, "isEnabled", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                    try {
                        if (!engineFirstCallLogged) {
                            engineFirstCallLogged = true;
                            log("E0 first isEnabled invocation");
                        }
                        if (!freeRotOn()) {
                            return; // switch off: engine dormant, stock everywhere
                        }
                        param.setResult(true);
                        Object impl = param.thisObject;
                        boolean dirty;
                        synchronized (ENGINE_SYNC_LOCK) {
                            dirty = !engineSynced || !engineSyncedExclude.equals(cfgExclude);
                        }
                        if (dirty) {
                            scheduleEngineAllowlistSync(impl);
                        }
                    } catch (Throwable t) {
                        log("E0 failed: " + t);
                    }
                }
            });
            log("hook E0 ok: MiuiOrientationImpl.isEnabled (engine mode)");
            return true;
        } catch (Throwable t) {
            log("hook E0 FAILED: " + t);
            return false;
        }
    }

    private static void scheduleEngineAllowlistSync(final Object impl) {
        Handler h = cfgHandler;
        if (h == null) {
            return; // config thread not up yet — the next isEnabled retries
        }
        h.post(new Runnable() {
            @Override public void run() {
                syncEngineAllowlist(impl);
            }
        });
    }

    /** Rebuild the engine's user allowlist = all installed packages minus
     *  user exclusions, camera and the launcher (the launcher keeps its own
     *  rotation hooks; camera apps keep stock via the engine's own camera
     *  strategy). "nr" carries the FULL_LANDSCAPE enable bit; the engine
     *  persists the map to its settings file. Runs off the WMS locks. */
    private static void syncEngineAllowlist(Object impl) {
        synchronized (ENGINE_SYNC_LOCK) {
            if (engineSynced && engineSyncedExclude.equals(cfgExclude)) {
                return;
            }
        }
        try {
            Context ctx = sysCtx;
            PackageManager pm = ctx.getPackageManager();
            ArrayList<String> allow = new ArrayList<String>();
            for (PackageInfo pi : pm.getInstalledPackages(0)) {
                if (pi == null || pi.packageName == null) {
                    continue;
                }
                String pkg = pi.packageName;
                if (pkg.equals("com.miui.home")
                        || CAMERA_PKGS.contains(pkg)
                        || cfgExclude.contains(pkg)) {
                    continue;
                }
                allow.add(pkg);
            }
            java.io.PrintWriter pw = new java.io.PrintWriter(new java.io.StringWriter());
            Object manager = XposedHelpers.callMethod(impl, "getPackageManager");
            XposedHelpers.callMethod(manager, "clearUserSettings");
            XposedHelpers.callMethod(impl, "setUserSettings", pw,
                    allow.toArray(new String[0]), "nr");
            synchronized (ENGINE_SYNC_LOCK) {
                engineSyncedExclude.clear();
                engineSyncedExclude.addAll(cfgExclude);
                engineSynced = true;
            }
            log("engine allowlist synced: " + allow.size() + " packages, excluded "
                    + cfgExclude.size());
        } catch (Throwable t) {
            log("engine allowlist sync failed: " + t);
        }
    }

    /**
     * E5 — reapply the current screen's saved lock once after boot. The
     * first fold callback can precede default-display setup, and the ROM's
     * constructor only applies its stored pairs when its per-screen cache
     * changes, not when the active (global) settings differ.
     */
    private static void hookBootRotationRestore(XC_LoadPackage.LoadPackageParam lpp) {
        if (!"cetus".equals(Build.DEVICE)) {
            return;
        }
        try {
            final Class<?> stub = XposedHelpers.findClass(
                    "com.android.server.wm.MiuiOrientationStub", lpp.classLoader);
            XposedHelpers.findAndHookMethod("com.android.server.wm.WindowManagerService",
                    lpp.classLoader, "systemReady", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            if (param.getThrowable() != null) {
                                return;
                            }
                            try {
                                final Object wms = param.thisObject;
                                final Context ctx = (Context) XposedHelpers.getObjectField(wms, "mContext");
                                Object policy = XposedHelpers.getObjectField(wms, "mPolicy");
                                final Object fold = XposedHelpers.getObjectField(policy, "mDisplayFoldController");
                                if (fold == null) {
                                    return;
                                }
                                // Same handler as setDeviceFolded: the ROM setter must
                                // still see the posture that selected the saved pair.
                                Handler handler = (Handler) XposedHelpers.getObjectField(fold, "mHandler");
                                ctx.registerReceiver(new BroadcastReceiver() {
                                    @Override public void onReceive(Context context, Intent intent) {
                                        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
                                            return;
                                        }
                                        try {
                                            ctx.unregisterReceiver(this);
                                            restoreBootRotation(wms, ctx, fold, stub);
                                        } catch (Throwable t) {
                                            log("E5 boot rotation restore skipped: " + t);
                                        }
                                    }
                                }, new IntentFilter(Intent.ACTION_BOOT_COMPLETED), null, handler);
                            } catch (Throwable t) {
                                log("E5 boot receiver unavailable: " + t);
                            }
                        }
                    });
            log("hook E5 ok: per-screen rotation restore after boot");
        } catch (Throwable t) {
            log("hook E5 FAILED: " + t);
        }
    }

    private static void restoreBootRotation(Object wms, Context ctx, Object fold, Class<?> stub) {
        // BOOT_COMPLETED runs after first unlock; refresh even if the last
        // prefs poll just ran while credential-protected prefs were locked.
        ensureSysCfg();
        if (!sysCfgReady) {
            return;
        }
        pollCfgIfDue(true);
        if (!cfgFreeRot || !Boolean.TRUE.equals(XposedHelpers.getStaticObjectField(stub, "IS_FOLD"))) {
            return;
        }
        final Boolean folded;
        final int savedMode;
        final int savedRotation;
        synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
            folded = (Boolean) XposedHelpers.getObjectField(fold, "mFolded");
            if (folded == null) {
                return; // unknown, not unfolded; let the first ROM fold callback apply it
            }
            Object engine = XposedHelpers.callStaticMethod(stub, "get");
            if (!Boolean.TRUE.equals(XposedHelpers.callMethod(engine, "isEnabled"))) {
                return;
            }
            Object dc = XposedHelpers.callMethod(wms, "getDefaultDisplayContentLocked");
            Object rotation = XposedHelpers.callMethod(dc, "getDisplayRotation");
            savedMode = (Integer) XposedHelpers.callMethod(engine,
                    "getUserRotationModeFromSettings", folded);
            savedRotation = (Integer) XposedHelpers.callMethod(engine,
                    "getUserRotationFromSettings", folded);
            // Read the provider values, not the cache: a SettingsObserver
            // notification from the user's latest toggle can still be queued.
            final int currentUser = -2; // UserHandle.USER_CURRENT, same as DisplayRotation
            int autoRotate = (Integer) XposedHelpers.callStaticMethod(Settings.System.class,
                    "getIntForUser", ctx.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION,
                    0, currentUser);
            int activeRotation = (Integer) XposedHelpers.callStaticMethod(Settings.System.class,
                    "getIntForUser", ctx.getContentResolver(), Settings.System.USER_ROTATION,
                    0, currentUser);
            if (!OrientationPolicy.needsBootRestore(savedMode, savedRotation, autoRotate, activeRotation)) {
                return;
            }
            XposedHelpers.callMethod(rotation, "setUserRotation", savedMode, savedRotation);
            // Read back into DisplayRotation while the same posture still
            // holds. The async observer may suppress its own rotation pass
            // if a boot fold left needUpdateOrientationForFold set.
            XposedHelpers.callMethod(rotation, "updateSettings");
        }
        XposedHelpers.callMethod(wms, "updateRotation", true, false);
        log("E5 reapplied " + (folded ? "outer" : "inner") + " rotation settings at boot: mode="
                + savedMode + " rotation=" + savedRotation);
    }

    /**
     * E1 — parallel-window (embedded / magic-window) rotation bridge, two
     * halves. The E0 engine exempts multi-window records from its write path
     * (ActivityRecord.setOrientation MIUI patch: inMultiWindowMode -> super
     * straight, the requested value stands) and exempts embedded records from
     * its evaluation entirely (isNeedUpdateConfig -> false); parallel windows
     * are therefore governed by the embedding controller, whose rotation
     * support is compiled off on cetus (config_embedded_activity_rotate,
     * 0x11050022, false).
     *
     * a) read-point config gate: raise mSupportGlobalRotation per call in
     *    shouldOverrideOrientation (the field's only reader, decompiled
     *    miui-embedding-window.jar). Lets rule-true embedded apps rotate
     *    through the ROM's own path, stock gates (visibility, folding)
     *    untouched. Device-verified limit: self-adapt parallel-window apps
     *    (WeChat) fail the DYNAMIC isEmbeddingEnabledForPackage check
     *    permanently even though the static rule dump says enabled, so (a)
     *    never fires for them — hence (b).
     *
     * b) write-point neutralization for parallel-window records: their
     *    runtime setRequestedOrientation calls are never neutralized by the
     *    engine (the multi-window exemption), so an app calling
     *    setRequestedOrientation(PORTRAIT) from a pane pins the whole app —
     *    and the display — portrait (WeChat article page: manifest is
     *    UNSPECIFIED, the page requests PORTRAIT at runtime; plain parallel
     *    windows had appeared to work only because unspecified records
     *    follow the free display rotation). (b) absorbs concrete requests
     *    under the same gates and tradeoffs as legacy W1: switch on, not
     *    camera or excluded, parallel-window only (live isEmbedded() or
     *    magic-window mode 101 — split-screen, freeform and PIP keep stock;
     *    fullscreen records stay with the engine's own path), unfolded, not
     *    MIUI size-compat; engine case-1 parity double-write (args[0]=-1 +
     *    info.screenOrientation=-1). Registered in ROT_REG only as bookkeeping:
     *    in engine mode nothing walks the registry to restore (the
     *    restoreStockOrientation callers live in the unregistered legacy
     *    W2/W3), so a switch-off/exclusion reaches standing pins through the
     *    E2/E3 read-point gates instead; records already absorbed keep -1
     *    until the app re-issues or the activity is recreated (same known
     *    residual family as the engine's own allowlist staleness).
     */
    private static void hookEmbeddingRotation(XC_LoadPackage.LoadPackageParam lpp) {
        final Class<?> ctrlCls;
        try {
            ctrlCls = XposedHelpers.findClass(
                    "com.android.server.wm.MiuiActivityEmbeddingController", lpp.classLoader);
        } catch (Throwable t) {
            log("E1 unavailable (no embedding controller): " + t);
            return;
        }
        try {
            // a) hookAllMethods by name: avoids coupling to the ActivityRecord
            // parameter type, same rationale as S1/W5
            XposedBridge.hookAllMethods(ctrlCls, "shouldOverrideOrientation",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                if (!freeRotOn()) {
                                    param.setResult(false); // d: stock everywhere
                                    return;
                                }
                                String pkg = pkgOf(param.args[0]);
                                if (pkg != null && (CAMERA_PKGS.contains(pkg)
                                        || cfgExclude.contains(pkg))) {
                                    param.setResult(false); // c/e: manifest orientation stands
                                    return;
                                }
                                // open the ROM's config gate for this evaluation;
                                // stock gates below keep their full meaning
                                XposedHelpers.setBooleanField(
                                        param.thisObject, "mSupportGlobalRotation", true);
                            } catch (Throwable t) {
                                // any failure keeps the stock (locked) decision
                            }
                        }
                    });
            log("hook E1a ok: embedding controller config gate (rule-true apps)");
        } catch (Throwable t) {
            log("hook E1a FAILED: " + t);
        }
        // b) engine-mode twin of legacy W1, scoped to parallel windows
        final Class<?> actRecCls;
        final Class<?> wcCls;
        try {
            actRecCls = XposedHelpers.findClass(
                    "com.android.server.wm.ActivityRecord", lpp.classLoader);
            wcCls = XposedHelpers.findClass(
                    "com.android.server.wm.WindowContainer", lpp.classLoader);
        } catch (Throwable t) {
            log("E1b unavailable (ActivityRecord/WindowContainer): " + t);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(actRecCls, "setOrientation",
                    int.class, wcCls, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                int req = (Integer) param.args[0];
                                if (req == -1 || req == -2 || req == 3) {
                                    return; // follow/unset/behind: nothing to absorb
                                }
                                if (!freeRotOn()) {
                                    return; // d — also the restore re-entry path
                                }
                                Object r = param.thisObject;
                                String pkg = pkgOf(r);
                                if (pkg == null || CAMERA_PKGS.contains(pkg)
                                        || cfgExclude.contains(pkg)) {
                                    return; // c/e — restore reachability
                                }
                                if (!parallelWindow(r)) {
                                    return; // fullscreen: the engine's own path owns it
                                }
                                // f: parallel-window records live on the inner
                                // display — the per-record smallestScreenWidthDp
                                // check is meaningless here (a magic-window pane
                                // merges sw338dp, would always read "folded").
                                // Gate on the ROM's global fold state only; any
                                // failure closes to "no rewrite" (cover guarantee)
                                try {
                                    Object policy = XposedHelpers.getObjectField(
                                            XposedHelpers.getObjectField(
                                                    XposedHelpers.getObjectField(
                                                    r, "mAtmService"), "mWindowManager"),
                                            "mPolicy");
                                    if ((Boolean) XposedHelpers.callMethod(
                                            policy, "isDisplayFolded")) {
                                        return;
                                    }
                                } catch (Throwable t) {
                                    return;
                                }
                                try {
                                    if ((Boolean) XposedHelpers.callMethod(
                                            r, "inMiuiSizeCompatMode")) {
                                        return; // size-compat letterbox keeps stock
                                    }
                                } catch (Throwable t) {
                                    return; // missing API closes to "no rewrite"
                                }
                                param.args[0] = -1;
                                setInfoOrientation(r, -1);
                                ROT_REG.put(r, req);
                                logRewrite("E1", pkg);
                            } catch (Throwable t) {
                                log("E1b failed: " + t);
                            }
                        }
                    });
            log("hook E1b ok: parallel-window write neutralization"
                    + " (ActivityRecord.setOrientation)");
        } catch (Throwable t) {
            log("hook E1b FAILED: " + t);
        }
    }

    /** E1b scope: MIUI parallel-window records only — live isEmbedded() or
     *  the magic-window windowing mode (101, "miui-magic-windows"). Live
     *  checks, not the ctor-final mMiuiEmbeddingEnabled flag: that flag is
     *  sampled once at record creation from the dynamic embedding rule,
     *  which is permanently false for self-adapt apps like WeChat. Split
     *  screen, freeform and PIP fail both checks and keep stock; fullscreen
     *  records fail both too (the engine's own write path owns them). */
    private static boolean parallelWindow(Object r) {
        try {
            if ((Boolean) XposedHelpers.callMethod(r, "isEmbedded")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            return (Integer) XposedHelpers.callMethod(r, "getWindowingMode") == 101;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * E2/E3 — read-point portrait-pin mask (1.9.2). On-device evidence
     * (2026-11-22): the engine's write path only neutralizes
     * construction-time (manifest-declared) orientations — Settings'
     * manifest PORTRAIT is ctor-neutralized with the engine's
     * Inner/Outer signature, but a runtime setRequestedOrientation call
     * from a manifest-UNSPECIFIED record stands untouched (WeChat article
     * page with MIUI parallel view off: mOrientation=PORTRAIT standing,
     * display dragged back to portrait). E1b covers that at the write
     * point only for embedding-organized panes; plain fullscreen records
     * fall through both layers. Instead of another write-point branch,
     * the mask sits at the single evaluation choke point that display
     * rotation (E2: ActivityRecord.getOrientation) and config
     * propagation (E3: getRequestedConfigurationOrientation — else the
     * window renders portrait inside an already-rotated display, legacy
     * W3's lesson) both consult: an app-forced PORTRAIT-family answer is
     * re-answered "unspecified" so the display follows the sensor.
     * No record state is written, so exclusion restores stock instantly
     * (nothing to undo) and the engine keeps owning ctor-time handling
     * (starting windows stay flash-free). Gates, cheapest first: result
     * predicate (a: portrait-pin family only — USER/LOCKED are the
     * user's rotation-lock will, the landscape family passes per the
     * engine's own philosophy), switch (d), camera/excluded (c/e —
     * reachability of the stock answer), ROM-global fold state (f), form
     * scope (g: fullscreen + panes, system split-screen/freeform/PIP
     * keep stock). Semantics live in OrientationPolicy, JVM-tested. */
    private static void hookReadPointMask(XC_LoadPackage.LoadPackageParam lpp) {
        final Class<?> actRecCls;
        final Class<?> wcCls;
        try {
            actRecCls = XposedHelpers.findClass(
                    "com.android.server.wm.ActivityRecord", lpp.classLoader);
            wcCls = XposedHelpers.findClass(
                    "com.android.server.wm.WindowContainer", lpp.classLoader);
        } catch (Throwable t) {
            log("E2 unavailable (ActivityRecord/WindowContainer): " + t);
            return;
        }
        // E2 — display-rotation preference read point. This ROM overrides
        // getOrientation(int) on ActivityRecord without calling super, so the
        // WindowContainer base version never fires for activities (verified
        // while building legacy W2, same target).
        try {
            XposedHelpers.findAndHookMethod(actRecCls, "getOrientation",
                    int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                int cur = (Integer) param.getResult();
                                if (!OrientationPolicy.isPortraitPin(cur)) {
                                    return; // a: follow / user-will / landscape pass
                                }
                                if (!freeRotOn()) {
                                    return; // d
                                }
                                Object r = param.thisObject;
                                String pkg = pkgOf(r);
                                if (pkg == null || CAMERA_PKGS.contains(pkg)
                                        || cfgExclude.contains(pkg)) {
                                    return; // c/e — the stock answer stands
                                }
                                if (foldedGlobal(r)) {
                                    return; // f — cover display never masked
                                }
                                if (!maskScope(r)) {
                                    return; // g — system multi-window keeps stock
                                }
                                param.setResult(OrientationPolicy.UNSPECIFIED);
                                logRewrite("E2", pkg);
                            } catch (Throwable t) {
                                // any failure keeps the stock result
                            }
                        }
                    });
            log("hook E2 ok: getOrientation portrait-pin mask");
        } catch (Throwable t) {
            log("hook E2 FAILED: " + t);
        }
        // E3 — config-orientation read point, record variant only. The
        // stock result maps the record's orientation to
        // ORIENTATION_PORTRAIT/LANDSCAPE only when a fixed orientation is
        // requested; the mask rewrites the portrait case to UNDEFINED so the
        // handed configuration agrees with the freed display.
        try {
            XposedHelpers.findAndHookMethod(wcCls, "getRequestedConfigurationOrientation",
                    boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                if (!actRecCls.isInstance(param.thisObject)) {
                                    return;
                                }
                                if (Boolean.TRUE.equals(param.args[0])) {
                                    return; // display-level variant — no activity
                                }
                                if ((Integer) param.getResult() != 1) {
                                    return; // a mapped: ORIENTATION_PORTRAIT only
                                }
                                if (!freeRotOn()) {
                                    return; // d
                                }
                                Object r = param.thisObject;
                                String pkg = pkgOf(r);
                                if (pkg == null || CAMERA_PKGS.contains(pkg)
                                        || cfgExclude.contains(pkg)) {
                                    return; // c/e
                                }
                                if (foldedGlobal(r)) {
                                    return; // f
                                }
                                if (!maskScope(r)) {
                                    return; // g
                                }
                                param.setResult(0); // Configuration.ORIENTATION_UNDEFINED
                                logRewrite("E3", pkg);
                            } catch (Throwable t) {
                                // any failure keeps the stock result
                            }
                        }
                    });
            log("hook E3 ok: getRequestedConfigurationOrientation portrait-pin mask");
        } catch (Throwable t) {
            log("hook E3 FAILED: " + t);
        }
    }

    /** f-gate for the read-point mask: ROM-global fold state only. The
     *  per-record smallestScreenWidthDp backstop (legacy folded()) reads a
     *  pane's merged sw338dp as "folded" and would close the mask on
     *  exactly the pane records it must cover (the E1b lesson); the fold
     *  state is one physical fact. Any failure closes to "no mask",
     *  keeping the cover-screen guarantee. */
    private static boolean foldedGlobal(Object r) {
        try {
            Object policy = XposedHelpers.getObjectField(
                    XposedHelpers.getObjectField(
                            XposedHelpers.getObjectField(r, "mAtmService"), "mWindowManager"),
                    "mPolicy");
            return (Boolean) XposedHelpers.callMethod(policy, "isDisplayFolded");
        } catch (Throwable t) {
            return true;
        }
    }

    /** g-gate for the read-point mask: plain fullscreen or embedding-
     *  organized pane (or magic-window mode 101) — system split-screen /
     *  freeform / PIP keep their own orientation governance. Reflection
     *  failures pass conservative defaults so the scope closes. */
    private static boolean maskScope(Object r) {
        boolean multiWindow = true;
        try {
            multiWindow = (Boolean) XposedHelpers.callMethod(r, "inMultiWindowMode");
        } catch (Throwable ignored) {
        }
        boolean embedded = false;
        try {
            embedded = (Boolean) XposedHelpers.callMethod(r, "isEmbedded");
        } catch (Throwable ignored) {
        }
        int mode = 0;
        try {
            Object m = XposedHelpers.callMethod(r, "getWindowingMode");
            if (m instanceof Integer) {
                mode = (Integer) m;
            }
        } catch (Throwable ignored) {
        }
        return OrientationPolicy.inMaskScope(multiWindow, embedded, mode);
    }

    /**
     * E4 — status-bar appearance memo (1.9.5). On-device Perfetto evidence
     * (2026-11-25, cetus, IT Home dual pane): turning portrait -> landscape
     * stalls the pane resize for 4-11 s while stock portrait -> landscape
     * takes 0.3-0.5 s. The stall is not the app and not the embedding
     * organizer: it is WindowManagerServiceImpl.createAppearance, called
     * once per window per layout pass from DisplayPolicy.applyPostLayoutPolicy
     * with the window manager global lock held. It crops the cached blur
     * wallpaper bitmap and walks it pixel by pixel (getPixel + four
     * Color.* calls) to pick the status-bar icon appearance. Its caller
     * keeps a SINGLE-SLOT cache per side and refuses to cache a -1 result,
     * so two embedding panes asking with different rects evict each other
     * and every pass re-samples both: 91 passes >50 ms, mean 158 ms, 99.9%
     * on-CPU, spread over 23 binder threads — every relayout caller pays it
     * while holding the lock, so the pane's own config change queues behind
     * a saturated lock.
     *
     * createAppearance is a pure function of (bitmap pixels, rect), so
     * memoising it is byte-identical: same int out, including the -1
     * "outside the bitmap" answer the stock cache drops. Keyed weakly by
     * bitmap identity, so a wallpaper change invalidates everything and no
     * stale bitmap is pinned. Nothing is written to stock state, and with
     * the hook absent the ROM behaves exactly as before — no switch, no
     * restore path, no behavioural change to undo.
     *
     * Registered in engine mode only (the mode this ROM uses; the legacy
     * W1-W5 fallback never runs here).
     */
    private static final AppearanceMemo APPEARANCE_MEMO = new AppearanceMemo();
    private static boolean memoFirstCall;
    private static boolean memoFirstHit;

    private static void hookAppearanceMemo(XC_LoadPackage.LoadPackageParam lpp) {
        final Class<?> implCls;
        try {
            implCls = XposedHelpers.findClass(
                    "com.android.server.wm.WindowManagerServiceImpl", lpp.classLoader);
        } catch (Throwable t) {
            log("E4 unavailable (no WindowManagerServiceImpl): " + t);
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(implCls, "createAppearance",
                    android.graphics.Rect.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object bmp = blurBitmap(param.thisObject);
                                android.graphics.Rect r =
                                        (android.graphics.Rect) param.args[0];
                                if (bmp == null || r == null) {
                                    return; // nothing to key on: stock path
                                }
                                Integer hit = APPEARANCE_MEMO.lookup(
                                        bmp, r.left, r.top, r.right, r.bottom);
                                if (hit == null) {
                                    return;
                                }
                                param.setResult(hit);
                                if (!memoFirstHit) {
                                    memoFirstHit = true;
                                    log("E4 hit: createAppearance(" + r + ") -> " + hit
                                            + " reused (sampling skipped)");
                                }
                            } catch (Throwable t) {
                                // any failure keeps the stock sample
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.getThrowable() != null) {
                                    return; // stock threw: nothing to memoise
                                }
                                Object res = param.getResult();
                                if (!(res instanceof Integer)) {
                                    return;
                                }
                                Object bmp = blurBitmap(param.thisObject);
                                android.graphics.Rect r =
                                        (android.graphics.Rect) param.args[0];
                                if (bmp == null || r == null) {
                                    return;
                                }
                                APPEARANCE_MEMO.remember(bmp, r.left, r.top,
                                        r.right, r.bottom, ((Integer) res).intValue());
                                if (!memoFirstCall) {
                                    memoFirstCall = true;
                                    log("E4 armed: createAppearance(" + r + ") sampled once,"
                                            + " repeats reuse it");
                                }
                            } catch (Throwable t) {
                                // keep the stock result
                            }
                        }
                    });
            log("hook E4 ok: status-bar appearance memo");
        } catch (Throwable t) {
            log("hook E4 FAILED: " + t);
        }
    }

    /** The bitmap createAppearance reads, or null. Field read only: this
     *  runs on every layout pass, so no method resolution. */
    private static Object blurBitmap(Object impl) {
        try {
            return XposedHelpers.getObjectField(impl, "mBlurWallpaperBmp");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * W1/W2(/W3) — make every registered app follow rotation on the unfolded
     * inner display. Gate order below is part of the spec (cheapest first):
     *  a) requested/current ∉ {UNSPECIFIED(-1), UNSET(-2), BEHIND(3)} — the
     *     first two already follow or are invisible; BEHIND propagates
     *     "inherit the next activity" (WindowContainer aggregate walk) and
     *     must stay coupled to its host, e.g. dialog activities;
     *  b) member of ROT_REG (empty registry bails the whole W2 hot path);
     *  c) not a stock camera package (before any config dependency — holds
     *     even before the settings provider is up);
     *  d) master switch cetus_free_rot on;
     *  e) package not on the user exclusion list cetus_free_rot_exclude
     *     (semicolon-separated; only semantic: apps on the list keep stock
     *     orientation, all others follow);
     *  f) record lives on the unfolded inner display — live
     *     smallestScreenWidthDp >= 600 per evaluation; any failure closes to
     *     "no rewrite". Hard guarantee that the folded cover screen keeps
     *     stock behavior;
     *  g) not embedded/parallel-window, not multi-window, not MIUI
     *     size-compat (isEmbedded / inMultiWindowMode /
     *     inMiuiSizeCompatMode — all three verified in this ROM; a missing
     *     API closes to "no rewrite").
     */
    private static void hookSystemServer(XC_LoadPackage.LoadPackageParam lpp) {
        if (hookEngineMode(lpp)) {
            hookEmbeddingRotation(lpp);
            hookReadPointMask(lpp);
            hookAppearanceMemo(lpp);
            hookBootRotationRestore(lpp);
            log("system_server: ENGINE MODE active (W1-W5 superseded, not registered)");
            return;
        }
        // ---- legacy W1-W5 below: fallback for ROMs without the impl class ----
        try {
            actRecCls = XposedHelpers.findClass(
                    "com.android.server.wm.ActivityRecord", lpp.classLoader);
            wcCls = XposedHelpers.findClass(
                    "com.android.server.wm.WindowContainer", lpp.classLoader);
        } catch (Throwable t) {
            log("system_server class resolve FAILED: " + t);
            return;
        }
        log("attached to system_server");

        // W1. registration only — no stock field is ever written. The
        // 2-arg override is the only setOrientation declared on
        // ActivityRecord: the constructor's single-arg call funnels here
        // through WindowContainer's virtual dispatch, as does every
        // setRequestedOrientation path that is not intercepted by a MIUI
        // stub (those paths belong to embedded/freeform — excluded by g).
        try {
            XposedHelpers.findAndHookMethod(actRecCls, "setOrientation",
                    int.class, wcCls, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                int req = (Integer) param.args[0];
                                if (req == -1 || req == -2 || req == 3) {
                                    return;
                                }
                                if (XposedHelpers.getBooleanField(
                                        param.thisObject, "firstWindowDrawn")) {
                                    return; // construction-time requests only
                                }
                                String pkg = pkgOf(param.thisObject);
                                if (pkg == null || CAMERA_PKGS.contains(pkg)) {
                                    return;
                                }
                                ROT_REG.put(param.thisObject, req);
                                log("W1 registered: " + pkg);
                                // Neutralize the request itself — the
                                // disabled engine's FULL_LANDSCAPE case-1
                                // does exactly this (info.screenOrientation
                                // = -1 + super(-1)): the starting window
                                // (rendered from info) and the first layout
                                // then already follow rotation — no one-
                                // frame portrait flash. All gates must pass,
                                // otherwise the stock request stands and
                                // W2/W3 keep guarding the read points.
                                if (!freeRotOn()) {
                                    return; // d
                                }
                                if (cfgExclude.contains(pkg)) {
                                    return; // e
                                }
                                if (folded(param.thisObject)) {
                                    return; // f
                                }
                                if (!windowingAllowed(param.thisObject)) {
                                    return; // g
                                }
                                param.args[0] = -1;
                                setInfoOrientation(param.thisObject, -1);
                                logRewrite("W1", pkg);
                            } catch (Throwable t) {
                                log("W1 failed: " + t);
                            }
                        }
                    });
            log("hook W1 ok: ActivityRecord.setOrientation");
        } catch (Throwable t) {
            log("hook W1 FAILED: " + t);
        }

        // W2. the orientation preference read point. This ROM overrides
        // getOrientation(int) on ActivityRecord without calling super
        // (services.jar ~7206) — the WindowContainer base version never
        // fires for activities, hooking it was verified to be zero-trigger.
        // Result rewrite to UNSPECIFIED equals the disabled engine's
        // FULL_LANDSCAPE branch: the display follows auto-rotate and the
        // control-center rotation lock.
        try {
            XposedHelpers.findAndHookMethod(actRecCls, "getOrientation",
                    int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                if (ROT_REG.isEmpty() || !ROT_REG.containsKey(param.thisObject)) {
                                    return; // b (fast bail on the hot path)
                                }
                                String pkg = pkgOf(param.thisObject);
                                if (pkg == null) {
                                    return;
                                }
                                // d/e double as the restore gate and MUST run
                                // before predicate (a): a neutralized record
                                // stores -1, which (a) bails on — restore
                                // would be unreachable for exactly the
                                // records that need it (observed: exclusion
                                // and switch-off only applied after the app
                                // was killed from recents)
                                if (!freeRotOn()) {
                                    restoreStockOrientation(param.thisObject); // d
                                    return;
                                }
                                if (cfgExclude.contains(pkg)) {
                                    restoreStockOrientation(param.thisObject); // e
                                    return;
                                }
                                int cur = (Integer) param.getResult();
                                if (cur == -1 || cur == -2 || cur == 3) {
                                    return; // a: already follow / unset / behind
                                }
                                if (CAMERA_PKGS.contains(pkg)) {
                                    return; // c
                                }
                                if (folded(param.thisObject)) {
                                    return; // f
                                }
                                if (!windowingAllowed(param.thisObject)) {
                                    return; // g
                                }
                                param.setResult(-1); // SCREEN_ORIENTATION_UNSPECIFIED
                                logRewrite("W2", pkg);
                            } catch (Throwable t) {
                                // any failure keeps the stock result
                            }
                        }
                    });
            log("hook W2 ok: ActivityRecord.getOrientation");
        } catch (Throwable t) {
            log("hook W2 FAILED: " + t);
        }

        // W3 — stage 2: configuration-orientation read point. W1+W2 passed
        // on-device verification (acceptance 1 & 4 gates hold: rewrites only
        // on the unfolded inner display, sw676dp inner / sw320dp cover).
        hookW3();

        // W4 — the owner-requested per-display lock ("内外屏分别锁定旋转").
        // The ROM's own outer-portrait pair (mUserRotationModeOuter) is never
        // applied on cetus — every update path is gated by the disabled
        // engine — so with global auto-rotate on, freely-rotating apps turn
        // the folded cover landscape (stock behavior, confirmed on device).
        // That breaks the feature's outer-screen guarantee, so while folded
        // the default display's rotation decision is pinned to ROTATION_0.
        // Master-switch governed; the unfolded inner display is untouched.
        try {
            final Class<?> dispRotCls = XposedHelpers.findClass(
                    "com.android.server.wm.DisplayRotation", lpp.classLoader);
            XposedHelpers.findAndHookMethod(dispRotCls, "rotationForOrientation",
                    int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                if (!XposedHelpers.getBooleanField(
                                        param.thisObject, "isDefaultDisplay")) {
                                    return;
                                }
                                if (!freeRotOn()) {
                                    return; // switch off: stock everywhere
                                }
                                Object policy = XposedHelpers.getObjectField(
                                        XposedHelpers.getObjectField(
                                                param.thisObject, "mService"),
                                        "mPolicy");
                                if ((Boolean) XposedHelpers.callMethod(
                                        policy, "isDisplayFolded")) {
                                    int orient = (Integer) param.args[0];
                                    // explicit landscape requests (video
                                    // fullscreen: LANDSCAPE / SENSOR_LANDSCAPE
                                    // / REVERSE_LANDSCAPE) pass through so
                                    // cover-screen video keeps stock rotation;
                                    // everything else pins to portrait
                                    boolean explicitLandscape =
                                            orient == 0 || orient == 6 || orient == 8;
                                    if (!explicitLandscape) {
                                        if (!w4FoldedPinned) {
                                            w4FoldedPinned = true;
                                            log("W4: folded -> default display pinned ROTATION_0"
                                                    + " (orientation=" + orient + ")");
                                        }
                                        param.setResult(0); // ROTATION_0
                                    } else if (w4FoldedPinned) {
                                        w4FoldedPinned = false;
                                        log("W4: folded explicit landscape -> rotation released");
                                    }
                                } else if (w4FoldedPinned) {
                                    w4FoldedPinned = false;
                                    log("W4: unfolded -> rotation released");
                                }
                            } catch (Throwable t) {
                                // any failure keeps the stock decision
                            }
                        }
                    });
            log("hook W4 ok: DisplayRotation.rotationForOrientation (cover lock)");
        } catch (Throwable t) {
            log("hook W4 FAILED: " + t);
        }

        // W5. snapshot starting windows render the task's cached screenshot —
        // a persisted portrait snapshot (apps used on the cover) flashes one
        // portrait frame before the rotation-following window replaces it,
        // regardless of W1's info neutralization (the snapshot content is a
        // bitmap, not an orientation value) and regardless of registration
        // (natively-UNSPECIFIED apps like dialer/clock/calendar never enter
        // the registry). Gate: skip only snapshots whose rotation disagrees
        // with the record's display right now — matched previews stay.
        try {
            // hookAllMethods: the TaskSnapshot param class is not resolvable
            // from the system_server classloader in this ROM (verified:
            // ClassNotFoundError), and hooking by name avoids the coupling
            XposedBridge.hookAllMethods(actRecCls, "isSnapshotCompatible",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                if (!freeRotOn()) {
                                    return; // d
                                }
                                String pkg = pkgOf(param.thisObject);
                                if (pkg == null || CAMERA_PKGS.contains(pkg)
                                        || cfgExclude.contains(pkg)) {
                                    return; // c/e
                                }
                                if (folded(param.thisObject)) {
                                    return; // f
                                }
                                if (!windowingAllowed(param.thisObject)) {
                                    return; // g
                                }
                                // unconditional skip while the feature is on:
                                // the earlier rotation-mismatch variant never
                                // fired (the record has no reliable display
                                // attachment at starting-window decision
                                // time), which silently re-broke settings
                                param.setResult(false);
                            } catch (Throwable t) {
                                // stock decision on any failure
                            }
                        }
                    });
            log("hook W5 ok: isSnapshotCompatible (skip rotation-mismatched snapshots)");
        } catch (Throwable t) {
            log("hook W5 FAILED: " + t);
        }
    }

    /** W3. WindowContainer.getRequestedConfigurationOrientation(boolean)
     *  after: ActivityRecord does not override it (verified), so this is
     *  the dispatched implementation for activity records too. args[0]
     *  true is the display-level variant — never involves an activity.
     *  The stock result maps mOrientation to PORTRAIT/LANDSCAPE only when
     *  a fixed orientation is requested, which is exactly predicate (a)
     *  mapped into configuration space (UNDEFINED results pass through).
     *  Registered members are rewritten to ORIENTATION_UNDEFINED — skipping
     *  this point leaves "display already rotated, window still portrait"
     *  rendering mismatch. */
    private static void hookW3() {
        try {
            XposedHelpers.findAndHookMethod(wcCls, "getRequestedConfigurationOrientation",
                    boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(XC_MethodHook.MethodHookParam param) {
                            try {
                                if (!actRecCls.isInstance(param.thisObject)) {
                                    return;
                                }
                                if (Boolean.TRUE.equals(param.args[0])) {
                                    return; // display-level variant
                                }
                                if (ROT_REG.isEmpty() || !ROT_REG.containsKey(param.thisObject)) {
                                    return; // b
                                }
                                String pkg = pkgOf(param.thisObject);
                                if (pkg == null) {
                                    return;
                                }
                                // d/e before predicate (a) — same restore
                                // reachability reason as W2
                                if (!freeRotOn()) {
                                    restoreStockOrientation(param.thisObject); // d
                                    return;
                                }
                                if (cfgExclude.contains(pkg)) {
                                    restoreStockOrientation(param.thisObject); // e
                                    return;
                                }
                                int cur = (Integer) param.getResult();
                                if (cur != 1 && cur != 2) {
                                    return; // a mapped: ORIENTATION_PORTRAIT/LANDSCAPE only
                                }
                                if (CAMERA_PKGS.contains(pkg)) {
                                    return; // c
                                }
                                if (folded(param.thisObject)) {
                                    return; // f
                                }
                                if (!windowingAllowed(param.thisObject)) {
                                    return; // g
                                }
                                param.setResult(0); // Configuration.ORIENTATION_UNDEFINED
                                logRewrite("W3", pkg);
                            } catch (Throwable t) {
                                // any failure keeps the stock result
                            }
                        }
                    });
            log("hook W3 ok: WindowContainer.getRequestedConfigurationOrientation");
        } catch (Throwable t) {
            log("hook W3 FAILED: " + t);
        }
    }

    /** Package name of an ActivityRecord: mActivityComponent is assigned
     *  during construction, before any setOrientation can run; the
     *  packageName field is the fallback. */
    private static String pkgOf(Object r) {
        try {
            Object cn = XposedHelpers.getObjectField(r, "mActivityComponent");
            if (cn != null) {
                return ((ComponentName) cn).getPackageName();
            }
        } catch (Throwable ignored) {
        }
        try {
            return (String) XposedHelpers.getObjectField(r, "packageName");
        } catch (Throwable t) {
            return null;
        }
    }

    /** Master switch (d) with the lazy-config red line: at
     *  handleLoadPackage("android") the settings provider is not up yet, so
     *  the first read is deferred to the first hook call; a failed read
     *  stays unloaded and is retried on later calls (defaults meanwhile:
     *  feature on, nothing excluded). The private prefs file has no provider
     *  dependency, so once the bridge is ready the read succeeds even early.
     *
     *  Immediacy: HookPrefs.reload() runs on every hook call behind a 500 ms
     *  debounce (or immediately when the optional file-watcher listener set
     *  the dirty flag). Only keys present in prefs are re-read; a key that is
     *  still legacy-sourced keeps its startup value. */
    private static boolean freeRotOn() {
        if (!sysCfgReady) {
            ensureSysCfg();
        } else {
            pollCfgIfDue(false);
        }
        return cfgFreeRot;
    }

    private static synchronized void ensureSysCfg() {
        if (sysCfgReady) {
            return;
        }
        Context ctx = sysCtx;
        if (ctx == null) {
            ctx = systemContext();
            if (ctx == null) {
                return; // retry on the next hook call
            }
            sysCtx = ctx;
        }
        if (!HookPrefs.ensureReady()) {
            return; // retry on the next hook call
        }
        boolean needsLegacy = !HookPrefs.contains(KEY_FREE_ROT)
                || !HookPrefs.contains(KEY_ROT_EXCLUDE);
        if (needsLegacy && MixPrefs.isInPlaceUpgrade(ctx)
                && !MixPrefs.legacyReadable(ctx)) {
            return; // provider not up yet — retry, do not latch defaults
        }
        cfgFreeRot = readInt(ctx, KEY_FREE_ROT, 1) == 1;
        cfgExclude = ExcludeCodec.parse(readString(ctx, KEY_ROT_EXCLUDE));
        ensureCfgThread();
        HookPrefs.registerChangeListener();
        sysCfgReady = true;
        lastCfgPoll = SystemClock.uptimeMillis();
        log("free-rot config loaded: on=" + cfgFreeRot + " excluded=" + cfgExclude
                + " source=" + (HookPrefs.contains(KEY_FREE_ROT) ? "prefs" : "legacy/default"));
    }

    /** E0's allowlist sync is posted here; it is independent of the old
     *  SettingsProvider ContentObserver and still needs a background looper
     *  so PackageManager queries never run under the WMS lock. */
    private static synchronized void ensureCfgThread() {
        if (cfgThread != null) {
            return;
        }
        try {
            cfgThread = new HandlerThread("CetusFreeRotCfg");
            cfgThread.start();
            cfgHandler = new Handler(cfgThread.getLooper());
        } catch (Throwable t) {
            log("free-rot cfg thread FAILED: " + t);
        }
    }

    /** Debounced re-read of the two live keys. XSharedPreferences reload() is
     *  a stat + parse only when the file changed, so 2 calls/s cost less than
     *  any provider query; the dirty flag bypasses the wait when the
     *  platform's watcher works. */
    private static void pollCfgIfDue(boolean force) {
        boolean dirty = HookPrefs.takeDirty();
        long now = SystemClock.uptimeMillis();
        if (!force && !dirty && now - lastCfgPoll < CFG_POLL_MS) {
            return;
        }
        synchronized (CFG_POLL_LOCK) {
            now = SystemClock.uptimeMillis();
            if (!force && !dirty && now - lastCfgPoll < CFG_POLL_MS) {
                return;
            }
            lastCfgPoll = now;
            HookPrefs.reload();
            boolean on = HookPrefs.contains(KEY_FREE_ROT)
                    ? HookPrefs.getInt(KEY_FREE_ROT, 1) == 1
                    : cfgFreeRot; // still legacy/default — keep the startup value
            HashSet<String> excluded = HookPrefs.contains(KEY_ROT_EXCLUDE)
                    ? ExcludeCodec.parse(HookPrefs.getString(KEY_ROT_EXCLUDE, null))
                    : cfgExclude;
            if (on != cfgFreeRot || !excluded.equals(cfgExclude)) {
                cfgFreeRot = on;
                cfgExclude = excluded;
                log("free-rot config reloaded: on=" + cfgFreeRot + " excluded=" + cfgExclude);
            }
        }
    }

    /** The system_server Context whose resolver serves settings. */
    private static Context systemContext() {
        try {
            ClassLoader cl = sysLoader != null
                    ? sysLoader : MainHook.class.getClassLoader();
            Object at = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "android.app.ActivityThread", cl),
                    "currentActivityThread");
            if (at == null) {
                return null;
            }
            return (Context) XposedHelpers.callMethod(at, "getSystemContext");
        } catch (Throwable t) {
            log("systemContext failed: " + t);
            return null;
        }
    }

    /** f) live fold check: first the ROM's own global fold state — the very
     *  call the MIUI orientation patch uses
     *  (ActivityRecord.mAtmService.mWindowManager.mPolicy.isDisplayFolded())
     *  — which closes the fold-transition window where a reparenting
     *  record's merged configuration still lags its new display; then the
     *  per-record discriminator smallestScreenWidthDp (cetus: inner 676dp,
     *  cover 320dp, threshold 600 — same as the launcher-side hooks).
     *  Anything that cannot be evaluated — including exceptions — closes to
     *  "folded", so a rewrite can never reach the cover screen. */
    private static boolean folded(Object r) {
        try {
            Object policy = XposedHelpers.getObjectField(
                    XposedHelpers.getObjectField(
                            XposedHelpers.getObjectField(r, "mAtmService"),
                            "mWindowManager"),
                    "mPolicy");
            if ((Boolean) XposedHelpers.callMethod(policy, "isDisplayFolded")) {
                return true;
            }
        } catch (Throwable ignored) {
            // policy unreachable — the per-record check still applies
        }
        try {
            android.content.res.Configuration cfg =
                    (android.content.res.Configuration) XposedHelpers.callMethod(
                            r, "getConfiguration");
            int sw = cfg.smallestScreenWidthDp;
            if (sw > 0) {
                return sw < 600;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** g) multi-window and MIUI size-compat records keep stock orientation —
     *  except MIUI parallel-window (embedded) records, which follow rotation
     *  on the owner's request once the historic crash was re-attributed to a
     *  third-party module's config conflict. APIs verified in this ROM:
     *  ConfigurationContainer#inMultiWindowMode() (inherited),
     *  ActivityRecord#inMiuiSizeCompatMode(), ActivityRecord
     *  #mMiuiEmbeddingEnabled (ctor-final per-package flag, ~340/~1826).
     *  Split-screen, freeform and every other multi-window kind stay stock.
     *  Any failure or missing API closes to "not allowed". */
    private static boolean windowingAllowed(Object r) {
        try {
            if ((Boolean) XposedHelpers.callMethod(r, "inMultiWindowMode")) {
                if (!(Boolean) XposedHelpers.getBooleanField(r, "mMiuiEmbeddingEnabled")) {
                    return false; // split-screen / freeform / pip: stock
                }
            }
            if ((Boolean) XposedHelpers.callMethod(r, "inMiuiSizeCompatMode")) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        }
        return true;
    }

    /** info.screenOrientation writer (engine case-1 parity). */
    private static void setInfoOrientation(Object r, int value) {
        try {
            Object info = XposedHelpers.getObjectField(r, "info");
            XposedHelpers.setIntField(info, "screenOrientation", value);
        } catch (Throwable ignored) {
        }
    }

    /** Master-switch-off / excluded restore: undo W1's neutralization so
     *  the record returns to the stock manifest orientation it registered
     *  with. Records that were never neutralized (info still carries the
     *  stock value) pass through untouched. */
    private static void restoreStockOrientation(Object r) {
        try {
            Integer orig = ROT_REG.get(r);
            if (orig == null || orig == -1) {
                return;
            }
            Object info = XposedHelpers.getObjectField(r, "info");
            if ((Integer) XposedHelpers.getIntField(info, "screenOrientation") == -1) {
                XposedHelpers.setIntField(info, "screenOrientation", orig);
                // re-issue through the stock path (our W1 hook no-ops for
                // drawn records) so mOrientation and config propagation
                // follow the same route the engine's restore used
                XposedHelpers.callMethod(r, "setOrientation", orig, r);
                log("restored stock orientation for " + pkgOf(r));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void logRewrite(String point, String pkg) {
        synchronized (REWRITE_LOGGED) {
            Integer n = REWRITE_LOGGED.get(pkg);
            if (n != null && n >= 3) {
                return;
            }
            REWRITE_LOGGED.put(pkg, n == null ? 1 : n + 1);
        }
        log(point + ": " + pkg + " -> follow system");
    }

    /** Hook 15/16 body: veto a stock removal of the trailing parity page.
     *  Reflection facts are gathered here and handed to the pure gates in
     *  {@link PageParity}; nothing is touched unless both gates agree. */
    private static XC_MethodHook parityVetoHook(final boolean cleanChokePoint) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XC_MethodHook.MethodHookParam param) {
                try {
                    Object ws = param.thisObject;
                    Context app = appContext();
                    if (app == null || !wideMode(app)) {
                        return;
                    }
                    loadCfg(app);
                    // policy gate: 边距优化 or the explicit pairs opt-in;
                    // both off means stock paging, nothing protected
                    if (!PageParity.policyActive(cfgPadOpt, cfgAlwaysPad,
                            isLandscape(modeCtx(app)), cfgLandPages)) {
                        return;
                    }
                    boolean editing = (Boolean) XposedHelpers.callMethod(
                            ws, "isInNormalEditingMode");
                    boolean dragging = stockDragging(ws);
                    if (!PageParity.vetoAllowed(cleanChokePoint, editing, dragging)) {
                        return;
                    }
                    int count = (Integer) XposedHelpers.callMethod(ws, "getScreenCount");
                    int idx;
                    if (param.args[0] instanceof Long) {
                        idx = (Integer) XposedHelpers.callMethod(
                                ws, "getScreenIndexById", (Long) param.args[0]);
                    } else {
                        idx = (Integer) param.args[0];
                    }
                    if (count <= 1 || idx != count - 1) {
                        return; // not the trailing page
                    }
                    Object cellScreen = XposedHelpers.callMethod(ws, "getCellScreen", idx);
                    Object layout = cellScreen == null ? null
                            : XposedHelpers.callMethod(cellScreen, "getCellLayout");
                    int children = layout == null ? -1
                            : (Integer) XposedHelpers.callMethod(layout, "getChildCount");
                    if (children != 0) {
                        return; // non-empty: user content, allow removal
                    }
                    // the parity page is a blank paired with content — the
                    // shape ensureEvenPages appends; two blanks in a row are
                    // leftovers and stay stock's to clean
                    boolean predecessorEmpty = isScreenEmpty(ws, idx - 1);
                    int modulo = isLandscape(modeCtx(app)) ? cfgLandPages : 1;
                    if (!PageParity.breaksParity(count, idx, true, predecessorEmpty, modulo)) {
                        return; // removal keeps parity, or not a parity page
                    }
                    log("even-pages: vetoed removal of trailing parity page (count="
                            + count + ", " + (dragging ? "edit-mode" : "stock-idle") + ")");
                    param.setResult(null);
                } catch (Throwable t) {
                    log("even-page veto failed: " + t);
                }
            }
        };
    }

    /** Is a stock drag in progress? DragController.mDragging: set at the
     *  end of startDrag, cleared at the top of endDrag — before the drop
     *  animation and every post-drop screen trim run, so "not dragging"
     *  covers each of stock's clean-up moments and none of its drag-to-edge
     *  page flow. Field access only: resolving Launcher's methods drags in
     *  optional plugin classes on HyperOS (see renotifyRotationRequest).
     *  Anything unreadable reads as "dragging" — a state we cannot judge
     *  never adds a veto. */
    private static boolean stockDragging(Object workspace) {
        try {
            Object launcher = XposedHelpers.getObjectField(workspace, "mLauncher");
            Object controller = launcher == null ? null
                    : XposedHelpers.getObjectField(launcher, "mDragController");
            return controller == null
                    || XposedHelpers.getBooleanField(controller, "mDragging");
        } catch (Throwable t) {
            return true;
        }
    }

    /** Post a deferred parity check for the launcher's workspace. Posted so
     *  it never runs mid-way through a stock screen operation or a config
     *  change dispatch (see §12); no-op when the workspace does not exist. */
    private static void postEvenPagesCheck(Object launcher) {
        try {
            final Object workspace = XposedHelpers.getObjectField(launcher, "mWorkspace");
            if (workspace == null) {
                return;
            }
            ((View) workspace).post(new Runnable() {
                @Override public void run() {
                    ensureEvenPages(workspace);
                }
            });
        } catch (Throwable t) {
            log("even-pages post FAILED: " + t);
        }
    }

    /**
     * Keep the page count a multiple of the snap unit (two-up = even): on an
     * odd count whose last page carries CONTENT, append one blank. A trailing
     * EMPTY page is never touched — it may be stock's drag-to-edge
     * anticipation page (icon still in flight) or a page the user just added
     * in edit mode; deleting it broke both flows (see §12). A lone trailing
     * blank terminates the last pair harmlessly. Runs when 边距优化 is on
     * (reverse alignment needs complete pairs; stock margins do not) or
     * when the pairs opt-in (cetushome_always_pad) asks for it without
     * margins — both off means stock paging — and never in landscape
     * three-page mode, which pages freely (design decision). The veto of
     * hooks 15/16 goes through the same gate (PageParity.policyActive).
     *
     * Re-entrancy guard: insertNewScreen can synchronously fire stock's
     * reorderScreens, whose after-hook lands back here while the screen
     * count still reads PRE-mutation — unguarded, that second call pads once
     * more and the workspace gains TWO pages in one event.
     */
    private static void ensureEvenPages(Object workspace) {
        try {
            if (paddingLock) {
                log("even-pages: re-entrant call skipped");
                return;
            }
            Context app = appContext();
            if (app == null || !wideMode(app)) {
                return;
            }
            loadCfg(app);
            // policy gate: 边距优化 or the explicit pairs opt-in; both off
            // means stock paging, nothing padded
            if (!PageParity.policyActive(cfgPadOpt, cfgAlwaysPad,
                    isLandscape(modeCtx(app)), cfgLandPages)) {
                return;
            }
            if ((boolean) XposedHelpers.callMethod(workspace, "isInNormalEditingMode")) {
                return;
            }
            int count = (int) XposedHelpers.callMethod(workspace, "getScreenCount");
            if (count < 1 || count % 2 == 0) {                return;
            }
            if (isScreenEmpty(workspace, count - 1)) {
                log("even-pages: trailing empty page left as-is (count=" + count + ")");
                return;
            }
            paddingLock = true;
            try {
                XposedHelpers.callMethod(workspace, "insertNewScreen", count);
                log("even-pages: appended 1, count " + count + " -> " + (count + 1));
                int now = (int) XposedHelpers.callMethod(workspace, "getScreenCount");
                if (now % 2 == 1) {
                    // never retry here — a lagged stock update is exactly how
                    // the double-pad happened; the next trigger will fix parity
                    log("even-pages: count still odd after fix (" + now + ")");
                }
            } finally {
                paddingLock = false;
            }
        } catch (Throwable t) {
            log("ensureEvenPages failed: " + t);
        }
    }

    /** Empty (no icons/widgets) CellScreen at the given index? Failures
     *  conservatively report non-empty so callers fall back to appending. */
    private static boolean isScreenEmpty(Object workspace, int idx) {
        try {
            Object cellScreen = XposedHelpers.callMethod(workspace, "getCellScreen", idx);
            Object layout = cellScreen == null
                    ? null : XposedHelpers.callMethod(cellScreen, "getCellLayout");
            return layout != null
                    && (Integer) XposedHelpers.callMethod(layout, "getChildCount") == 0;
        } catch (Throwable t) {
            return false;
        }
    }

}
