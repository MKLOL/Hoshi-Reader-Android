package moe.antimony.hoshi.navigation

import androidx.compose.runtime.saveable.Saver
import androidx.navigation3.runtime.NavKey
import moe.antimony.hoshi.features.dictionary.DictionarySettings

internal class AppLaunchRouteStateHolder(private var dictionaryDefaultRouteApplied: Boolean = false) {

    fun defaultRouteAfterSettingsLoad(
        settings: DictionarySettings,
        hasPendingImport: Boolean,
        backStack: List<NavKey>,
    ): AppRoute? {
        if (dictionaryDefaultRouteApplied) {
            return null
        }
        dictionaryDefaultRouteApplied = true
        return if (
            settings.dictionaryTabDefault &&
            !hasPendingImport &&
            backStack.size == 1 &&
            backStack.lastOrNull() == AppRoute.BooksRoute
        ) {
            AppRoute.DictionaryRoute
        } else {
            null
        }
    }

    companion object {
        /** Recreating the activity, for example for dark mode, is not another launch. */
        val Saver = Saver<AppLaunchRouteStateHolder, Boolean>(
            save = { it.dictionaryDefaultRouteApplied },
            restore = ::AppLaunchRouteStateHolder,
        )
    }
}
