package de.ibourk.pipeline.omop;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.duckdb.DuckDBConnection;

/** The DuckDB database that holds the OMOP tables. One instance per process; each caller takes its own connection. */
public final class OmopDatabase implements AutoCloseable {

    private final DuckDBConnection root;

    private OmopDatabase(DuckDBConnection root) {
        this.root = root;
    }

    /** Opens or creates the database file; {@code null} gives an in-memory database. */
    public static OmopDatabase open(Path file) {
        try {
            String url = "jdbc:duckdb:";
            if (file != null) {
                Path parent = file.toAbsolutePath().getParent();
                if (parent != null) Files.createDirectories(parent);
                url += file.toAbsolutePath();
            }
            return new OmopDatabase((DuckDBConnection) DriverManager.getConnection(url));
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot open DuckDB database " + file, e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A new connection to the same database; close it after use. */
    public Connection connect() throws SQLException {
        return root.duplicate();
    }

    @Override
    public void close() throws SQLException {
        root.close();
    }
}
