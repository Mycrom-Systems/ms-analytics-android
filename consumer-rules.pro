# Rules every app that shrinks its code (R8) gets with this SDK.
# Session replay knows the views it must not read (maps, players, cameras, ads, keypads, Jetpack Compose) by their class names
# (GREY_NAMES in ReplayCapture.kt). Renamed, they would pass for ordinary views, so their names are kept.
-keepnames class **.MapView
-keepnames class **.GoogleMap
-keepnames class **.PlayerView
-keepnames class **.StyledPlayerView
-keepnames class **.CameraView
-keepnames class **.PreviewView
-keepnames class **.AdView
-keepnames class **.NativeAdView
-keepnames class androidx.compose.ui.platform.AndroidComposeView
-keepnames class **.KeyboardView
# ComposeOutline.kt is compiled against Compose, which an app without Compose doesn't have. It is never loaded there.
-dontwarn androidx.compose.**
