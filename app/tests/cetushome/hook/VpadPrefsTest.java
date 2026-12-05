package cetushome.hook;

/** JVM regression tests for the portrait vertical balance switch (1.9.8):
 *  pins the key's config-table membership (backup whitelist, tail slot after
 *  KEY_MILINK_FIX — BackupCodec writes CONFIG_KEYS order and older modules
 *  must keep loading newer backups by dropping unknown keys with a counter),
 *  default off (opt-in — pure taste, mirrors「外侧边距优化」), and the 0/1
 *  domain for untrusted restored files. The hook-side gate lives in MainHook
 *  (Xposed-coupled, no JVM coverage). Run via tools/run-tests.sh. */
public final class VpadPrefsTest {

    private static int failures;

    public static void main(String[] args) {
        switchKeyTable();
        backupOrder();

        if (failures > 0) {
            System.out.println(failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("ALL PASS");
    }

    // --- switch key: backup whitelist + default off + 0/1 domain ------------

    private static void switchKeyTable() {
        check("vpad key is a config key (backup whitelist)",
                true, PrefsKeys.isConfigKey(PrefsKeys.KEY_VPAD_OPT));
        check("vpad key has no Settings.System ancestor",
                false, PrefsKeys.isLegacyKey(PrefsKeys.KEY_VPAD_OPT));
        check("default is off (0)",
                0, PrefsKeys.defaultInt(PrefsKeys.KEY_VPAD_OPT));
        check("validInt accepts 0", true, PrefsKeys.validInt(PrefsKeys.KEY_VPAD_OPT, 0));
        check("validInt accepts 1", true, PrefsKeys.validInt(PrefsKeys.KEY_VPAD_OPT, 1));
        check("validInt rejects 2", false, PrefsKeys.validInt(PrefsKeys.KEY_VPAD_OPT, 2));
        check("validInt rejects -1", false, PrefsKeys.validInt(PrefsKeys.KEY_VPAD_OPT, -1));
    }

    // --- tail slot in CONFIG_KEYS (encode order) ----------------------------

    private static void backupOrder() {
        String[] keys = PrefsKeys.CONFIG_KEYS;
        check("vpad key is the last CONFIG_KEYS entry",
                PrefsKeys.KEY_VPAD_OPT, keys[keys.length - 1]);
        check("milink key sits right before it",
                PrefsKeys.KEY_MILINK_FIX, keys[keys.length - 2]);
    }

    private static void check(String name, Object expected, Object actual) {
        if (!expected.equals(actual)) {
            System.out.println("FAIL " + name + ": expected " + expected
                    + ", got " + actual);
            failures++;
        }
    }

    private VpadPrefsTest() {
    }
}
