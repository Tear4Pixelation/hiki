package io.hiki.app

import platform.UIKit.UIApplication
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene

/** The app's window (the key one, else the first). */
internal fun currentWindow(): UIWindow? {
    val windows = UIApplication.sharedApplication.connectedScenes
        .filterIsInstance<UIWindowScene>()
        .flatMap { scene -> scene.windows.filterIsInstance<UIWindow>() }
    return windows.firstOrNull { window -> window.isKeyWindow() } ?: windows.firstOrNull()
}

/** The screen on top, which system pickers are presented from. */
internal fun topViewController(): UIViewController? {
    var controller = currentWindow()?.rootViewController ?: return null
    while (true) controller = controller.presentedViewController ?: return controller
}
