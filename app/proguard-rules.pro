# youtubedl-android, Jackson, and Apache Commons Compress use reflection at runtime
# (e.g. ExtraFieldUtils.register calls Class.newInstance() on ZipExtraField classes).
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class org.apache.commons.io.** { *; }
-dontwarn com.fasterxml.jackson.databind.**
-dontwarn org.apache.commons.io.**
-dontwarn org.apache.commons.compress.**
