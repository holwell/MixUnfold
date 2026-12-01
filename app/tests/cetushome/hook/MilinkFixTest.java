package cetushome.hook;

/** JVM regression tests for the MilinkFix red lines (1.9.6): the transport-
 *  error whitelist {100, 1} and the grantedType mapping are pinned — both
 *  come from the verified on-device fix and must never widen (203 and the
 *  whole async decision path is the genuine-denial channel; the 128/32
 *  mediumType equivalence lives in mirror's r2.n#S()). Also pins the switch
 *  key's config-table membership (backup whitelist, default off — opt-in,
 *  users without the newer interconnect stack never touch mirror — 0/1 domain)
 *  and the null-resultCode sentinel (MIN_VALUE must stay outside the
 *  whitelist so an unreadable result passes through).
 *
 *  MilinkFix itself loads on the plain JVM via the Xposed stubs (never
 *  invoked); only the package-private pure helpers are exercised. Run via
 *  tools/run-tests.sh. */
public final class MilinkFixTest {

    private static int failures;

    public static void main(String[] args) {
        grantedMapping();
        transportWhitelist();
        nullResultSentinel();
        switchKeyTable();

        if (failures > 0) {
            System.out.println(failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("ALL PASS");
    }

    // --- grantedType mapping (mirror r2.n#S() equivalence, 128/32) ----------

    private static void grantedMapping() {
        check("wlan_only -> wlan",
                "res:channel_wlan", MilinkFix.grantedTypeFor("res:channel_wlan_only"));
        check("p2p_only -> p2p",
                "res:channel_p2p", MilinkFix.grantedTypeFor("res:channel_p2p_only"));

        // everything else must stay out of scope: no translation, no
        // intervention — including the grant values themselves as requests
        check("res:none untouched", null, MilinkFix.grantedTypeFor("res:none"));
        check("grant value 'res:channel_wlan' is not a request type",
                null, MilinkFix.grantedTypeFor("res:channel_wlan"));
        check("grant value 'res:channel_p2p' is not a request type",
                null, MilinkFix.grantedTypeFor("res:channel_p2p"));
        check("_wifi variant untouched", null, MilinkFix.grantedTypeFor("res:channel_wifi"));
        check("empty type untouched", null, MilinkFix.grantedTypeFor(""));
        check("null type untouched (reflection failure path)",
                null, MilinkFix.grantedTypeFor(null));
    }

    // --- transport-error whitelist {100, 1} — must never widen --------------

    private static void transportWhitelist() {
        check("100 (provider call error) converts",
                true, MilinkFix.isProviderTransportError(100));
        check("1 (no response after retry) converts",
                true, MilinkFix.isProviderTransportError(1));

        // 203 is the real-denial decision code (async ContentObserver path)
        check("203 (real denial) passes through",
                false, MilinkFix.isProviderTransportError(203));
        check("0 (accepted/async pending) passes through",
                false, MilinkFix.isProviderTransportError(0));
        check("-101 (mirror's own refuse code) passes through",
                false, MilinkFix.isProviderTransportError(-101));
        check("2 passes through", false, MilinkFix.isProviderTransportError(2));
        check("-1 passes through", false, MilinkFix.isProviderTransportError(-1));
        check("101 passes through (no prefix/suffix tolerance)",
                false, MilinkFix.isProviderTransportError(101));
        check("MIN_VALUE passes through", false,
                MilinkFix.isProviderTransportError(Integer.MIN_VALUE));
        check("MAX_VALUE passes through", false,
                MilinkFix.isProviderTransportError(Integer.MAX_VALUE));
    }

    // --- unreadable result sentinel -----------------------------------------

    private static void nullResultSentinel() {
        check("null result -> MIN_VALUE (outside whitelist -> passthrough)",
                Integer.MIN_VALUE, MilinkFix.resultCode(null));
    }

    // --- switch key: backup whitelist + default on + 0/1 domain -------------

    private static void switchKeyTable() {
        check("milink fix key is a config key (backup whitelist)",
                true, PrefsKeys.isConfigKey(PrefsKeys.KEY_MILINK_FIX));
        check("milink fix key has no Settings.System ancestor",
                false, PrefsKeys.isLegacyKey(PrefsKeys.KEY_MILINK_FIX));
        check("default is off (0)",
                0, PrefsKeys.defaultInt(PrefsKeys.KEY_MILINK_FIX));
        check("validInt accepts 0", true, PrefsKeys.validInt(PrefsKeys.KEY_MILINK_FIX, 0));
        check("validInt accepts 1", true, PrefsKeys.validInt(PrefsKeys.KEY_MILINK_FIX, 1));
        check("validInt rejects 2", false, PrefsKeys.validInt(PrefsKeys.KEY_MILINK_FIX, 2));
        check("validInt rejects -1", false, PrefsKeys.validInt(PrefsKeys.KEY_MILINK_FIX, -1));
    }

    private static void check(String name, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (!ok) {
            failures++;
            System.out.println("FAIL " + name + "\n  want: " + want + "\n  got:  " + got);
        } else {
            System.out.println("pass " + name);
        }
    }
}
