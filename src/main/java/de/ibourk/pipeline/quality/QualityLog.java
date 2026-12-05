package de.ibourk.pipeline.quality;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * Writes the validations of a run to DuckDB, next to the OMOP tables: one row per source record in
 * {@code dq_record} and one per finding in {@code dq_issue}. Replaced on every run, like the OMOP tables.
 */
public final class QualityLog {

    private QualityLog() {}

    public static void write(Connection db, List<Validation> validations) throws SQLException {
        boolean autoCommit = db.getAutoCommit();
        db.setAutoCommit(false);
        try (Statement st = db.createStatement()) {
            st.execute("DROP TABLE IF EXISTS dq_issue");
            st.execute("DROP TABLE IF EXISTS dq_record");
            st.execute("""
                    CREATE TABLE dq_record (hospital VARCHAR NOT NULL, source VARCHAR NOT NULL,
                        record_id VARCHAR NOT NULL, outcome VARCHAR NOT NULL)""");
            st.execute("""
                    CREATE TABLE dq_issue (hospital VARCHAR NOT NULL, source VARCHAR NOT NULL,
                        record_id VARCHAR NOT NULL, severity VARCHAR NOT NULL, category VARCHAR NOT NULL,
                        code VARCHAR NOT NULL, message VARCHAR NOT NULL)""");
            try (PreparedStatement record = db.prepareStatement("INSERT INTO dq_record VALUES (?, ?, ?, ?)");
                    PreparedStatement issue = db.prepareStatement("INSERT INTO dq_issue VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                for (Validation v : validations) {
                    record.setString(1, v.hospital());
                    record.setString(2, v.source());
                    record.setString(3, v.recordId());
                    record.setString(4, v.outcome().name());
                    record.addBatch();
                    for (Validation.Issue i : v.issues()) {
                        issue.setString(1, v.hospital());
                        issue.setString(2, v.source());
                        issue.setString(3, v.recordId());
                        issue.setString(4, i.severity().name());
                        issue.setString(5, i.category().name());
                        issue.setString(6, i.code());
                        issue.setString(7, i.message());
                        issue.addBatch();
                    }
                }
                record.executeBatch();
                issue.executeBatch();
            }
            db.commit();
        } catch (SQLException | RuntimeException e) {
            db.rollback();
            throw e;
        } finally {
            db.setAutoCommit(autoCommit);
        }
    }
}
