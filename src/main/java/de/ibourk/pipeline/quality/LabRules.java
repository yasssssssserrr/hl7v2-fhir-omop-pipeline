package de.ibourk.pipeline.quality;

import de.ibourk.pipeline.quality.Validation.Category;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Checks a lab value against the rules for its LOINC code, from {@code quality/lab-rules.csv}: the units the value
 * may come in (spellings of the one UCUM unit of the mapping; no conversion), and a plausibility range. A unit
 * outside the list rejects the record, because the value would be stored under the wrong unit. A value outside
 * the range is kept and flagged. The ranges are engineering limits for catching broken data, not clinical
 * reference ranges.
 */
public final class LabRules {

    private static final String HEADER = "loinc,accepted_units,plausible_low,plausible_high";

    public record Rule(String loinc, Set<String> units, BigDecimal low, BigDecimal high) {}

    private final Map<String, Rule> byLoinc;

    private LabRules(Map<String, Rule> byLoinc) {
        this.byLoinc = byLoinc;
    }

    public static LabRules load() {
        try (InputStream in = LabRules.class.getResourceAsStream("/quality/lab-rules.csv")) {
            if (in == null) throw new IllegalStateException("quality/lab-rules.csv is missing from the classpath");
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static LabRules parse(String csv) {
        var lines = csv.lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty() || !lines.get(0).strip().equals(HEADER)) {
            throw new IllegalArgumentException("Lab rules must start with the header " + HEADER);
        }
        Map<String, Rule> rules = new LinkedHashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] f = line.split(",", -1);
            if (f.length != 4 || f[1].isBlank()) {
                throw new IllegalArgumentException("Expected loinc, units, low, high in lab rule: " + line);
            }
            Rule rule = new Rule(f[0], Set.of(f[1].strip().split("\s+")), new BigDecimal(f[2]), new BigDecimal(f[3]));
            if (rule.low().compareTo(rule.high()) > 0 || rules.put(rule.loinc(), rule) != null) {
                throw new IllegalArgumentException("Duplicate lab rule or low above high: " + line);
            }
        }
        return new LabRules(rules);
    }

    public Collection<Rule> rules() {
        return byLoinc.values();
    }

    /** Checks one result of a mapped code; {@code what} names it in messages, e.g. "OBX 2 HBA1C". */
    public void check(String loinc, String value, String unit, String what, Validation validation) {
        Rule rule = byLoinc.get(loinc);
        if (rule == null) {
            validation.reject("NO_LAB_RULE", what + ": no lab rule for LOINC " + loinc);
            return;
        }
        if (unit == null || !rule.units().contains(unit)) {
            validation.reject("UNIT_INCOMPATIBLE", what + ": unit '" + (unit == null ? "" : unit)
                    + "' is not accepted for LOINC " + loinc + " (accepted: " + String.join(" ", rule.units()) + ")");
            return;
        }
        BigDecimal number;
        try {
            number = new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            validation.reject("VALUE_NOT_NUMERIC", what + ": '" + value + "' is not a number");
            return;
        }
        if (number.compareTo(rule.low()) < 0 || number.compareTo(rule.high()) > 0) {
            validation.warn(Category.PLAUSIBILITY, "IMPLAUSIBLE_VALUE", what + ": " + number.toPlainString() + " "
                    + unit + " is outside the plausible range " + rule.low().toPlainString() + "–"
                    + rule.high().toPlainString() + " for LOINC " + loinc);
        }
    }
}
