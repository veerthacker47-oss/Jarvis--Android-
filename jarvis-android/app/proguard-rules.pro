-keepattributes SourceFile,LineNumberTable
-keep class kotlinx.serialization.** { *; }
-dontwarn kotlinx.serialization.**

# Room persistence & generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }

# WorkManager & Android components
-keep class * extends androidx.work.CoroutineWorker { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
-keep class * extends android.app.Service { *; }
