package com.company.project.dto.cleaning;
/** 兼容参数修改请求。客户端通过请求号重试，版本用于并发校验。 */
public record SettingsUpdateDto(String requestId, Long expectedVersion,
                                      CleaningSettingsDto settings) { }
