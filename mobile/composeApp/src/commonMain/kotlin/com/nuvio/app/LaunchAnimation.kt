package com.nuvio.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.nuvio.app.features.settings.AppIconOption
import kotlinx.coroutines.flow.first
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.app_brand_name
import nuvio.composeapp.generated.resources.launch_symbol
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

internal val LocalLaunchAnimationLoading = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }

internal val LocalLaunchIcon = staticCompositionLocalOf { AppIconOption.ORIGINAL }

/** The Chao grows a touch and settles; upstream's animation draws its own logo, so it is not used. */
@Composable
internal fun LaunchAnimation(onFinished: () -> Unit) {
    val currentOnFinished by rememberUpdatedState(onFinished)
    val progress = remember { Animatable(0f) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.currentStateFlow.first { it == Lifecycle.State.RESUMED }
        withFrameNanos { }
        progress.animateTo(1f, tween(700, easing = FastOutSlowInEasing))
        currentOnFinished()
    }
    Image(
        painter = painterResource(Res.drawable.launch_symbol),
        contentDescription = stringResource(Res.string.app_brand_name),
        modifier = Modifier
            .size(220.dp)
            .graphicsLayer {
                val scale = 1f + 0.06f * progress.value
                scaleX = scale
                scaleY = scale
            },
    )
}
