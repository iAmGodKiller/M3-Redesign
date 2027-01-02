-dontobfuscate
-dontoptimize
-keepattributes *
-keep class app.morphe.** {
  *;
}
-keep class com.google.** {
  *;
}
-dontwarn java.lang.reflect.AnnotatedType
-dontwarn javax.lang.model.element.Modifier

-dontwarn app.morphe.extension.music.**
-keep class app.morphe.extension.music.patches.miniplayer.** { *; }
-dontwarn app.morphe.extension.youtube.**
-keep class app.morphe.extension.youtube.patches.fullscreen.** { *; }
-dontwarn app.morphe.extension.instagram.**
-keep class app.morphe.extension.instagram.patches.layout.** { *; }
-dontwarn app.morphe.extension.maglev.**
-keep class app.morphe.extension.maglev.patches.m3nav.** { *; }
-dontwarn app.southstar21.extension.shared.**
-keep class app.southstar21.extension.shared.** { *; }
