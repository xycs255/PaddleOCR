package com.xycs.vmbench.labapp.proc;

import java.io.IOException;

/**
 * 令牌与通道密钥 K 的存放处（只在 :lab 进程用）。契约测试对 {@link MemSecretStore} 与 {@link KeystoreSecretStore} 跑同一套。
 * 任何异常消息都不含令牌 / K 的内容。
 */
public interface SecretStore {
    boolean hasToken();

    boolean hasKey();

    /** 先按核心的令牌格式校验（github_pat_ 前缀 + 字符集）；不合格抛 IllegalArgumentException（消息固定，不含输入）。 */
    void putToken(String token) throws IOException;

    /** 不存在返回 null；调用方不得记录或长期持有。 */
    String token();

    /** 令牌末 4 位；没有返回 ""。 */
    String tokenLast4();

    void clearToken() throws IOException;

    /** 生成 32 字节随机 K 并保存，返回一份拷贝（调用方显示完立刻清零）。 */
    byte[] newKey() throws IOException;

    /** K 的拷贝；不存在返回 null。 */
    byte[] key();

    void clearKey() throws IOException;

    /** 清令牌 + K + 文件 + 包装密钥。 */
    void wipe();

    /** 上一次读取发现密钥材料丢了或被改了（已清掉）：只报告一次，读完复位。 */
    boolean takeLost();
}
