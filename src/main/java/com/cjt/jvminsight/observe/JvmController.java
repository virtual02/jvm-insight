package com.cjt.jvminsight.observe;

import com.cjt.jvminsight.jvm.JvmProbeStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * JVM 内部观测面。放在 {@code observe} 包，不走 {@code /api} 前缀，
 * 所以它自己的耗时不进 L1 的统计——观测接口污染被观测数据是最常见的自欺。
 */
@RestController
@RequestMapping("/observe")
public class JvmController {

    private final JvmProbeStore probe;

    public JvmController(JvmProbeStore probe) {
        this.probe = probe;
    }

    @GetMapping("/jvm")
    public JvmProbeStore.Snapshot jvm() {
        return probe.view();
    }

    /** 临时诊断：Agent 到底在不在、MBean 能不能读到、字节码埋点有没有生效。 */
    @GetMapping("/jvm/diag")
    public java.util.Map<String, Object> diag() {
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("property", String.valueOf(System.getProperty("jvminsight.agent")));
        map.put("instrumentedFlag", com.cjt.jvminsight.agent.AgentHooks.instrumented());
        try {
            javax.management.MBeanServer server = java.lang.management.ManagementFactory.getPlatformMBeanServer();
            javax.management.ObjectName name = new javax.management.ObjectName("com.cjt.jvminsight.agent:type=Sampler");
            map.put("registered", server.isRegistered(name));
            map.put("domains", String.join(",", server.getDomains()));
            if (server.isRegistered(name)) {
                for (String attr : new String[]{"Samples", "IntervalMs", "InstrumentedClasses", "InstrumentedMethods",
                        "DistinctStacks", "DroppedStacks", "CollapsedStacks"}) {
                    try {
                        Object value = server.getAttribute(name, attr);
                        map.put(attr, value instanceof String[] arr ? ("String[" + arr.length + "] " + (arr.length > 0 ? arr[0] : "")) : value);
                    } catch (Exception e) {
                        map.put(attr, "ERR " + e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            map.put("error", e.toString());
        }
        return map;
    }
}
