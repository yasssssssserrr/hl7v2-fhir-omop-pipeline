package de.ibourk.pipeline.quality;

import java.util.ArrayList;
import java.util.List;

/**
 * The quality findings for one source record (an HL7 v2 message or a CSV row). A technical error rejects the
 * record: none of its resources are loaded. A warning keeps the record and its values unchanged, and is recorded.
 */
public final class Validation {

    public enum Outcome { VALID, WARNING, REJECTED }

    /** Technical: the record breaks the interface contract. Plausibility: the record is readable, a value is odd. */
    public enum Category { TECHNICAL, PLAUSIBILITY }

    public record Issue(Outcome severity, Category category, String code, String message) {}

    private final String hospital;
    private final String source;
    private final String recordId;
    private final List<Issue> issues = new ArrayList<>();

    public Validation(String hospital, String source, String recordId) {
        this.hospital = hospital;
        this.source = source;
        this.recordId = recordId;
    }

    public void reject(String code, String message) {
        issues.add(new Issue(Outcome.REJECTED, Category.TECHNICAL, code, message));
    }

    public void warn(Category category, String code, String message) {
        issues.add(new Issue(Outcome.WARNING, category, code, message));
    }

    public boolean rejected() {
        return outcome() == Outcome.REJECTED;
    }

    public Outcome outcome() {
        Outcome worst = Outcome.VALID;
        for (Issue issue : issues) {
            if (issue.severity().compareTo(worst) > 0) worst = issue.severity();
        }
        return worst;
    }

    public String hospital() {
        return hospital;
    }

    public String source() {
        return source;
    }

    public String recordId() {
        return recordId;
    }

    public List<Issue> issues() {
        return List.copyOf(issues);
    }
}
