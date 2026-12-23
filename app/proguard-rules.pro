-keep class io.github.libxposed.api.** { *; }
-keep interface io.github.libxposed.api.** { *; }
-keep class com.eza.hyperglow.root.HookEntry { *; }
-keep class com.eza.hyperglow.** extends android.app.Service { *; }
-keep class com.eza.hyperglow.** extends android.content.ContentProvider { *; }
# SpicySetupProbe — the diagnostic root process launches this class by fully-qualified name
# through app_process, so the class name and main(String[]) entry point must survive R8.
-keep class com.eza.hyperglow.diagnostics.SpicySetupProbe { public static void main(java.lang.String[]); }
# SuperLyricApi — keep the whole SDK (api + internal + v4 + wire) unobfuscated: the v4 wire
# codec reflects over @Wire fields, and the receiver/BinderHub construction path must stay
# stable in release builds. (The old `.*` rule only covered the root package, leaving
# internal/wire classes renamed/obfuscated by R8.)
-keep class com.hchen.superlyricapi.** { *; }
# HyperLyric plugin API — plugin dexes link these classes by FQCN through the parent
# ClassLoader at runtime; any rename/obfuscation breaks plugin loading.
-keep class com.lidesheng.hyperlyric.plugin.api.** { *; }
# SuperLyricApi references android.os.ServiceManager, a hidden API not present in the
# public SDK; suppress the R8 "missing class" error during release minification.
-dontwarn android.os.ServiceManager
# DexKit — the bridge, query DSL, and matchers are invoked through the module's own code;
# keep their public surface unobfuscated so signatures match the upstream 2.2.0 artifact.
-keep class org.luckypray.dexkit.** { *; }

# HLE official Provider Pack compatibility: pack DEX links against these fixed FQCNs at runtime.
-keep class com.juren233.hyperlyricsenhanced.** { *; }
-keep class io.github.proify.lyricon.** { *; }
