# SQLCipher for Android (BSD-3-Clause). Keep its native bindings and public API.
-keep class net.zetetic.database.** { *; }
-keepclassmembers class net.zetetic.database.** { *; }

# jsoup parses HTML and CSS with some of its own helper classes.
-keep class org.jsoup.** { *; }
-dontwarn org.jspecify.annotations.**

# WorkManager loads its Room database class by reflection. Room's own rule only covers direct
# subclasses of RoomDatabase, and WorkDatabase_Impl extends WorkDatabase, so keep it here.
-keep class androidx.work.impl.WorkDatabase_Impl { <init>(); }

# WorkManager loads its workers by class name from the manifest and Room-like reflection.
-keep class app.kiri.email.background.SyncWorker { <init>(...); }
-keep class app.kiri.email.background.OutboxWorker { <init>(...); }
