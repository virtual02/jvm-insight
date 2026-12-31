package com.cjt.jvminsight;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 启动类。{@code @EnableScheduling} 是 L3 需要的：线程状态采样与池指标落盘都靠定时任务，
 * 而不是在请求路径上顺手抓一次——采样必须与业务负载解耦，否则"忙的时候没采到、闲的时候采一堆"。
 */
@SpringBootApplication
@EnableScheduling
public class JvmInsightApplication {

    public static void main(String[] args) {
        SpringApplication.run(JvmInsightApplication.class, args);
    }
}
