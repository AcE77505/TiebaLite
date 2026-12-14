-dontobfuscate
-optimizationpasses 2

-renamesourcefileattribute Source
-keepattributes SourceFile,LineNumberTable

-dontwarn com.squareup.picasso.**
-dontwarn com.zhihu.matisse.**
-keep class com.zhihu.matisse.**{*;}

-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

-keep class cn.jzvd.*{*;}

-keep class com.gyf.immersionbar.* {*;}
-keep class com.huanchengfly.tieba.post.models.** { *; }
-keep class com.huanchengfly.tieba.post.api.models.** { *; }

-keep public class com.huanchengfly.tieba.post.utils.TiebaLiteJavaScript { *; }

-keep public class * implements com.bumptech.glide.module.GlideModule
-keep public class * extends com.bumptech.glide.module.AppGlideModule
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** {
  **[] $VALUES;
  public *;
}

-keep class org.litepal.** {
    *;
}

-keep class * extends org.litepal.crud.LitePalSupport {
    *;
}

-keep class * implements com.google.gson.JsonDeserializer {
    *;
}

-keep class com.zhihu.matisse.**{*;}

-keep class com.lijiankun24.** { *; }

-keep class com.yalantis.ucrop** { *; }
-keep interface com.yalantis.ucrop** { *; }

# kotlin

-keep class retrofit2.** { *; }
