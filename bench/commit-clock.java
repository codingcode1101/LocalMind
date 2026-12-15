import java.sql.DriverManager;
import java.time.Instant;

class CommitClock {
    public static void main(String[] args) throws Exception {
        String defaultUrl = "jdbc:mysql://127.0.0.1:33306/localmind"
                + "?connectTimeout=3000&socketTimeout=5000&allowPublicKeyRetrieval=true";
        var env = System.getenv();
        try (var connection = DriverManager.getConnection(env.getOrDefault("LOCALMIND_DB_URL", defaultUrl),
                env.getOrDefault("LOCALMIND_DB_USER", "localmind"), env.get("LOCALMIND_DB_PASSWORD"));
             var statement = connection.createStatement()) {
            String sql = "SELECT CAST(UNIX_TIMESTAMP(NOW(6)) * 1000000 AS UNSIGNED)";
            statement.setQueryTimeout(5);
            // Prime connector metadata so the samples cover the ordinary loopback query.
            try (var rows = statement.executeQuery(sql)) {
                if (!rows.next()) {
                    throw new IllegalStateException("Clock probe returned no row");
                }
            }
            System.out.println("hostBeforeUs,databaseUs,hostAfterUs");
            for (int index = 0; index < 15; index++) {
                long before = epochMicros();
                long db;
                try (var rows = statement.executeQuery(sql)) {
                    if (!rows.next()) {
                        throw new IllegalStateException("Clock probe returned no row");
                    }
                    db = rows.getLong(1);
                }
                long after = epochMicros();
                System.out.printf("%d,%d,%d%n", before, db, after);
            }
        }
    }

    private static long epochMicros() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000 + now.getNano() / 1_000;
    }
}
