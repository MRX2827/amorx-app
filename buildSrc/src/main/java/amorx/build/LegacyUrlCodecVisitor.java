package amorx.build;

import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** NewPipe uses Java 10 URL codecs which Android only added in API 33.
 * Replace the Charset overload with the equivalent API 1 encoding-name overload.
 * The inserted Charset.name() preserves the input encoding, stack size and null behavior.
 */
public final class LegacyUrlCodecVisitor extends ClassVisitor {
    public LegacyUrlCodecVisitor(ClassVisitor next) { super(Opcodes.ASM9, next); }

    @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                               String signature, String[] exceptions) {
        return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
            @Override public void visitMethodInsn(int opcode, String owner, String method, String desc, boolean itf) {
                if (opcode == Opcodes.INVOKESTATIC
                        && ((owner.equals("java/net/URLDecoder") && method.equals("decode"))
                            || (owner.equals("java/net/URLEncoder") && method.equals("encode")))
                        && desc.equals("(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;")) {
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/charset/Charset", "name", "()Ljava/lang/String;", false);
                    desc = "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;";
                }
                super.visitMethodInsn(opcode, owner, method, desc, itf);
            }
        };
    }
}
