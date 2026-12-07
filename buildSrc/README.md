# Android URL codec compatibility

NewPipeExtractor v0.27.1 uses `URLDecoder.decode(String, Charset)` and
`URLEncoder.encode(String, Charset)`, which Android added in API 33. Core library
desugaring 2.1.5 does not rewrite these calls, causing NoSuchMethodError on API29.

LegacyUrlCodecVisitor replaces both with `Charset.name()` followed by the
API1 `(String, String)` overload, preserving the actual charset. The app registers
it through AGP instrumentation for all NewPipe classes and all Android variants,
before D8/R8. No runtime shim or minSdk increase is required.

Run `./gradlew :buildSrc:test --no-configuration-cache`. Tests transform the actual
pinned extractor artifact, scan all its classes for remaining incompatible calls,
and invoke UTF-8 encode/decode and query parsing from the crash path. They run on
the JVM; they do not substitute for runtime verification on an Android8–12 device.

Android reference: https://developer.android.com/reference/java/net/URLDecoder
