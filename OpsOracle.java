import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Pattern;

/** A small Oracle JDBC client restricted to single-statement SELECT queries. */
public final class OpsOracle {
    private static final Pattern SELECT = Pattern.compile("(?is)^SELECT\\b");
    private static final Pattern FOR_UPDATE = Pattern.compile("(?is)\\bFOR\\s+UPDATE\\b");
    private static final int DEFAULT_MAX_ROWS = 500;
    private static final int MAX_ALLOWED_ROWS = 100_000;

    private OpsOracle() {}

    public static void main(String[] args) {
        try {
            Options options = Options.parse(args);
            Properties config = loadConfig();
            ConnectionInfo info = ConnectionInfo.from(config, options.connectionName());
            String sql = options.probe() ? probeSql() : readSqlFile(options.sqlFile());
            sql = validateSelect(sql);
            runQuery(info, sql, options.maxRows());
        } catch (Exception error) {
            String message = error.getMessage();
            System.err.println("OPS_ORACLE_ERROR|" + (message == null ? error.getClass().getSimpleName() : message));
            System.exit(1);
        }
    }

    private static Properties loadConfig() throws IOException {
        String configuredPath = System.getenv("OPS_ENV_FILE");
        Path path = configuredPath == null || configuredPath.isBlank()
                ? Path.of(".env.ops.local")
                : Path.of(configuredPath);
        if (!path.isAbsolute()) {
            path = Path.of(System.getProperty("user.dir")).resolve(path);
        }
        if (!Files.isRegularFile(path)) {
            throw new IOException("Local config file not found: " + path);
        }

        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }

