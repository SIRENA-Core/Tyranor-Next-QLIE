// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

/**
 * Intent launch contract shared verbatim between Tyranor Next and the QLIE external host APK.
 */
public final class QlieContract {
    private QlieContract() {}

    public static final String PACKAGE = "com.tyranor.next.qlie";
    public static final String LAUNCH_ACTIVITY = "com.tyranor.next.qlie.QlieLaunchActivity";
    public static final String ACTION_RUN = "com.tyranor.next.qlie.action.RUN";
    public static final String ENGINE_ID = "qlie";
    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_TITLE_LENGTH = 200;

    public static final String EXTRA_PREFIX = "com.tyranor.next.extra.";
    public static final String EXTRA_PROTOCOL_VERSION = EXTRA_PREFIX + "PROTOCOL_VERSION";
    public static final String EXTRA_ENGINE = EXTRA_PREFIX + "ENGINE";
    public static final String EXTRA_GAME_ID = EXTRA_PREFIX + "GAME_ID";
    public static final String EXTRA_GAME_NAME = EXTRA_PREFIX + "GAME_NAME";
    public static final String EXTRA_GAME_DIR = EXTRA_PREFIX + "GAME_DIR";
    public static final String EXTRA_SETTINGS_JSON = EXTRA_PREFIX + "SETTINGS_JSON";
    public static final String EXTRA_LOCALE = EXTRA_PREFIX + "LOCALE";
    public static final String EXTRA_EXIT_TOKEN = EXTRA_PREFIX + "EXIT_TOKEN";
    public static final String EXTRA_EXIT_CALLBACK_PACKAGE = EXTRA_PREFIX + "EXIT_CALLBACK_PACKAGE";

    public static final String ACTION_HOST_EXITED = "com.tyranor.next.action.EXTERNAL_LAUNCH_EXITED";
    public static final String HOST_EXIT_RECEIVER =
        "com.tyranor.next.core.game.save.sync.ExternalLaunchExitReceiver";

    static final String INTERNAL_GAME_DIR = "com.tyranor.next.qlie.internal.GAME_DIR";
    static final String INTERNAL_STATE_DIR = "com.tyranor.next.qlie.internal.STATE_DIR";
    static final String INTERNAL_GAME_ID = "com.tyranor.next.qlie.internal.GAME_ID";
    static final String INTERNAL_GAME_NAME = "com.tyranor.next.qlie.internal.GAME_NAME";
    static final String INTERNAL_SETTINGS_JSON = "com.tyranor.next.qlie.internal.SETTINGS_JSON";
    static final String INTERNAL_HOST_LOCALE = "com.tyranor.next.qlie.internal.HOST_LOCALE";
    static final String INTERNAL_FONT_PATH = "com.tyranor.next.qlie.internal.FONT_PATH";
    static final String INTERNAL_SYSTEM_DATA_PATH = "com.tyranor.next.qlie.internal.SYSTEM_DATA_PATH";
    static final String INTERNAL_FINGERPRINT = "com.tyranor.next.qlie.internal.FINGERPRINT";
    static final String INTERNAL_EXIT_TOKEN = "com.tyranor.next.qlie.internal.EXIT_TOKEN";
    static final String INTERNAL_EXIT_CALLBACK_PACKAGE =
        "com.tyranor.next.qlie.internal.EXIT_CALLBACK_PACKAGE";
}
