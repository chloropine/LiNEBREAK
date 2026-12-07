package cc.linebreak.feature.drawer.switcher

import cc.linebreak.core.store.StoreOf
import cc.linebreak.feature.drawer.HomeFeature
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** The Server Flow title wired to Home. */
@Composable
fun ServerFlowTitle(
    store: StoreOf<HomeFeature.State, HomeFeature.Action>,
    onManage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HarnessSelector(store, onManage, modifier)
}
