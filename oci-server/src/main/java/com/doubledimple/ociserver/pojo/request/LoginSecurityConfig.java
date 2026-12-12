package com.doubledimple.ociserver.pojo.request;

import lombok.Data;

@Data
public class LoginSecurityConfig {
    public static final int DEFAULT_TENANCY_MAX_FAILURES = 2;
    public static final int DEFAULT_CREDENTIAL_MAX_FAILURES = 3;
    public static final int DEFAULT_UNKNOWN_USERNAME_MAX_FAILURES = 2;
    public static final int DEFAULT_SECURITY_QUESTION_MAX_FAILURES = 3;
    public static final boolean DEFAULT_GLOBAL_LOCK_ENABLED = true;
    public static final int DEFAULT_GLOBAL_LOCK_MAX_FAILURES = 3;

    private int tenancyMaxFailures = DEFAULT_TENANCY_MAX_FAILURES;
    private int credentialMaxFailures = DEFAULT_CREDENTIAL_MAX_FAILURES;
    private int securityQuestionMaxFailures = DEFAULT_SECURITY_QUESTION_MAX_FAILURES;
    private boolean globalLockEnabled = DEFAULT_GLOBAL_LOCK_ENABLED;
    private int globalLockMaxFailures = DEFAULT_GLOBAL_LOCK_MAX_FAILURES;
    private String securityQuestion = "";
    private boolean hasSecurityAnswer = false;
    private String securityAnswer = "";
    private boolean keepAnswer = true;

    public boolean isSecurityQuestionActive() {
        return securityQuestion != null && !securityQuestion.trim().isEmpty() && hasSecurityAnswer;
    }
}
