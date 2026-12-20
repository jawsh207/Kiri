# SQLCipher for Android (BSD-3-Clause). Keep its native bindings and public API.
-keep class net.zetetic.database.** { *; }
-keepclassmembers class net.zetetic.database.** { *; }

# jsoup parses HTML and CSS with some of its own helper classes.
-keep class org.jsoup.** { *; }
-dontwarn org.jspecify.annotations.**

# WorkManager loads its worker by class name from the manifest and Room-like reflection.
-keep class app.mail.letter.background.SyncWorker { <init>(...); }
