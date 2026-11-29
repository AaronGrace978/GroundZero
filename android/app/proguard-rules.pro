# ARCore
-keep class com.google.ar.** { *; }
-dontwarn com.google.ar.**
# kotlinx.serialization JSON element tree is used reflectively-free, but keep metadata safe
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
