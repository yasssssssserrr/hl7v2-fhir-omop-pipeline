package de.ibourk.pipeline.dashboard;

import de.ibourk.pipeline.omop.OmopDatabase;
import de.ibourk.pipeline.terminology.LoincMap;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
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

    public record TermMapping(String source, String localCode, String localName, String loinc, int conceptId,
            String conceptName, long measurements) {}

    /** Persons whose latest value of a measurement meets a threshold, out of all persons with a value. */
    public record Cohort(String name, String definition, long persons, long measuredPersons) {}

    public record Dashboard(Totals totals, List<Month> months, List<MeasurementSummary> measurements,
            List<TermMapping> terminology, List<Cohort> cohorts) {}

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
            return new Dashboard(totals(db), months(db), measurements(db), terminology(db), List.of(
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

    /** Each local code with its LOINC concept and how often it occurs; unmapped codes first. */
    private List<TermMapping> terminology(Connection db) throws SQLException {
        // shortcut: OMOP keeps only the local code, so the source system and name are looked up by code alone; this
        // assumes local codes are unique across source systems, which the mapping table currently guarantees
        Map<String, LoincMap.Entry> byCode = terminology.entries().stream()
                .collect(Collectors.toMap(LoincMap.Entry::localCode, Function.identity(), (a, b) -> a));
        return list(db, """
                SELECT m.measurement_source_value, c.concept_code, m.measurement_concept_id, c.concept_name, count(*)
                FROM measurement m LEFT JOIN concept c ON c.concept_id = m.measurement_concept_id
                GROUP BY m.measurement_source_value, c.concept_code, m.measurement_concept_id, c.concept_name
                ORDER BY m.measurement_concept_id = 0 DESC, count(*) DESC, m.measurement_source_value
                """, rs -> {
                    LoincMap.Entry entry = byCode.get(rs.getString(1));
                    return new TermMapping(entry == null ? null : entry.source(), rs.getString(1),
                            entry == null ? null : entry.localDisplay(), rs.getString(2), rs.getInt(3),
                            rs.getString(4), rs.getLong(5));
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
