package com.cjt.jvminsight.trace;

/**
 * {@link TraceContext#enter(String)} 返回的句柄。用 try-with-resources 关闭，
 * 关闭时写回退出时间并出栈；异常路径用 {@link #failed()} 打标记，但绝不吞掉异常。
 */
public final class TraceScope implements AutoCloseable {

    private final TraceContext context;
    private final RawSpan span;
    private boolean failed;
    private boolean closed;

    TraceScope(TraceContext context, RawSpan span) {
        this.context = context;
        this.span = span;
    }

    public void failed() {
        this.failed = true;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        context.exit(span, failed);
    }
}
