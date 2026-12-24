// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Decides how an incoming launch request interacts with an already-running {@code :game} process,
 * and serializes pending clean-exit callback targets associated with that launch fingerprint.
 */
public final class QlieRunningGame {
    private static final String RECORD_VERSION = "v1";
    public static final int MAX_GAME_ID_LENGTH = 4096;
    public static final int MAX_EXIT_TARGETS = 32;

    private QlieRunningGame() {}

    public enum Action {
        START,
        RESUME,
        RESTART
    }

    public static final class ExitTarget {
        public final String callbackPackage;
        public final String gameId;
        public final String exitToken;

        private ExitTarget(String callbackPackage, String gameId, String exitToken) {
            this.callbackPackage = callbackPackage;
            this.gameId = gameId;
            this.exitToken = exitToken;
        }

        public static ExitTarget of(String callbackPackage, String gameId, String exitToken) {
            if (gameId == null || gameId.trim().isEmpty() || gameId.length() > MAX_GAME_ID_LENGTH
                || !QlieLaunchRequest.isValidExitToken(exitToken)
                || !QlieLaunchRequest.isAllowedExitCallbackPackage(callbackPackage)) {
                return null;
            }
            return new ExitTarget(callbackPackage, gameId, exitToken);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ExitTarget)) return false;
            ExitTarget that = (ExitTarget) other;
            return callbackPackage.equals(that.callbackPackage)
                && gameId.equals(that.gameId)
                && exitToken.equals(that.exitToken);
        }

        @Override
        public int hashCode() {
            return Objects.hash(callbackPackage, gameId, exitToken);
        }
    }

    public static final class ExitRecord {
        public final String fingerprint;
        public final List<ExitTarget> targets;

        public ExitRecord(String fingerprint, Collection<ExitTarget> targets) {
            this.fingerprint = fingerprint == null ? "" : fingerprint;
            LinkedHashSet<ExitTarget> unique = new LinkedHashSet<>();
            if (targets != null) {
                for (ExitTarget target : targets) {
                    if (target != null) unique.add(target);
                }
            }
            List<ExitTarget> list = new ArrayList<>(unique);
            if (list.size() > MAX_EXIT_TARGETS) {
                list = new ArrayList<>(list.subList(list.size() - MAX_EXIT_TARGETS, list.size()));
            }
            this.targets = Collections.unmodifiableList(list);
        }

        public ExitRecord withAdded(ExitTarget target) {
            if (target == null) return this;
            List<ExitTarget> merged = new ArrayList<>(targets);
            merged.add(target);
            return new ExitRecord(fingerprint, merged);
        }

        public String encode() {
            StringBuilder out = new StringBuilder();
            out.append(RECORD_VERSION).append('\n');
            out.append(encodeField(fingerprint)).append('\n');
            for (ExitTarget target : targets) {
                out.append(encodeField(target.callbackPackage))
                    .append('\t')
                    .append(encodeField(target.gameId))
                    .append('\t')
                    .append(encodeField(target.exitToken))
                    .append('\n');
            }
            return out.toString();
        }

        public static ExitRecord decode(String raw) {
            if (raw == null || raw.isEmpty()) return null;
            String[] lines = raw.split("\n", -1);
            if (lines.length < 2 || !RECORD_VERSION.equals(lines[0])) return null;
            String fp = decodeField(lines[1]);
            if (fp == null) return null;
            List<ExitTarget> parsed = new ArrayList<>();
            for (int i = 2; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length != 3) continue;
                String pkg = decodeField(parts[0]);
                String gameId = decodeField(parts[1]);
                String token = decodeField(parts[2]);
                ExitTarget target = ExitTarget.of(pkg, gameId, token);
                if (target != null) parsed.add(target);
            }
            return new ExitRecord(fp, parsed);
        }

        private static String encodeField(String value) {
            return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }

        private static String decodeField(String encoded) {
            try {
                return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException error) {
                return null;
            }
        }
    }

    public static String fingerprint(
        String canonicalGameDir,
        String resolvedFontPath,
        String resolvedSystemDataPath,
        String canonicalSettingsJson
    ) {
        return String.join(
            "\0",
            canonicalGameDir == null ? "" : canonicalGameDir,
            resolvedFontPath == null ? "" : resolvedFontPath,
            resolvedSystemDataPath == null ? "" : resolvedSystemDataPath,
            canonicalSettingsJson == null ? "" : canonicalSettingsJson
        );
    }

    public static Action decide(boolean processAlive, String running, String requested) {
        if (!processAlive) return Action.START;
        return requested != null && requested.equals(running) ? Action.RESUME : Action.RESTART;
    }
}
