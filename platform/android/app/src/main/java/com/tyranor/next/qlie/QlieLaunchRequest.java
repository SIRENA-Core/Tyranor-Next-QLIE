// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Transport-level validation independent of Android so the launch contract can be tested on JVM.
 */
public final class QlieLaunchRequest {
    public enum Error {
        INVALID_VERSION,
        UPDATE_REQUIRED,
        WRONG_ENGINE,
        MISSING_DIRECTORY
    }

    public static final class InvalidRequest extends IllegalArgumentException {
        public final Error reason;

        public InvalidRequest(Error reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    public final String gameDir;
    public final String gameId;
    public final String gameName;
    public final String locale;
    public final QlieSettings settings;
    public final String exitToken;
    public final String exitCallbackPackage;

    private QlieLaunchRequest(
        String gameDir,
        String gameId,
        String gameName,
        String locale,
        QlieSettings settings,
        String exitToken,
        String exitCallbackPackage
    ) {
        this.gameDir = gameDir;
        this.gameId = gameId;
        this.gameName = gameName;
        this.locale = locale;
        this.settings = settings;
        this.exitToken = exitToken;
        this.exitCallbackPackage = exitCallbackPackage;
    }

    public static QlieLaunchRequest parse(Function<String, Object> read, Consumer<String> warn) {
        Object version = read.apply(QlieContract.EXTRA_PROTOCOL_VERSION);
        if (!(version instanceof Integer) || (Integer) version < 1) {
            throw new InvalidRequest(Error.INVALID_VERSION);
        }
        if ((Integer) version > QlieContract.PROTOCOL_VERSION) {
            throw new InvalidRequest(Error.UPDATE_REQUIRED);
        }
        if (!QlieContract.ENGINE_ID.equals(read.apply(QlieContract.EXTRA_ENGINE))) {
            throw new InvalidRequest(Error.WRONG_ENGINE);
        }
        String dir = requireDirectory(read.apply(QlieContract.EXTRA_GAME_DIR));
        String name = optionalString(read, QlieContract.EXTRA_GAME_NAME, warn);
        if (name.length() > QlieContract.MAX_TITLE_LENGTH) {
            if (warn != null) warn.accept("Ignoring overlong GAME_NAME");
            name = "";
        }
        String gameId = optionalString(read, QlieContract.EXTRA_GAME_ID, warn);
        String locale = optionalString(read, QlieContract.EXTRA_LOCALE, warn);
        String rawSettings = optionalString(read, QlieContract.EXTRA_SETTINGS_JSON, warn);
        QlieSettings settings = QlieSettings.parse(rawSettings, warn);
        String rawExitToken = optionalString(read, QlieContract.EXTRA_EXIT_TOKEN, warn);
        String rawCallbackPackage = optionalString(read, QlieContract.EXTRA_EXIT_CALLBACK_PACKAGE, warn);
        String exitToken = "";
        String exitCallbackPackage = "";
        if (!rawExitToken.isEmpty() || !rawCallbackPackage.isEmpty()) {
            if (!gameId.trim().isEmpty()
                && gameId.length() <= QlieRunningGame.MAX_GAME_ID_LENGTH
                && isValidExitToken(rawExitToken)
                && isAllowedExitCallbackPackage(rawCallbackPackage)) {
                exitToken = rawExitToken;
                exitCallbackPackage = rawCallbackPackage;
            } else if (warn != null) {
                warn.accept("Ignoring invalid exit callback extras");
            }
        }
        return new QlieLaunchRequest(dir, gameId, name, locale, settings, exitToken, exitCallbackPackage);
    }

    public static boolean isValidExitToken(String token) {
        if (token == null || token.isEmpty() || token.length() > 128) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '-'
                || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    public static boolean isAllowedExitCallbackPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 128) {
            return false;
        }
        if (!"com.tyranor.next".equals(pkg) && !pkg.startsWith("com.tyranor.next.")) {
            return false;
        }
        String[] segments = pkg.split("\\.", -1);
        for (String segment : segments) {
            if (segment.isEmpty()) return false;
            char first = segment.charAt(0);
            if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z'))) {
                return false;
            }
            for (int i = 1; i < segment.length(); i++) {
                char c = segment.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_';
                if (!ok) return false;
            }
        }
        return true;
    }

    public static boolean isAllowedSharedStoragePath(String canonicalPath) {
        if (canonicalPath == null || !canonicalPath.startsWith("/storage/")) {
            return false;
        }
        String[] parts = canonicalPath.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("android".equals(parts[i].toLowerCase(Locale.ROOT))) {
                String next = parts[i + 1].toLowerCase(Locale.ROOT);
                if ("data".equals(next) || "obb".equals(next)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String requireDirectory(Object value) {
        if (!(value instanceof String)) {
            throw new InvalidRequest(Error.MISSING_DIRECTORY);
        }
        String dir = (String) value;
        if (dir.isEmpty()) {
            throw new InvalidRequest(Error.MISSING_DIRECTORY);
        }
        boolean hasNonSpace = false;
        for (int i = 0; i < dir.length(); i++) {
            char c = dir.charAt(i);
            if (c == '\0' || Character.isISOControl(c)) {
                throw new InvalidRequest(Error.MISSING_DIRECTORY);
            }
            if (!Character.isWhitespace(c)) {
                hasNonSpace = true;
            }
        }
        if (!hasNonSpace) {
            throw new InvalidRequest(Error.MISSING_DIRECTORY);
        }
        return dir;
    }

    private static String optionalString(
        Function<String, Object> read,
        String key,
        Consumer<String> warn
    ) {
        Object value = read.apply(key);
        if (value instanceof String) return (String) value;
        if (value != null && warn != null) {
            warn.accept("Ignoring non-string " + key);
        }
        return "";
    }
}
