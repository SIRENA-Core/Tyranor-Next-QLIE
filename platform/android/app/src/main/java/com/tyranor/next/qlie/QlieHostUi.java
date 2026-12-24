// SPDX-License-Identifier: MPL-2.0
package com.tyranor.next.qlie;

import android.content.Context;
import android.content.res.Configuration;
import android.view.ContextThemeWrapper;
import java.util.IllformedLocaleException;
import java.util.Locale;

final class QlieHostUi {
    private QlieHostUi() {}

    static Context localized(Context context, String tag) {
        Locale locale = Locale.SIMPLIFIED_CHINESE;
        if (tag != null && !tag.trim().isEmpty()) {
            try {
                locale = new Locale.Builder().setLanguageTag(tag.trim()).build();
            } catch (IllformedLocaleException error) {
                android.util.Log.w("TYN-QLIE", "Ignoring invalid LOCALE");
            }
        }
        Configuration configuration = new Configuration(context.getResources().getConfiguration());
        configuration.setLocale(locale);
        ContextThemeWrapper localized = new ContextThemeWrapper(context, context.getTheme());
        localized.applyOverrideConfiguration(configuration);
        return localized;
    }

    static int message(QlieLaunchRequest.Error error) {
        switch (error) {
            case INVALID_VERSION: return R.string.invalid_protocol;
            case UPDATE_REQUIRED: return R.string.update_required;
            case WRONG_ENGINE: return R.string.wrong_engine;
            case MISSING_DIRECTORY: return R.string.missing_directory;
            default: throw new AssertionError(error);
        }
    }
}
