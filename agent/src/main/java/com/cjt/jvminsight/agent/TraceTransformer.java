package com.cjt.jvminsight.agent;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AdviceAdapter;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把带 {@code @Trace} 的方法改写成"进来开节点、出去关节点"。
 *
 * <p>两遍扫描是必要的：ASM 的注解在 {@code visitMethod} 返回**之后**才被访问，
 * 一个 pass 里既想看注解又想决定要不要插指令，顺序上做不到。所以先扫一遍收集
 * {@code name+desc → 节点名}，再扫一遍动手改。
 *
 * <p>只改 {@code demo} 包：观测工具不该无差别改写全世界的字节码，改写面越大，
 * 加载期的风险面越大（这也是为什么这里不用"全量增强"这种省事的做法）。
 */
public class TraceTransformer implements ClassFileTransformer {

    private static final String TARGET_PREFIX = "com/cjt/jvminsight/demo/";
    private static final String TRACE_DESC = "Lcom/cjt/jvminsight/trace/Trace;";
    private static final String HOOKS = "com/cjt/jvminsight/agent/AgentHooks";

    private static final AtomicLong CLASSES = new AtomicLong();
    private static final AtomicLong METHODS = new AtomicLong();

    public static long classes() {
        return CLASSES.get();
    }

    public static long methods() {
        return METHODS.get();
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] bytes) {
        if (className == null || !className.startsWith(TARGET_PREFIX)) {
            return null;
        }
        try {
            Map<String, String> targets = scan(className, bytes);
            if (targets.isEmpty()) {
                return null;
            }

            ClassReader reader = new ClassReader(bytes);
            ClassWriter writer = new LoaderAwareWriter(reader, ClassWriter.COMPUTE_FRAMES, loader);
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                    String spanName = targets.get(name + descriptor);
                    if (spanName == null || mv == null
                            || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                        return mv;
                    }
                    METHODS.incrementAndGet();
                    return new AdviceAdapter(Opcodes.ASM9, mv, access, name, descriptor) {
                        @Override
                        protected void onMethodEnter() {
                            push(spanName);
                            invokeStatic(Type.getObjectType(HOOKS), new org.objectweb.asm.commons.Method(
                                    "enter", "(Ljava/lang/String;)V"));
                        }

                        @Override
                        protected void onMethodExit(int opcode) {
                            push(spanName);
                            invokeStatic(Type.getObjectType(HOOKS), new org.objectweb.asm.commons.Method(
                                    "exit", "(Ljava/lang/String;)V"));
                        }
                    };
                }
            };
            reader.accept(visitor, ClassReader.EXPAND_FRAMES);
            CLASSES.incrementAndGet();
            return writer.toByteArray();
        } catch (Throwable error) {
            // 改写失败必须回退到原始字节：观测工具把业务类改坏，是最不可接受的故障
            System.err.println("[jvm-insight-agent] transform failed on " + className + ": " + error);
            return null;
        }
    }

    private Map<String, String> scan(String className, byte[] bytes) {
        Map<String, String> targets = new HashMap<>();
        String simple = className.substring(className.lastIndexOf('/') + 1);
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                boolean skip = (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || name.startsWith("<");
                if (skip) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                        if (!TRACE_DESC.equals(desc)) {
                            return null;
                        }
                        String[] spanName = {simple + "." + name};
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String key, Object value) {
                                if ("value".equals(key) && value instanceof String text && !text.isEmpty()) {
                                    spanName[0] = text;
                                }
                            }

                            @Override
                            public void visitEnd() {
                                targets.put(name + descriptor, spanName[0]);
                            }
                        };
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return targets;
    }

    /**
     * {@code COMPUTE_FRAMES} 默认用"ClassWriter 自己的类加载器"去解析类型，那是系统类加载器，
     * 看不到 Spring Boot 加载的业务类和依赖。这里换成被改写类自己的加载器，算不出来再退回 Object。
     */
    private static final class LoaderAwareWriter extends ClassWriter {

        private final ClassLoader loader;

        private LoaderAwareWriter(ClassReader reader, int flags, ClassLoader loader) {
            super(reader, flags);
            this.loader = loader;
        }

        @Override
        protected ClassLoader getClassLoader() {
            return loader != null ? loader : TraceTransformer.class.getClassLoader();
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            try {
                return super.getCommonSuperClass(type1, type2);
            } catch (Throwable error) {
                return "java/lang/Object";
            }
        }
    }
}
