package com.doubledimple.ociserver.config.datamigration;

/** Public migration errors never retain SQL, credentials, file contents or a nested exception. */
public class MigrationImportException extends RuntimeException {
    private final String code;
    private final String outcome;
    /** Safe internal metadata (stage/table/column/type only, never row values or SQL) for server logs. */
    private final String diagnostic;

    public MigrationImportException(String code, String outcome) {
        this(code, outcome, null);
    }

    public MigrationImportException(String code, String outcome, String diagnostic) {
        super(code);
        this.code = code;
        this.outcome = outcome;
        this.diagnostic = diagnostic;
    }

    public String getCode() { return code; }
    public String getOutcome() { return outcome; }
    public String getDiagnostic() { return diagnostic; }
}
