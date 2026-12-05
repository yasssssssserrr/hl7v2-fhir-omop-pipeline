package de.ibourk.pipeline.dashboard;

import de.ibourk.pipeline.omop.OmopDatabase;
import de.ibourk.pipeline.terminology.LoincMap;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** The dashboard's questions, answered with SQL on the OMOP tables. */
@Component
public class Analytics {

    static final int HBA1C = 3004410;
    static final int EGFR = 3030354;
    static final int BINS = 20;

    public record Totals(long persons, long visits, long measurements, long concepts, double mappedShare,
            String firstDate, String lastDate) {}

    public record Month(String month, long measurements) {}

    public record MeasurementSummary(int conceptId, String loinc, String name, long measurements, long persons,
            Double median, String unit) {}

    /**
     * A local code as it occurs in OMOP, with its row in the mapping table. {@code status} is the row's status, or
     * {@code UNMAPPED} when the table has no row; {@code proposedLoinc} is the LOINC of a row that is not approved.
     */
    public record TermMapping(String hospital, String source, String localCode, String localName, String status,
            Integer version, String loinc, String proposedLoinc, int conceptId, String conceptName, long measurements) {}

    /** Per hospital: its measurements and local codes, and how many of them reached a standard concept. */
    public record HospitalSummary(String hospital, String name, long persons, long visits, long measurements,
            double mappedShare, long codes, long mappedCodes) {}

    public record IssueCount(String code, String severity, String category, long records, String example) {}

    /** Source records by validation outcome, and the most frequent findings. */
    public record Quality(long records, long valid, long warnings, long rejected, List<IssueCount> issues) {}

    /** Persons whose latest value of a measurement meets a threshold, out of all persons with a value. */
    public record Cohort(String name, String definition, long persons, long measuredPersons) {}

    public record Dashboard(Totals totals, Quality quality, List<HospitalSummary> hospitals, List<Month> months,
            List<MeasurementSummary> measurements, List<TermMapping> terminology, List<Cohort> cohorts) {}

    public record Bin(double from, double to, long count) {}

    public record Distribution(int conceptId, String name, String unit, long n, double min, double p25,
            double median, double p75, double max, List<Bin> bins) {}

    private final OmopDatabase omop;
    private final LoincMap terminology;

    public Analytics(OmopDatabase omop, LoincMap terminology) {
        this.omop = omop;
        this.terminology = terminology;
    }

    public Dashboard dashboard() throws SQLException {
        try (Connection db = omop.connect()) {
            return new Dashboard(totals(db), quality(db), hospitals(db), months(db), measurements(db), terminology(db), List.of(
                    cohort(db, "HbA1c ≥ 6.5 %",
                            "Latest HbA1c (LOINC 4548-4) at or above 6.5 %, the ADA diagnostic threshold for diabetes",
                            HBA1C, "value_as_number >= 6.5"),
                    cohort(db, "eGFR < 60",
                            "Latest eGFR (LOINC 33914-3) below 60 mL/min/1.73 m², KDIGO category G3a or worse",
                            EGFR, "value_as_number < 60")));
        }
    }

    private static Totals totals(Connection db) throws SQLException {
        return list(db, """
                SELECT (SELECT count(*) FROM person),
                       (SELECT count(*) FROM visit_occurrence),
                       count(*),
                       count(DISTINCT measurement_concept_id) FILTER (WHERE measurement_concept_id <> 0),
                       coalesce(avg(CASE WHEN measurement_concept_id <> 0 THEN 1.0 ELSE 0.0 END), 0),
                       CAST(min(measurement_date) AS VARCHAR),
                       CAST(max(measurement_date) AS VARCHAR)
                FROM measurement
                """, rs -> new Totals(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getDouble(5),
                rs.getString(6), rs.getString(7))).get(0);
    }

    private static List<Month> months(Connection db) throws SQLException {
        return list(db, """
                SELECT strftime(date_trunc('month', measurement_date), '%Y-%m') AS month, count(*)
                FROM measurement GROUP BY month ORDER BY month
                """, rs -> new Month(rs.getString(1), rs.getLong(2)));
    }

    private static List<MeasurementSummary> measurements(Connection db) throws SQLException {
        return list(db, """
                SELECT c.concept_id, c.concept_code, c.concept_name, count(*), count(DISTINCT m.person_id),
                       median(m.value_as_number), mode(m.unit_source_value)
                FROM measurement m JOIN concept c ON c.concept_id = m.measurement_concept_id
                GROUP BY ALL ORDER BY count(*) DESC, c.concept_name
                """, rs -> new MeasurementSummary(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getLong(5), (Double) rs.getObject(6), rs.getString(7)));
    }

