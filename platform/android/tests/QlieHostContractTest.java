// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class QlieHostContractTest {
    private static void check(boolean cond, String message) {
        if (!cond) throw new AssertionError(message);
    }

    private static void expectError(Map<String, Object> extras, QlieLaunchRequest.Error expected) {
        try {
            QlieLaunchRequest.parse(extras::get, msg -> {});
            throw new AssertionError("Expected error " + expected + " but succeeded");
        } catch (QlieLaunchRequest.InvalidRequest error) {
            check(error.reason == expected, "Expected " + expected + ", got " + error.reason);
        }
    }

    public static void main(String[] args) {
        // 1. Protocol validation
        Map<String, Object> missingVersion = new HashMap<>();
        missingVersion.put(QlieContract.EXTRA_ENGINE, "qlie");
        missingVersion.put(QlieContract.EXTRA_GAME_DIR, "/storage/emulated/0/Games/sample");
        expectError(missingVersion, QlieLaunchRequest.Error.INVALID_VERSION);

        Map<String, Object> futureVersion = new HashMap<>(missingVersion);
        futureVersion.put(QlieContract.EXTRA_PROTOCOL_VERSION, 2);
        expectError(futureVersion, QlieLaunchRequest.Error.UPDATE_REQUIRED);

        Map<String, Object> wrongEngine = new HashMap<>(missingVersion);
        wrongEngine.put(QlieContract.EXTRA_PROTOCOL_VERSION, 1);
        wrongEngine.put(QlieContract.EXTRA_ENGINE, "minori");
        expectError(wrongEngine, QlieLaunchRequest.Error.WRONG_ENGINE);

        Map<String, Object> blankDir = new HashMap<>();
        blankDir.put(QlieContract.EXTRA_PROTOCOL_VERSION, 1);
        blankDir.put(QlieContract.EXTRA_ENGINE, "qlie");
        blankDir.put(QlieContract.EXTRA_GAME_DIR, "   ");
        expectError(blankDir, QlieLaunchRequest.Error.MISSING_DIRECTORY);

        // 2. Full valid request + SETTINGS_JSON parsing
        Map<String, Object> valid = new HashMap<>();
        valid.put(QlieContract.EXTRA_PROTOCOL_VERSION, 1);
        valid.put(QlieContract.EXTRA_ENGINE, "qlie");
        valid.put(QlieContract.EXTRA_GAME_ID, "content://example/tree/sample");
        valid.put(QlieContract.EXTRA_GAME_NAME, "Sample Title");
        valid.put(QlieContract.EXTRA_GAME_DIR, "/storage/emulated/0/Games/sample");
        valid.put(QlieContract.EXTRA_LOCALE, "ja");
        valid.put(
            QlieContract.EXTRA_SETTINGS_JSON,
            "{\"externalSaveRedirect\":false,\"unlockGalleryLogs\":true,"
                + "\"pcSystemDataFile\":\"/storage/emulated/0/Saves/SystemData.dat\","
                + "\"audio\":false,\"floatingControls\":false,"
                + "\"fontFile\":\"/storage/emulated/0/Fonts/sample.ttf\","
                + "\"unknownFutureKey\":{\"nested\":[1,2,3]}}"
        );
        List<String> warnings = new ArrayList<>();
        QlieLaunchRequest req = QlieLaunchRequest.parse(valid::get, warnings::add);
        check(warnings.isEmpty(), "Unexpected warnings: " + warnings);
        check("/storage/emulated/0/Games/sample".equals(req.gameDir), "gameDir");
        check("Sample Title".equals(req.gameName), "gameName");
        check("ja".equals(req.locale), "locale");
        check(!req.settings.externalSaveRedirect, "externalSaveRedirect=false");
        check(req.settings.unlockGalleryLogs, "unlockGalleryLogs=true");
        check("/storage/emulated/0/Saves/SystemData.dat".equals(req.settings.pcSystemDataFile), "pcSystemDataFile");
        check("/storage/emulated/0/Saves/SystemData.dat".equals(req.settings.effectivePcSystemDataFile()), "effectivePcSystemDataFile");
        check(!req.settings.audio, "audio=false");
        check(!req.settings.floatingControls, "floatingControls=false");
        check("/storage/emulated/0/Fonts/sample.ttf".equals(req.settings.fontFile), "fontFile");

        // 2b. pcSystemDataFile is inert when unlockGalleryLogs is false
        QlieSettings disabledUnlock = QlieSettings.parse(
            "{\"unlockGalleryLogs\":false,\"pcSystemDataFile\":\"/storage/emulated/0/Saves/SystemData.dat\"}",
            msg -> {}
        );
        check(disabledUnlock.effectivePcSystemDataFile().isEmpty(), "effectivePcSystemDataFile empty when unlock off");

        // 3. Defaults & resilience on malformed JSON / bad types / path traversal
        QlieSettings defaults = QlieSettings.parse("", msg -> {});
        check(defaults.externalSaveRedirect, "default externalSaveRedirect=true");
        check(!defaults.unlockGalleryLogs, "default unlockGalleryLogs=false");
        check(defaults.pcSystemDataFile.isEmpty(), "default pcSystemDataFile empty");
        check(defaults.audio, "default audio=true");
        check(defaults.floatingControls, "default floatingControls=true");
        check(defaults.fontFile.isEmpty(), "default fontFile empty");

        List<String> badWarnings = new ArrayList<>();
        QlieSettings badTypes = QlieSettings.parse(
            "{\"audio\":\"nope\",\"fontFile\":\"/storage/emulated/0/../evil.ttf\"}",
            badWarnings::add
        );
        check(badTypes.audio, "non-boolean audio falls back to true");
        check(badTypes.fontFile.isEmpty(), "traversal fontFile rejected");
        check(badWarnings.size() == 2, "expected 2 warnings, got " + badWarnings);

        // 3b. Control chars, trailing spaces in GAME_DIR, malformed nested JSON, bad unicode escape, leading zero
        Map<String, Object> trailingSpaceDir = new HashMap<>(valid);
        trailingSpaceDir.put(QlieContract.EXTRA_GAME_DIR, "/storage/emulated/0/Games/sample ");
        QlieLaunchRequest spaceReq = QlieLaunchRequest.parse(trailingSpaceDir::get, msg -> {});
        check("/storage/emulated/0/Games/sample ".equals(spaceReq.gameDir), "trailing space preserved in GAME_DIR");

        Map<String, Object> nulDir = new HashMap<>(valid);
        nulDir.put(QlieContract.EXTRA_GAME_DIR, "/storage/emulated/0/Games/sample\0");
        expectError(nulDir, QlieLaunchRequest.Error.MISSING_DIRECTORY);

        check(QlieSettings.normalizePath("/storage/emulated/0/a.ttf\0").isEmpty(), "trailing NUL rejected");
        check(QlieSettings.normalizePath("/storage/emulated/0/a.ttf\n").isEmpty(), "trailing newline rejected");

        List<String> malformedWarnings = new ArrayList<>();
        QlieSettings badNested = QlieSettings.parse("{\"x\":{\"a\":[1,2},\"audio\":false}", malformedWarnings::add);
        check(badNested.audio, "malformed nested JSON falls back to defaults");
        check(!malformedWarnings.isEmpty(), "malformed nested JSON warned");

        QlieSettings badUnicode = QlieSettings.parse("{\"fontFile\":\"\\u-001\",\"audio\":false}", msg -> {});
        check(badUnicode.audio, "signed unicode escape rejected to defaults");

        QlieSettings badLeadingZero = QlieSettings.parse("{\"x\":01,\"audio\":false}", msg -> {});
        check(badLeadingZero.audio, "leading zero number rejected to defaults");

        // 4. Shared storage path guard
        check(QlieLaunchRequest.isAllowedSharedStoragePath("/storage/emulated/0/Games/sample"), "shared storage allowed");
        check(!QlieLaunchRequest.isAllowedSharedStoragePath("/data/data/com.tyranor.next.qlie/files"), "private rejected");
        check(!QlieLaunchRequest.isAllowedSharedStoragePath("/storage/emulated/0/Android/data/foo"), "Android/data rejected");
        check(!QlieLaunchRequest.isAllowedSharedStoragePath("/storage/emulated/0/Android/obb/foo"), "Android/obb rejected");

        // 5. Running process decision
        String fp1 = QlieRunningGame.fingerprint("/storage/emulated/0/Games/a", "", "", defaults.canonicalJson());
        String fp2 = QlieRunningGame.fingerprint("/storage/emulated/0/Games/a", "", "", req.settings.canonicalJson());
        String fp3 = QlieRunningGame.fingerprint("/storage/emulated/0/Games/a", "", "/data/overlay/sys.dat", req.settings.canonicalJson());
        check(QlieRunningGame.decide(false, fp1, fp1) == QlieRunningGame.Action.START, "dead -> START");
        check(QlieRunningGame.decide(true, fp1, fp1) == QlieRunningGame.Action.RESUME, "same -> RESUME");
        check(QlieRunningGame.decide(true, fp1, fp2) == QlieRunningGame.Action.RESTART, "changed -> RESTART");
        check(QlieRunningGame.decide(true, fp2, fp3) == QlieRunningGame.Action.RESTART, "overlay changed -> RESTART");

        // 6. Clean-exit callback validation and ExitRecord round-trip
        Map<String, Object> withExit = new HashMap<>(valid);
        withExit.put(QlieContract.EXTRA_EXIT_TOKEN, "550e8400-e29b-41d4-a716-446655440000");
        withExit.put(QlieContract.EXTRA_EXIT_CALLBACK_PACKAGE, "com.tyranor.next");
        List<String> exitWarnings = new ArrayList<>();
        QlieLaunchRequest exitReq = QlieLaunchRequest.parse(withExit::get, exitWarnings::add);
        check(exitWarnings.isEmpty(), "valid exit callback has no warnings");
        check("550e8400-e29b-41d4-a716-446655440000".equals(exitReq.exitToken), "exitToken preserved");
        check("com.tyranor.next".equals(exitReq.exitCallbackPackage), "exitCallbackPackage preserved");

        check(QlieLaunchRequest.isAllowedExitCallbackPackage("com.tyranor.next"), "base package allowed");
        check(QlieLaunchRequest.isAllowedExitCallbackPackage("com.tyranor.next.debug"), "debug package allowed");
        check(!QlieLaunchRequest.isAllowedExitCallbackPackage("com.evil.app"), "foreign package rejected");
        check(!QlieLaunchRequest.isAllowedExitCallbackPackage("com.tyranor.next..bad"), "empty segment rejected");
        check(!QlieLaunchRequest.isValidExitToken("bad token\n"), "whitespace/newline token rejected");

        Map<String, Object> evilExit = new HashMap<>(valid);
        evilExit.put(QlieContract.EXTRA_EXIT_TOKEN, "550e8400-e29b-41d4-a716-446655440000");
        evilExit.put(QlieContract.EXTRA_EXIT_CALLBACK_PACKAGE, "com.evil.spoof");
        List<String> evilWarnings = new ArrayList<>();
        QlieLaunchRequest evilReq = QlieLaunchRequest.parse(evilExit::get, evilWarnings::add);
        check(evilReq.exitToken.isEmpty() && evilReq.exitCallbackPackage.isEmpty(), "foreign callback ignored");
        check(!evilWarnings.isEmpty(), "foreign callback warned");

        QlieRunningGame.ExitTarget t1 = QlieRunningGame.ExitTarget.of(
            "com.tyranor.next",
            "content://games/a",
            "token-1"
        );
        QlieRunningGame.ExitTarget t2 = QlieRunningGame.ExitTarget.of(
            "com.tyranor.next.debug",
            "content://games/a",
            "token-2"
        );
        check(t1 != null && t2 != null, "targets constructed");
        QlieRunningGame.ExitRecord rec = new QlieRunningGame.ExitRecord(fp1, java.util.Collections.singletonList(t1))
            .withAdded(t2)
            .withAdded(t1);
        QlieRunningGame.ExitRecord decoded = QlieRunningGame.ExitRecord.decode(rec.encode());
        check(decoded != null, "ExitRecord decoded");
        check(fp1.equals(decoded.fingerprint), "ExitRecord fingerprint preserved (including NUL separators)");
        check(decoded.targets.size() == 2, "ExitRecord deduplicated targets");
        check(decoded.targets.get(0).equals(t1) && decoded.targets.get(1).equals(t2), "ExitRecord targets match");
        check(QlieRunningGame.ExitRecord.decode("corrupt") == null, "malformed ExitRecord returns null");
        check(QlieRunningGame.ExitTarget.of("com.tyranor.next", "   ", "token-1") == null, "blank gameId rejected");
        List<QlieRunningGame.ExitTarget> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(QlieRunningGame.ExitTarget.of("com.tyranor.next", "content://games/a", "tok-" + i));
        }
        QlieRunningGame.ExitRecord capped = new QlieRunningGame.ExitRecord(fp1, many);
        check(capped.targets.size() == QlieRunningGame.MAX_EXIT_TARGETS, "ExitRecord capped at MAX_EXIT_TARGETS");
        check("tok-39".equals(capped.targets.get(capped.targets.size() - 1).exitToken), "ExitRecord keeps newest targets");

        System.out.println("QlieHostContractTest OK");
    }
}
