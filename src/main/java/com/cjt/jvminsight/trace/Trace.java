package com.cjt.jvminsight.trace;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记需要进调用树的方法。
 *
 * <p>只对跨 Bean 调用生效——同类内部 {@code this.xxx()} 不经过 Spring 代理，不会产生子节点。
 * 这是 L2 最容易踩的坑，也是为什么业务编排要放在上层而不是服务内部互相调用。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Trace {

    /** 留空时用 {@code 类简单名.方法名}，显式指定可把节点名写成业务语义。 */
    String value() default "";
}
