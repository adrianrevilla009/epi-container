package dev.epi.controlplane;

import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.SQLException;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.stereotype.Component;

/** Makes sure that only one backend uses a database. The lock ends with the connection, so also in a crash. */
@Component
class SingleInstance {

    private static final long LOCK = 0x457069; // "Epi"

    private final Connection connection;

    /** @param store a parameter so that the database is ready first */
    SingleInstance(JdbcConnectionDetails database, RunStore store) throws SQLException {
        connection = java.sql.DriverManager.getConnection(
                database.getJdbcUrl(), database.getUsername(), database.getPassword());
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("select pg_try_advisory_lock(" + LOCK + ")")) {
            result.next();
            if (!result.getBoolean(1)) {
                connection.close();
                throw new IllegalStateException("Another Epi backend is already using this database");
            }
        }
    }

    @PreDestroy
    void release() throws SQLException {
        connection.close();
    }
}
