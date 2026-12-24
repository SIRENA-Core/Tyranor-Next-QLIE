// SPDX-License-Identifier: MPL-2.0
package org.crysirror.player;

import android.content.Context;
import android.view.Surface;

/**
 * Thin JNI bridge matching the symbol names exported by {@code libcrysirror_mobile.so}
 * ({@code Java_org_crysirror_player_Native_*}). Host UI and launch contract live under
 * {@code com.tyranor.next.qlie}.
 */
public final class Native {
    static {
        System.loadLibrary("crysirror_mobile");
    }

    private Native() {}

    public static native String initialize(Context applicationContext);

    public static native String probe(String path);

    public static native String start(String request, Surface surface, int width, int height);

    public static native String attach(long session, Surface surface, int width, int height);

    public static native String detach(long session, long surfaceGeneration);

    public static native String command(long session, String request);

    public static native void destroy(long session);
}
