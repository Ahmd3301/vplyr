# Add project specific ProGuard rules here.

# The extractor stack is chosen by an id string and does its own HTML/JSON
# parsing. Nothing in it uses reflection today, but a site-specific extractor
# reaching for a class by name at runtime would fail only in release, which is
# the worst place to find out. Keep the package and its members.
-keep class com.vplyr.extractor.** { *; }
-keep interface com.vplyr.extractor.** { *; }
