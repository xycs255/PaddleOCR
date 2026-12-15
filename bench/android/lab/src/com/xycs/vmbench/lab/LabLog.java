package com.xycs.vmbench.lab;

/**
 * 实验室日志的统一出口。调用方只许写 id / 状态码 / 计数这类结构化信息，
 * 不许写令牌、密钥、请求头、响应正文（测试里用金丝雀令牌检查任何一条日志都不含它）。
 */
public interface LabLog {
    void log(String line);

    LabLog NONE = new LabLog() {
        @Override
        public void log(String line) {}
    };
}
