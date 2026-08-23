# HiveMQ / Netty rely on reflection; keep them intact.
-keep class com.hivemq.** { *; }
-keep class io.netty.** { *; }
-dontwarn io.netty.**
-dontwarn com.hivemq.**
-dontwarn org.slf4j.**