    private static String configValue(Properties properties, String key) {
        String fromEnvironment = System.getenv(key);
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            return fromEnvironment;
        }
        return properties.getProperty(key);
    }

    private static String readSqlFile(Path path) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("Provide --file <query.sql> or use --probe.");
        }
        Path resolved = path.isAbsolute() ? path : Path.of(System.getProperty("user.dir")).resolve(path);
        return Files.readString(resolved, StandardCharsets.UTF_8);
    }

    private static String validateSelect(String rawSql) {
        String sql = rawSql.strip();
        if (sql.startsWith("\uFEFF")) {
            sql = sql.substring(1).stripLeading();
        }
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).stripTrailing();
        }
        if (!SELECT.matcher(sql).find()) {
            throw new IllegalArgumentException("Only a single SELECT statement is allowed.");
        }
        if (sql.indexOf(';') >= 0) {
            throw new IllegalArgumentException("Multiple SQL statements are not allowed.");
        }
        if (FOR_UPDATE.matcher(sql).find()) {
            throw new IllegalArgumentException("SELECT FOR UPDATE is not allowed.");
        }
        return sql;
    }

    private static String probeSql() {
        return "SELECT SYS_CONTEXT('USERENV','SESSION_USER') AS SESSION_USER, "
                + "SYS_CONTEXT('USERENV','SERVICE_NAME') AS SERVICE_NAME, "
                + "(SELECT COUNT(*) FROM USER_TABLES) AS USER_TABLE_COUNT FROM DUAL";
    }

    private static void runQuery(ConnectionInfo info, String sql, int maxRows) throws SQLException, IOException {
        Properties credentials = new Properties();
        credentials.setProperty("user", info.user());
        credentials.setProperty("password", info.password());
        credentials.setProperty("oracle.net.CONNECT_TIMEOUT", "8000");
        credentials.setProperty("oracle.jdbc.ReadTimeout", "15000");

        try {
            Class.forName("oracle.jdbc.OracleDriver");
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Oracle JDBC driver is missing from the classpath.", error);
        }

        String url = "jdbc:oracle:thin:@//" + info.host() + ":" + info.port() + "/" + info.service();
        try (Connection connection = DriverManager.getConnection(url, credentials)) {
            connection.setAutoCommit(false);
            try (Statement readOnly = connection.createStatement()) {
                readOnly.execute("SET TRANSACTION READ ONLY");
            }

            System.err.println("CONNECTED|" + info.name() + "|READ_ONLY");
            try (Statement statement = connection.createStatement()) {
                statement.setFetchSize(Math.min(maxRows, 1000));
                statement.setMaxRows(maxRows + 1);
                try (ResultSet result = statement.executeQuery(sql)) {
                    int rowCount = writeCsv(result, maxRows);
                    System.err.println("ROWS_RETURNED|" + Math.min(rowCount, maxRows));
                    if (rowCount > maxRows) {
                        System.err.println("ROW_LIMIT_REACHED|" + maxRows);
                    }
                }
            }
            connection.rollback();
        }
    }

    private static int writeCsv(ResultSet result, int maxRows) throws SQLException, IOException {
        ResultSetMetaData metadata = result.getMetaData();
        BufferedWriter out = new BufferedWriter(new java.io.OutputStreamWriter(System.out, StandardCharsets.UTF_8));
        for (int column = 1; column <= metadata.getColumnCount(); column++) {
            if (column > 1) out.write(',');
            out.write(csv(metadata.getColumnLabel(column)));
        }
        out.newLine();

        int rowCount = 0;
        while (result.next()) {
            rowCount++;
            if (rowCount > maxRows) break;
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                if (column > 1) out.write(',');
                out.write(csv(valueAsString(result, column)));
            }
            out.newLine();
        }
        out.flush();
        return rowCount;
    }

    private static String valueAsString(ResultSet result, int column) throws SQLException, IOException {
        Object value = result.getObject(column);
        if (value == null) return "";
        if (value instanceof Clob clob) {
            long length = clob.length();
            int previewLength = (int) Math.min(length, 4000);
            return clob.getSubString(1, previewLength) + (length > previewLength ? "…" : "");
        }
        if (value instanceof byte[] bytes) return "[BINARY " + bytes.length + " bytes]";
        return String.valueOf(value);
    }

    private static String csv(String value) {
        String safe = value == null ? "" : value;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    private record ConnectionInfo(String name, String host, String port, String service, String user, String password) {
        static ConnectionInfo from(Properties properties, String requestedName) {
            String normalized = requestedName.replace("_", "").toUpperCase(Locale.ROOT);
            String prefix;
            String canonicalName;
            if (normalized.equals("OPSPROJETOS")) {
                prefix = "OPSPROJETOS_DB_";
                canonicalName = "OPSProjetos";
            } else if (normalized.equals("OPS")) {
                prefix = "OPS_DB_";
                canonicalName = "OPS";
            } else {
                throw new IllegalArgumentException("Connection must be OPSProjetos or OPS.");
            }

            String host = required(properties, prefix + "HOST");
            String port = required(properties, prefix + "PORT");
            String service = required(properties, prefix + "SERVICE");
            String user = required(properties, prefix + "USER");
            String password = required(properties, prefix + "PASSWORD");
            return new ConnectionInfo(canonicalName, host, port, service, user, password);
        }

        private static String required(Properties properties, String key) {
            String value = configValue(properties, key);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Missing config value: " + key);
            }
            return value;
        }
    }

    private record Options(String connectionName, Path sqlFile, boolean probe, int maxRows) {
        static Options parse(String[] args) {
            String connection = "OPSProjetos";
            Path sqlFile = null;
            boolean probe = false;
            int maxRows = DEFAULT_MAX_ROWS;

            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--connection" -> {
                        if (++i >= args.length) throw new IllegalArgumentException("Missing value for --connection.");
                        connection = args[i];
                    }
                    case "--file" -> {
                        if (++i >= args.length) throw new IllegalArgumentException("Missing value for --file.");
                        sqlFile = Path.of(args[i]);
                    }
                    case "--probe" -> probe = true;
                    case "--max-rows" -> {
                        if (++i >= args.length) throw new IllegalArgumentException("Missing value for --max-rows.");
                        maxRows = Integer.parseInt(args[i]);
                    }
                    case "--help", "-h" -> {
                        printUsage();
                        System.exit(0);
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
                }
            }

            if (probe == (sqlFile != null)) {
                throw new IllegalArgumentException("Choose exactly one of --probe or --file <query.sql>.");
            }
            if (maxRows < 1 || maxRows > MAX_ALLOWED_ROWS) {
                throw new IllegalArgumentException("--max-rows must be between 1 and " + MAX_ALLOWED_ROWS + ".");
            }
            return new Options(connection, sqlFile, probe, maxRows);
        }

        private static void printUsage() {
            System.out.println("Usage: run-oracle.ps1 [--connection OPSProjetos|OPS] (--probe | --file query.sql) [--max-rows N]");
        }
    }
}
