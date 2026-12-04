package de.ibourk.pipeline.dashboard;

import de.ibourk.pipeline.Pipeline;
import java.sql.SQLException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** JSON for the dashboard page. The OMOP queries answer 503 until the pipeline has built the tables. */
@RestController
@RequestMapping("/api")
public class DashboardController {

    private final Pipeline pipeline;
    private final Analytics analytics;

    public DashboardController(Pipeline pipeline, Analytics analytics) {
        this.pipeline = pipeline;
        this.analytics = analytics;
    }

    @GetMapping("/status")
    public Pipeline.Status status() {
        return pipeline.status();
    }

    @GetMapping("/dashboard")
    public ResponseEntity<Analytics.Dashboard> dashboard() throws SQLException {
        if (pipeline.status().state() != Pipeline.State.DONE) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(analytics.dashboard());
    }

    @GetMapping("/measurements/{conceptId}/distribution")
    public ResponseEntity<Analytics.Distribution> distribution(@PathVariable int conceptId) throws SQLException {
        if (pipeline.status().state() != Pipeline.State.DONE) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        Analytics.Distribution distribution = analytics.distribution(conceptId);
        return distribution == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(distribution);
    }
}
