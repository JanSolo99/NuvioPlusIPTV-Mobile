package com.nuvio.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.nuvio.app.features.livetv.ui.CalendarScreen
import com.nuvio.app.navigation.CalendarRoute
import com.nuvio.app.navigation.DetailRoute
import com.nuvio.app.navigation.NuvioNavigator

/**
 * Live TV fork: Nuvio's Calendar button (in the Library) opens the one Calendar: Nuvio's shows and
 * episode dates merged with ours (movies, games, Live TV, Airing today, Following).
 */
@Composable
internal fun CalendarDestination(
    route: CalendarRoute,
    navController: NuvioNavigator,
) {
    val onBack = rememberGuardedPopBackStack(navController, route)
    CalendarScreen(
        onBack = onBack,
        onOpenTitle = { type, id, title -> navController.navigate(DetailRoute(type = type, id = id, title = title)) },
        modifier = Modifier.fillMaxSize(),
    )
}
