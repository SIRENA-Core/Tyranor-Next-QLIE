// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;

/**
 * Persists and dispatches explicit clean-exit callbacks back to Tyranor Next after the QLIE
 * engine session has fully stopped (or a launch attempt failed before starting {@code :game}).
 */
final class QlieExitAck {
    private static final String TAG = "TYN-QLIE";
    static final String RUNNING_FILE = "running-launch";
    static final String META_FILE = "running-launch-meta";

    private QlieExitAck() {}

    static File runningFile(Context context) {
        return new File(context.getFilesDir(), RUNNING_FILE);
    }

    static File metaFile(Context context) {
        return new File(context.getFilesDir(), META_FILE);
    }

    static void writeRunningFingerprintAtomically(Context context, String fingerprint) {
        if (fingerprint == null || fingerprint.isEmpty()) return;
        File record = runningFile(context);
        File tmp = new File(record.getParentFile(), RUNNING_FILE + ".tmp-" + android.os.Process.myPid());
        try {
            Files.write(tmp.toPath(), fingerprint.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(record)) {
                Files.move(tmp.toPath(), record.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            Log.w(TAG, "Unable to record running launch fingerprint", error);
            tmp.delete();
        }
    }

    static QlieRunningGame.ExitRecord readRecord(Context context) {
        File file = metaFile(context);
        if (!file.isFile()) return null;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            return QlieRunningGame.ExitRecord.decode(raw);
        } catch (IOException error) {
            return null;
        }
    }

    static void writeRecordAtomically(Context context, QlieRunningGame.ExitRecord record) {
        File file = metaFile(context);
        if (record == null || record.fingerprint.isEmpty() || record.targets.isEmpty()) {
            file.delete();
            return;
        }
        File tmp = new File(file.getParentFile(), META_FILE + ".tmp-" + android.os.Process.myPid());
        try {
            Files.write(tmp.toPath(), record.encode().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(file)) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException error) {
            Log.w(TAG, "Unable to persist running launch exit metadata", error);
            tmp.delete();
        }
    }

    static void clearMetaIfMatches(Context context, String fingerprint) {
        if (fingerprint == null || fingerprint.isEmpty()) return;
        QlieRunningGame.ExitRecord existing = readRecord(context);
        if (existing != null && fingerprint.equals(existing.fingerprint)) {
            metaFile(context).delete();
        }
    }

    static void clearRunningIfMatches(Context context, String fingerprint) {
        if (fingerprint == null || fingerprint.isEmpty()) return;
        File record = runningFile(context);
        if (!record.isFile()) return;
        try {
            String current = new String(Files.readAllBytes(record.toPath()), StandardCharsets.UTF_8);
            if (fingerprint.equals(current)) {
                record.delete();
            }
        } catch (Exception ignored) {
            // Do not delete an unreadable/concurrently replaced fingerprint owned by another launch.
        }
    }

    static void send(Context context, QlieRunningGame.ExitTarget target) {
        if (target == null) return;
        send(context, Collections.singletonList(target));
    }

    static void send(Context context, Collection<QlieRunningGame.ExitTarget> targets) {
        if (context == null || targets == null || targets.isEmpty()) return;
        Context app = context.getApplicationContext();
        LinkedHashSet<QlieRunningGame.ExitTarget> unique = new LinkedHashSet<>();
        for (QlieRunningGame.ExitTarget target : targets) {
            if (target != null) unique.add(target);
        }
        for (QlieRunningGame.ExitTarget target : unique) {
            Intent ack = new Intent(QlieContract.ACTION_HOST_EXITED);
            ack.setClassName(target.callbackPackage, QlieContract.HOST_EXIT_RECEIVER);
            ack.putExtra(QlieContract.EXTRA_ENGINE, QlieContract.ENGINE_ID);
            ack.putExtra(QlieContract.EXTRA_GAME_ID, target.gameId);
            ack.putExtra(QlieContract.EXTRA_EXIT_TOKEN, target.exitToken);
            try {
                app.sendBroadcast(ack);
            } catch (Exception error) {
                Log.w(TAG, "Failed to deliver clean-exit ack", error);
            }
        }
    }
}
