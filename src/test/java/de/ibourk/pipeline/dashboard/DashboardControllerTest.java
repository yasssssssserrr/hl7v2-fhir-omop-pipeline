package de.ibourk.pipeline.dashboard;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {"pipeline.run-on-startup=false", "pipeline.duckdb-path=target/test-omop.duckdb"})
@AutoConfigureMockMvc
class DashboardControllerTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void reportsThePipelineState() throws Exception {
        mvc.perform(get("/api/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IDLE"));
    }

    @Test
    void omopQueriesWaitForThePipeline() throws Exception {
        mvc.perform(get("/api/dashboard")).andExpect(status().isServiceUnavailable());
        mvc.perform(get("/api/measurements/3004410/distribution")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void servesTheDashboardPage() throws Exception {
        mvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("<title>")));
    }
}
