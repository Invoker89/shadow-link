# Keep JNI entry points stable for the bundled tun2proxy wrapper.
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class com.example.operaproxy.ProxyVpnService { *; }

# tor-android: нативный tor обращается к полям и методам `TorService` по именам
# через JNI — `torConfiguration`, `torControlFd`, `runMain` и соседи. R8 их
# переименовывает, и падение выглядит как `NoSuchFieldError: no "J" field
# "torConfiguration"` на первом же запуске tor, причём только в релизной сборке.
# Проверено на Pixel 4a: быстрая сборка (без R8) работала, релизная роняла
# процесс `:vpn` дважды подряд.
-keep class org.torproject.jni.TorService { *; }
-keep class org.torproject.jni.TorService$* { *; }

# jtorctl читает ответы управляющего порта отражением по именам классов событий.
-keep class net.freehaven.tor.control.** { *; }

# Инфлейтер видов с переводом интерфейса: AppCompat создаёт его отражением по имени
# класса из темы (`viewInflaterClass`). Без правила R8 переименует класс, и разметка
# молча раздуется штатным инфлейтером — непереведённой.
-keep class com.example.nova.LinkNetViewInflater { <init>(); }

# Go core wrapper classes (extracted from nova-core-api AAR proguard.txt).
-keep class go.** { *; }
-keep class nova.** { *; }

# Link NET was only ever shipped as a non-minified debug build; keep its classes
# and JNI/reflection entry points intact in the merged Shadow Link release.
-keep class com.shadow.linknet.** { *; }
-keep class com.example.nova.** { *; }

