package cetushome.hook;

/** Central key/default table for the module-private config store.
 *
 *  Names are frozen to the 1.8.x Settings.System keys so the 1.9.0 migration
 *  is a pure storage move (no semantic rename). Keep LEGACY_KEYS in sync with
 *  the keys the hook used to read; PrefsMigrationTest pins the exact strings.
 *
 *  Pure constants on purpose: the JVM regression suite compiles this class
 *  without android.jar. */
final class PrefsKeys {

    static final String PREFS_NAME = "mixunfold_prefs";
    /** Module identity, shared with the backup format's pkg gate. */
    static final String MODULE_PKG = "cetushome.rotationunlock";
    /** Written by the app once the legacy snapshot has been handled. */
    static final String KEY_MIGRATED = "mixunfold_migrated_v1";

    static final String KEY_COLUMNS = "cetus_home_columns";
    static final String KEY_PAD_PORT = "cetus_home_padding_side";
    static final String KEY_PAD_LAND = "cetus_home_padding_side_land";
    static final String KEY_LAND_PAGES = "cetus_home_land_pages";
    static final String KEY_PAD_OPT = "cetus_home_pad_opt";
    /** Backup-compat only: UI/behavior removed (even-page padding). */
    static final String KEY_ALWAYS_PAD = "cetus_home_always_pad";
    static final String KEY_LOCK_ROT = "cetus_home_lockscreen_rot";
    static final String KEY_FREE_ROT = "cetus_free_rot";
    static final String KEY_ROT_EXCLUDE = "cetus_free_rot_exclude";
    /** 小米妙享资源锁重连修复总开关（1.9.6，默认关 opt-in——并非所有用户
     *  环境都装有新互联组件 mirror；hook 侧每次命中判断前实时读取，面板
     *  改动即时生效，无需重启 mirror 进程）。 */
    static final String KEY_MILINK_FIX = "cetus_home_milink_fix";
    /** 竖屏上下留白优化总开关（默认关 opt-in——纯观感偏好；hook 侧走
     *  loadCfg 缓存，改动经面板的重启桌面路径生效）。 */
    static final String KEY_VPAD_OPT = "cetus_home_vpad_opt";

    static final int DEF_COLUMNS = 3;
    static final int DEF_PAD = 120;
    static final int DEF_LAND_PAGES = 3;
    static final int DEF_PAD_OPT = 0;
    static final int DEF_ALWAYS_PAD = 0;
    static final int DEF_LOCK_ROT = 1;
    static final int DEF_FREE_ROT = 1;
    static final int DEF_MILINK_FIX = 0;
    static final int DEF_VPAD_OPT = 0;
    static final String DEF_ROT_EXCLUDE = "";

    /** Every key the 1.8.x hook read from Settings.System, in a stable order.
     *  Migration and the read-only fallback share this list. */
    static final String[] LEGACY_KEYS = {
            KEY_COLUMNS,
            KEY_PAD_PORT,
            KEY_PAD_LAND,
            KEY_LAND_PAGES,
            KEY_PAD_OPT,
            KEY_LOCK_ROT,
            KEY_FREE_ROT,
            KEY_ROT_EXCLUDE,
    };

    /** Accepted backup keys, in backup order (includes removed-but-compatible keys): legacy eight plus
     *  keys introduced later (they have no Settings.System ancestor, so they
     *  stay out of LEGACY_KEYS and the migration). */
    static final String[] CONFIG_KEYS = {
            KEY_COLUMNS,
            KEY_PAD_PORT,
            KEY_PAD_LAND,
            KEY_LAND_PAGES,
            KEY_PAD_OPT,
            KEY_ALWAYS_PAD,
            KEY_LOCK_ROT,
            KEY_FREE_ROT,
            KEY_ROT_EXCLUDE,
            KEY_MILINK_FIX,
            KEY_VPAD_OPT,
    };

    static boolean isLegacyKey(String key) {
        for (String k : LEGACY_KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** Backup whitelist: legacy keys plus post-1.9.0 additions. */
    static boolean isConfigKey(String key) {
        for (String k : CONFIG_KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** Default for the seven int-typed keys; -1 for the string key (callers
     *  must use DEF_ROT_EXCLUDE there). */
    static int defaultInt(String key) {
        if (KEY_COLUMNS.equals(key)) {
            return DEF_COLUMNS;
        }
        if (KEY_PAD_PORT.equals(key) || KEY_PAD_LAND.equals(key)) {
            return DEF_PAD;
        }
        if (KEY_LAND_PAGES.equals(key)) {
            return DEF_LAND_PAGES;
        }
        if (KEY_PAD_OPT.equals(key)) {
            return DEF_PAD_OPT;
        }
        if (KEY_ALWAYS_PAD.equals(key)) {
            return DEF_ALWAYS_PAD;
        }
        if (KEY_LOCK_ROT.equals(key)) {
            return DEF_LOCK_ROT;
        }
        if (KEY_FREE_ROT.equals(key)) {
            return DEF_FREE_ROT;
        }
        if (KEY_MILINK_FIX.equals(key)) {
            return DEF_MILINK_FIX;
        }
        if (KEY_VPAD_OPT.equals(key)) {
            return DEF_VPAD_OPT;
        }
        return -1;
    }

    /** Per-key legal domain for int values arriving from an untrusted source
     *  (a restored backup file). The hook side does no range defense, so an
     *  out-of-domain value must never be written. Bounds mirror the control
     *  panel's writable ranges; the padding keys get a deliberately loose
     *  band — today's UI derives 0/120, the point is rejecting absurd
     *  values, not pinning today's UI. Unknown keys are always invalid. */
    /** Normalize a landscape page count to the UI's writable domain (1..3).
     *  Applied on every read (panel and hook), so a stale or hand-edited value
     *  can never drive the geometry hooks with an unknown grouping unit. */
    static int clampLandPages(int v) {
        return v < 1 ? 1 : (v > 3 ? 3 : v);
    }

    static boolean validInt(String key, int v) {
        if (KEY_COLUMNS.equals(key)) {
            return v >= 2 && v <= 6;
        }
        if (KEY_LAND_PAGES.equals(key)) {
            return v >= 1 && v <= 3;
        }
        if (KEY_PAD_OPT.equals(key) || KEY_ALWAYS_PAD.equals(key)
                || KEY_LOCK_ROT.equals(key) || KEY_FREE_ROT.equals(key)
                || KEY_MILINK_FIX.equals(key) || KEY_VPAD_OPT.equals(key)) {
            return v == 0 || v == 1;
        }
        if (KEY_PAD_PORT.equals(key) || KEY_PAD_LAND.equals(key)) {
            return v >= 0 && v <= 10000;
        }
        return false;
    }

    private PrefsKeys() {
    }
}
