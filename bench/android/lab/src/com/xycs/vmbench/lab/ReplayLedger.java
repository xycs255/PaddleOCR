package com.xycs.vmbench.lab;

import java.io.IOException;

/**
 * 重放登记库：每条已受理命令的 id 和 nonce 只能出现一次（at-most-once）。
 * 写失败（IOException）= 调用方必须拒绝执行：宁可不跑，也不能在无法登记的情况下执行。
 */
public interface ReplayLedger {
    enum Admit { NEW, DUP_ID, DUP_NONCE }

    /** nonce 传 "-" 表示不登记 nonce（用于命令字段不全、只想把 id 标成「已终结」的情况）。 */
    Admit admit(String id, String nonce, long expires, long nowSec) throws IOException;

    boolean knowsId(String id);

    int size();
}
