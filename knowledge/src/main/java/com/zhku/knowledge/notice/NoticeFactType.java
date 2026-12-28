package com.zhku.knowledge.notice;

/** 选课通知中可单独审核的办理事实。 */
public enum NoticeFactType {
    COURSE_SELECTION,
    COURSE_WITHDRAWAL,
    COURSE_SUPPLEMENT,
    COURSE_CHANGE,
    CREDIT_RULE,
    SUPPLEMENT_RULE,
    GENERAL_RULE;

    public boolean requiresWindow() {
        return this != CREDIT_RULE && this != SUPPLEMENT_RULE && this != GENERAL_RULE;
    }
}
