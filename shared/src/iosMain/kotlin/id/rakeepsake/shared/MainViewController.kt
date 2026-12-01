package id.rakeepsake.shared

import androidx.compose.ui.window.ComposeUIViewController
import id.rakeepsake.shared.resources.Res
import id.rakeepsake.shared.ui.RaSharedApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ExperimentalResourceApi
import platform.UIKit.UIViewController
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

object IosAppRuntime {
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bridge: IosPlatformBridge by lazy { IosPlatformBridge() }

    @OptIn(ExperimentalResourceApi::class)
    val controller: SharedAppController by lazy {
        SharedAppController(
            bridge = bridge,
            loadMembersJson = {
                Res.readBytes("files/members.json").decodeToString()
            },
        )
    }

    fun handleIncomingUrl(url: String) {
        controller.handleIncomingUrl(url)
    }

    fun runBackgroundRefresh(onSuccess: () -> Unit, onFailure: () -> Unit) {
        bgScope.launch {
            val ok = runCatching {
                val hasLive = controller.pollLiveOnce()
                controller.watchPostsOnce()
                hasLive
            }.isSuccess
            dispatch_async(dispatch_get_main_queue()) {
                if (ok) onSuccess() else onFailure()
            }
        }
    }
}

fun MainViewController(): UIViewController = ComposeUIViewController {
    RaSharedApp(IosAppRuntime.controller)
}
