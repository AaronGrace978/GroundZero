# ARCore
-keep class com.google.ar.** { *; }
-dontwarn com.google.ar.**
# kotlinx.serialization JSON element tree is used reflectively-free, but keep metadata safe
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

# Anthropic Java SDK: JSON (de)serialization uses Jackson reflection over the model classes.
-keep class com.anthropic.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class kotlin.Metadata { *; }
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses, RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
-dontwarn com.fasterxml.jackson.**
-dontwarn com.google.auto.value.AutoValue
-dontwarn io.opentelemetry.**
-dontwarn org.slf4j.**
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
# Only used by the SDK's structured-output schema generator (not used by GroundZero; API 26+).
-dontwarn java.lang.reflect.AnnotatedParameterizedType
-dontwarn java.lang.reflect.AnnotatedType
-dontwarn com.github.victools.**