    private static Quality quality(Connection db) throws SQLException {
        List<IssueCount> issues = list(db, """
                SELECT code, any_value(severity), any_value(category), count(DISTINCT hospital || source || record_id),
                       min(message)
                FROM dq_issue GROUP BY code ORDER BY count(DISTINCT hospital || source || record_id) DESC, code
                LIMIT 10
                """, rs -> new IssueCount(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getString(5)));
        return list(db, """
                SELECT count(*), count(*) FILTER (WHERE outcome = 'VALID'), count(*) FILTER (WHERE outcome = 'WARNING'),
                       count(*) FILTER (WHERE outcome = 'REJECTED')
                FROM dq_record
                """, rs -> new Quality(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), issues)).get(0);
    }

    private static List<HospitalSummary> hospitals(Connection db) throws SQLException {
        return list(db, """
                SELECT cs.care_site_source_value, cs.care_site_name,
                       (SELECT count(*) FROM person p WHERE p.care_site_id = cs.care_site_id),
                       count(DISTINCT v.visit_occurrence_id),
                       count(m.measurement_id),
                       coalesce(avg(CASE WHEN m.measurement_concept_id <> 0 THEN 1.0 ELSE 0.0 END)
                                FILTER (WHERE m.measurement_id IS NOT NULL), 0),
                       count(DISTINCT m.measurement_source_value),
                       count(DISTINCT m.measurement_source_value) FILTER (WHERE m.measurement_concept_id <> 0)
                FROM care_site cs
                LEFT JOIN visit_occurrence v ON v.care_site_id = cs.care_site_id
                LEFT JOIN measurement m ON m.visit_occurrence_id = v.visit_occurrence_id
                GROUP BY cs.care_site_id, cs.care_site_source_value, cs.care_site_name
                ORDER BY cs.care_site_source_value
                """, rs -> new HospitalSummary(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(5), rs.getDouble(6), rs.getLong(7), rs.getLong(8)));
    }

    /** Each local code of each hospital with its mapping status and concept; codes without a concept first. */
    private List<TermMapping> terminology(Connection db) throws SQLException {
        return list(db, """
                SELECT m.measurement_source_value, c.concept_code, m.measurement_concept_id, c.concept_name, count(*)
                FROM measurement m LEFT JOIN concept c ON c.concept_id = m.measurement_concept_id
                GROUP BY m.measurement_source_value, c.concept_code, m.measurement_concept_id, c.concept_name
                ORDER BY m.measurement_concept_id = 0 DESC, m.measurement_source_value
                """, rs -> {
                    // measurement_source_value is hospital/source/code (OmopEtl)
                    String[] parts = String.valueOf(rs.getString(1)).split("/", 3);
                    String hospital = parts.length == 3 ? parts[0] : null;
                    String source = parts.length == 3 ? parts[1] : null;
                    String code = parts[parts.length - 1];
                    var entry = hospital == null ? java.util.Optional.<LoincMap.Entry>empty()
                            : terminology.lookup(hospital, source, code);
                    return new TermMapping(hospital, source, code,
                            entry.map(LoincMap.Entry::localDisplay).orElse(null),
                            entry.map(e -> e.status().name()).orElse("UNMAPPED"),
                            entry.map(LoincMap.Entry::version).orElse(null),
                            rs.getString(2),
                            entry.filter(e -> !e.approved()).map(LoincMap.Entry::loinc).filter(l -> !l.isBlank()).orElse(null),
                            rs.getInt(3), rs.getString(4), rs.getLong(5));
                });
    }

    private static Cohort cohort(Connection db, String name, String definition, int concept, String condition)
            throws SQLException {
        String sql = """
                WITH latest AS (
                    SELECT person_id, value_as_number FROM measurement
                    WHERE measurement_concept_id = ? AND value_as_number IS NOT NULL
                    QUALIFY row_number() OVER (PARTITION BY person_id
                                               ORDER BY measurement_datetime DESC, measurement_id DESC) = 1)
                SELECT count(*) FILTER (WHERE %s), count(*) FROM latest
                """.formatted(condition);
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            ps.setInt(1, concept);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Cohort(name, definition, rs.getLong(1), rs.getLong(2));
            }
        }
    }

    /** Histogram and quartiles of one measurement; {@code null} if it has no numeric values. */
    public Distribution distribution(int conceptId) throws SQLException {
        try (Connection db = omop.connect();
                PreparedStatement ps = db.prepareStatement("""
                        SELECT any_value(c.concept_name), mode(m.unit_source_value), count(*), min(value_as_number),
                               quantile_cont(value_as_number, 0.25), median(value_as_number),
                               quantile_cont(value_as_number, 0.75), max(value_as_number)
                        FROM measurement m JOIN concept c ON c.concept_id = m.measurement_concept_id
                        WHERE m.measurement_concept_id = ? AND value_as_number IS NOT NULL
                        """)) {
            ps.setInt(1, conceptId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getLong(3) == 0) return null;
                double min = rs.getDouble(4);
                double max = rs.getDouble(8);
                return new Distribution(conceptId, rs.getString(1), rs.getString(2), rs.getLong(3), min,
                        rs.getDouble(5), rs.getDouble(6), rs.getDouble(7), max, bins(db, conceptId, min, max));
            }
        }
    }

    private static List<Bin> bins(Connection db, int conceptId, double min, double max) throws SQLException {
        double width = max > min ? (max - min) / BINS : 1;
        long[] counts = new long[BINS];
        try (PreparedStatement ps = db.prepareStatement("""
                SELECT least(CAST(floor((value_as_number - ?) / ?) AS INTEGER), ?) AS bin, count(*)
                FROM measurement WHERE measurement_concept_id = ? AND value_as_number IS NOT NULL GROUP BY bin
                """)) {
            ps.setDouble(1, min);
            ps.setDouble(2, width);
            ps.setInt(3, BINS - 1);
            ps.setInt(4, conceptId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) counts[rs.getInt(1)] = rs.getLong(2);
            }
        }
        List<Bin> bins = new ArrayList<>();
        for (int i = 0; i < BINS; i++) {
            bins.add(new Bin(min + i * width, min + (i + 1) * width, counts[i]));
        }
        return bins;
    }

    private interface Row<T> {
        T map(ResultSet rs) throws SQLException;
    }

    private static <T> List<T> list(Connection db, String sql, Row<T> row) throws SQLException {
        try (var st = db.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            List<T> rows = new ArrayList<>();
            while (rs.next()) rows.add(row.map(rs));
            return rows;
        }
    }
}
