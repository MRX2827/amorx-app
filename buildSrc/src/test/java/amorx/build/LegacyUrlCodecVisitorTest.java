package amorx.build;

import org.junit.Test;
import org.objectweb.asm.*;
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.util.jar.*;
import static org.junit.Assert.*;

public class LegacyUrlCodecVisitorTest {
    private static final String UTILS = "org.schabi.newpipe.extractor.utils.Utils";
    private byte[] transform(byte[] input) {
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(input).accept(new LegacyUrlCodecVisitor(writer), 0);
        return writer.toByteArray();
    }
    private Class<?> patchedUtils() throws Exception {
        byte[] bytes;
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream(UTILS.replace('.', '/') + ".class")) {
            bytes = transform(stream.readAllBytes());
        }
        final byte[] patched = bytes;
        return new ClassLoader(getClass().getClassLoader()) {
            @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
                if (name.equals(UTILS)) {
                    Class<?> found = findLoadedClass(name);
                    return found == null ? defineClass(name, patched, 0, patched.length) : found;
                }
                return super.loadClass(name);
            }
        }.loadClass(UTILS);
    }
    @Test public void realExtractorUtf8RoundTripAndPlusEscaping() throws Exception {
        Class<?> utils = patchedUtils();
        String value = "Мурас / ESPAÇO + 2Pac & 🎵";
        String encoded = (String) utils.getMethod("encodeUrlUtf8", String.class).invoke(null, value);
        assertTrue(encoded.contains("%2B"));
        assertEquals(value, utils.getMethod("decodeUrlUtf8", String.class).invoke(null, encoded));
        assertEquals("a b+c", utils.getMethod("decodeUrlUtf8", String.class).invoke(null, "a+b%2Bc"));
    }
    @Test public void queryPathFromCrashHandlesPlaylistAndVideoParameters() throws Exception {
        Class<?> utils = patchedUtils();
        URL url = new URL("https://www.youtube.com/watch?v=vAILCOvgF7s&list=PLtest%2B123&title=%D0%9C%D1%83%D1%80%D0%B0%D1%81");
        assertEquals("vAILCOvgF7s", utils.getMethod("getQueryValue", URL.class, String.class).invoke(null, url, "v"));
        assertEquals("PLtest+123", utils.getMethod("getQueryValue", URL.class, String.class).invoke(null, url, "list"));
        assertEquals("Мурас", utils.getMethod("getQueryValue", URL.class, String.class).invoke(null, url, "title"));
    }
    @Test public void invalidPercentEncodingStillFailsNormally() throws Exception {
        try { patchedUtils().getMethod("decodeUrlUtf8", String.class).invoke(null, "%ZZ"); fail(); }
        catch (InvocationTargetException error) { assertTrue(error.getCause() instanceof IllegalArgumentException); }
    }
    @Test public void allExtractorClassesHaveNoApi33UrlCodecCallsAfterTransform() throws Exception {
        File jar = new File(Class.forName(UTILS).getProtectionDomain().getCodeSource().getLocation().toURI());
        final int[] original = {0}, remaining = {0};
        try (JarFile file = new JarFile(jar)) {
            var entries = file.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (!entry.getName().endsWith(".class")) continue;
                byte[] bytes;
                try (InputStream stream = file.getInputStream(entry)) { bytes = stream.readAllBytes(); }
                scan(bytes, original); scan(transform(bytes), remaining);
            }
        }
        assertTrue("Must exercise the actual upstream incompatible calls", original[0] >= 2);
        assertEquals("No API33 overload may remain", 0, remaining[0]);
        System.out.println("NewPipe URL codec audit: " + original[0] + " incompatible calls rewritten; 0 remain");
    }
    private void scan(byte[] bytes, int[] count) {
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                        if ((owner.equals("java/net/URLDecoder") || owner.equals("java/net/URLEncoder"))
                                && desc.contains("Ljava/nio/charset/Charset;")) count[0]++;
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
}
