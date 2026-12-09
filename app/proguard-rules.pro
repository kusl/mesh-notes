# Keep class and method names so stack traces in bug reports are readable without a mapping
# file. R8 still removes unused code and resources.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Tink refers to optional classes it never loads on Android (Google HTTP client for its key
# downloader, Joda time, annotation-only artifacts). Without these, R8 fails on missing classes.
-dontwarn com.google.api.client.**
-dontwarn org.joda.time.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
