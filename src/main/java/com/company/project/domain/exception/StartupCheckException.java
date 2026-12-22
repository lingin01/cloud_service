package com.company.project.domain.exception;

/** 启动校验失败，消息应由应用生成且可写入错误日志。 */
public final class StartupCheckException extends IllegalStateException {
    public StartupCheckException(String message) {
        super(message);
    }
}
