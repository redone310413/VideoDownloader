-dontwarn java.beans.**
-dontwarn org.w3c.dom.bootstrap.**
-dontwarn com.fasterxml.jackson.databind.ext.**
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }
# commons-compress finds zip extra-field handlers by reflection
-keep class org.apache.commons.compress.archivers.zip.** { *; }
-keep class app.videodownloader.SettingsActivity$Screen { <init>(); }
