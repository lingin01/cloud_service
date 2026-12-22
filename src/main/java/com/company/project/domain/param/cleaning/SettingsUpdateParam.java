package com.company.project.domain.param.cleaning;
import com.company.project.domain.bo.CleaningSettingsBo;
/** 保存版本和编辑开始时的读回值分别用于识别平台和现场变更。 */
public record SettingsUpdateParam(CleaningOperationContext context, long expectedVersion,
                                 CleaningSettingsBo settings, String expectedObservedVersion) {
    public SettingsUpdateParam(CleaningOperationContext context, long expectedVersion, CleaningSettingsBo settings) {
        this(context, expectedVersion, settings, null);
    }
}
