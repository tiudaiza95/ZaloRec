# Manifest entry points and restored fragments need their original names and constructors.
-keep,allowoptimization class com.zalorec.android.ui.MainActivity { public <init>(); }
-keep,allowoptimization class com.zalorec.android.ui.ResumeActivity { public <init>(); }
-keep,allowoptimization class com.zalorec.android.service.ZaloRecWidget { public <init>(); }
-keep,allowoptimization class com.zalorec.android.service.CallRecordingService { public <init>(); }
-keep,allowoptimization class com.zalorec.android.service.ZaloCallAccessibilityService { public <init>(); }
-keep,allowoptimization class com.zalorec.android.service.ZaloRecTileService { public <init>(); }
-keep,allowoptimization class com.zalorec.android.service.BootReceiver { public <init>(); }
-keep,allowoptimization class com.zalorec.android.service.RecordingActionReceiver { public <init>(); }
-keep,allowoptimization class androidx.core.content.FileProvider { public <init>(); }
-keep,allowoptimization class com.zalorec.android.ui.** extends androidx.fragment.app.Fragment { public <init>(); }

# AudioManager invokes these through the framework.
-keepclassmembers,allowoptimization class * extends android.media.AudioManager$AudioPlaybackCallback {
    public void onPlaybackConfigChanged(java.util.List);
}
-keepclassmembers,allowoptimization class * extends android.media.AudioManager$AudioRecordingCallback {
    public void onRecordingConfigChanged(java.util.List);
}

# Generated bindings are called directly. Preserve used factories and OTA constants only.
-keepclassmembers,allowoptimization class com.zalorec.android.databinding.*Binding {
    public static *** inflate(...);
    public static *** bind(...);
}
-keep,allowoptimization class com.zalorec.android.BuildConfig {
    public static final java.lang.String DEFAULT_UPDATE_URL;
    public static final int VERSION_CODE;
    public static final java.lang.String VERSION_NAME;
}
